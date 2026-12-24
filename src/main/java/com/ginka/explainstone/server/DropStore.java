package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.DropFormats;
import com.ginka.explainstone.media.CatalogScan;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

/**
 * 投放口（{@code config/explainstone/music/}）的容量：**统计、淘汰、拒收不合格文件、清空**。
 *
 * <p>边界写死在这里，理由见 PLAN §4.13 的 U3/U4/U6：
 * <ul>
 *   <li>统计与删除只认 {@code .ogg} 与它的半成品 {@code .ogg.copy}；别的文件（说明、备份、误放的
 *       {@code .mp3}）**不计入投放口用量**——它们马上会被挪进 {@code rejected/}（见下一条）；</li>
 *   <li>**格式错误的一律挪进 {@code rejected/}**：投放口只收 `settings.json` 里
 *       {@code dropFormats} 列出的扩展名（默认 {@code ogg}），别的文件（mp3 / flac / wav / 说明书 / 录像）
 *       在下一轮扫描时挪走并记一行 WARN。判据是 {@code logic/DropFormats}，**不读文件头**——
 *       每个扫描节拍给整个目录读一遍头是 IO 风暴，而"格式"这一层正是管理员在配置里看得见的东西；</li>
 *   <li>**本类自己不碰 {@code store/}**：列表的真身在那里，删掉 {@code store/<sha1>.ogg} 等于悄悄下架
 *       一首歌；投放口只是"还能重建实体"的原件副本（PLAN 决策 AF / AI）。
 *        {@link CatalogStore#sweepOrphans(String)} 会把 `store/` 里**没有被任何条目引用**的
 *       文件送进 {@code rejected/}（经 {@link #moveToReject}）——那是调用方判定的孤儿，不是本类去猜；</li>
 *   <li>淘汰**只发生在超总量时**，且按 {@code index.ndjson} 的加入时间从最老的开始（判据在
 *       {@link DropCapacity}，那里有单测）；</li>
 *   <li>拒收区 {@code rejected/} 也有总量上限（默认 512 MiB）：它收"超过单文件上限"和"格式不对"
 *       的两类失败品，不影响播放，但会一直涨。超了就把**最久以前被拒的**删掉——留下最近那几份，
 *       人回头要找的多半是刚拷错的那一版（判据在 {@link DropCapacity#planReject}）。</li>
 *   <li>**清空（{@link #purge()}）是两处一起**：{@code music/} 的受管原件 + {@code rejected/} 的全部
 *       普通文件。失败品不影响播放、却会占着拒收区上限，管理员想腾地方时这两件事本来就是一件。
 *       两处都不是列表真身，{@code store/} 一概不碰。</li>
 * </ul>
 *
 * <p>为什么占用要现算而不是读索引：索引里的条目可能指向已经被删掉的原件，用它算出来的是
 * "列表有多大"而不是"这个目录占了多大"。管理员问的是后者。
 *
 * <p><b>投放口是文件系统，拦不住写入</b>：管理员往目录里拷东西时模组收不到任何事件，只能在下一次
 * 扫描（默认 1–2 秒后，间隔见 `settings.json`）发现。所以这里的"拒收"一律是**事后处理**：超单文件的、格式不对的挪进 {@code rejected/}，
 * 超总量的删掉最老的。
 */
public final class DropStore {

    /** 被挪走的超大文件的落脚处：与 `music/` 并排，不会被扫描。 */
    private static final String REJECT_DIR = "rejected";

    /**
     * 拒收区的检查间隔（次重扫）。默认专用服 150 × 2 秒 = 5 分钟（随扫描间隔按比例变长）。
     *
     * <p>拒收区只会在"有文件被拒收"时变大，而那条路已经在挪完之后当场收口；这个节拍只是兜住
     * "管理员自己往 `rejected/` 里塞东西"这种我们收不到通知的情况。所以它慢一点没关系——
     * 快起来的代价是每个扫描节拍对目录做一次 `listFiles()`。
     */
    private static final int REJECT_AUDIT_EVERY_SCANS = 150;

    /** 距上次检查过了几次重扫（{@link #maybeEnforceRejectLimit()} 自己数）。 */
    private static int rejectAuditCount;

    /** 后台清空的线程（B5：/es clear 不在 tick 线程删目录）。 */
    private static final ExecutorService PURGE_EXECUTOR = Threads.singleLow("explainstone-purge");

    /** 后台清空的结果（后台放、主线程取，见 {@link #applyPurgeResults()}）。 */
    private static final Queue<PurgeDone> PURGE_DONE = new ConcurrentLinkedQueue<PurgeDone>();

    /**
     * 清空代次：{@link #reset()} 递增，旧世界的在途任务据此中止（逐目录 / 逐文件复核）。
     * volatile 让后台线程不必拿类锁也能看到新代次。
     */
    private static volatile int purgeEpoch;

    /** 已提交但还没有交付回调的清空请求（含后台在途与结果未 apply 的），由类锁保护。 */
    private static final List<PurgeRequest> PURGE_PENDING = new ArrayList<PurgeRequest>();

    /** 清空时的确定失败结果（排空 reset 时交付给被丢弃请求的回调）。 */
    private static final PurgeResult PURGE_FAILED = new PurgeResult(0, 0L, 0, 0L, 1, 0);

    private static final class PurgeRequest {
        final int epoch;
        final Consumer<PurgeResult> callback;

        PurgeRequest(int epoch, Consumer<PurgeResult> callback) {
            this.epoch = epoch;
            this.callback = callback;
        }
    }

    /** 单测注入的清空检查点子（传 {@code null} 恢复）：卡在后台删除开始前，模拟"reset 后放行"。 */
    interface PurgeHook {
        void checkpoint(File target);
    }

    private static volatile PurgeHook purgeHook;

    static void setPurgeHookForTest(PurgeHook hook) {
        purgeHook = hook;
    }

    /**
     * 后台任务的调度口子（单测注入）：把 `ExecutorService.execute` 换成测试自己的队列 / 同步执行，
     * 配合 {@link #applyPurgeResults()} 把「提交 → 后台删除 → 主线程回调」拆成确定的几步。
     * 默认 `null` = 照常交给后台线程池。
     */
    interface TaskQueue {
        void execute(ExecutorService fallback, Runnable task);
    }

    private static volatile TaskQueue taskQueue;

    /** 单测注入调度口子（传 `null` 恢复真实线程池）。 */
    static void setTaskQueueForTest(TaskQueue queue) {
        taskQueue = queue;
    }

    private static void dispatch(ExecutorService executor, Runnable task) {
        TaskQueue queue = taskQueue;
        if (queue != null) {
            queue.execute(executor, task);
        } else {
            executor.execute(task);
        }
    }

    /** 一次后台清空的结果（后台线程放，主线程取）。 */
    private static final class PurgeDone {
        final int epoch;
        final Consumer<PurgeResult> callback;
        final PurgeResult result;

        PurgeDone(int epoch, Consumer<PurgeResult> callback, PurgeResult result) {
            this.epoch = epoch;
            this.callback = callback;
            this.result = result;
        }
    }

    /**
     * "投放口超限但一个都淘汰不了"那行 WARN 的上次内容与时刻。
     *
     * <p>它由每个扫描节拍调用；候选全是还没登记的 `.ogg` 或被 settle 窗口护住的文件时，状态可能
     * 连续几秒到几分钟不变。不去重的话长时间挂机会按扫描间隔持续刷 latest.log——与
     * `warnStrayFiles` / `logSkipped` 同样的状态去重，再加 60 秒保底重提一次。
     */
    private static String lastNoEvictableKey;
    private static long lastNoEvictableAtMs;

    /** 状态不变时同一行"无可淘汰项"WARN 的最短重提间隔。 */
    private static final long NO_EVICTABLE_WARN_MS = 60_000L;

    /** 占用统计的缓存（按目录指纹 + 短 TTL；见 {@link #dirKey(File)}）。 */
    private static final long USAGE_CACHE_TTL_MS = 5000L;
    private static String usageCacheKey;
    private static long usageCacheAtMs;
    private static Usage usageCache;
    private static String rejectUsageCacheKey;
    private static long rejectUsageCacheAtMs;
    private static Usage rejectUsageCache;

    /**
     * "这个文件可能还在被拷贝"的判定窗口：mtime 在这么多毫秒以内，就这一轮不碰它。
     *
     * <p>为什么要这道闸：管理员往 `music/` 里拖一个 40 MiB 的歌时，文件是**逐渐长大**的——
     * 中间某一刻它已经超过单文件上限，若当场挪走，拷贝会写到一个消失的路径上（Linux）或直接失败
     * （Windows），表现是"我拷进去的文件不见了"。
     *
     * <p>为什么不担心误保护：资源管理器拷贝会**保留源文件的修改时间**，拷完的文件 mtime 往往是
     * 几天前，不会落在这个窗口里；刚生成的文件最多晚 5 秒被处理，不会有别的后果。
     */
    private static final long SETTLE_MS = 5000L;

    /** 一次统计的结果。 */
    public static final class Usage {
        /** 文件数（{@code .ogg} + {@code .ogg.copy}）。 */
        public final int files;
        /** 总字节。 */
        public final long bytes;
        /** 总上限（字节），来自 {@link ServerSettings}。 */
        public final long limitBytes;

        Usage(int files, long bytes, long limitBytes) {
            this.files = files;
            this.bytes = bytes;
            this.limitBytes = limitBytes;
        }

        /** 已用 MiB，向下取整；提示语用。 */
        public long mib() {
            return bytes / (1024L * 1024L);
        }

        /** 上限 MiB，**向上取整**：1024 MiB 的配置显示成 1023 会让人以为被改过。 */
        public long limitMib() {
            return (limitBytes + (1024L * 1024L) - 1L) / (1024L * 1024L);
        }

        /** 还能用多少 MiB，向下取整；已超上限时是 0（不显示负数）。 */
        public long freeMib() {
            long left = limitBytes - bytes;
            return left <= 0L ? 0L : left / (1024L * 1024L);
        }
    }

    /** 一次淘汰的结果。 */
    public static final class Eviction {
        public static final Eviction NONE = new Eviction(0, 0L);

        /** 删掉的文件数。 */
        public final int files;
        /** 释放的字节数。 */
        public final long bytes;

        Eviction(int files, long bytes) {
            this.files = files;
            this.bytes = bytes;
        }
    }

    private DropStore() {
    }

    /** 现算占用；目录不存在或不可读时返回 0/0（不抛异常）。 */
    public static synchronized Usage usage() {
        File dir = CatalogStore.musicDir();
        String key = dirKey(dir);
        long now = System.currentTimeMillis();
        if (key.equals(usageCacheKey) && usageCache != null
            && now - usageCacheAtMs < USAGE_CACHE_TTL_MS) {
            return usageCache;
        }
        long limit = ServerSettings.bytes();
        File[] files = dir.listFiles();
        int count = 0;
        long bytes = 0L;
        if (files != null) {
            for (File file : files) {
                if (file.isFile() && isManaged(file.getName())) {
                    count++;
                    bytes += file.length();
                }
            }
        }
        Usage usage = new Usage(count, bytes, limit);
        usageCacheKey = key;
        usageCacheAtMs = now;
        usageCache = usage;
        return usage;
    }

    /**
     * 目录指纹：路径 + 这一层目录的 mtime（增删改名会改它；文件大小变化不保证改）。
     *
     * <p>`/es server usage` 会被反复敲；每次都整目录 listFiles + 逐文件 stat 在几百首时是
     * 一场主线程 IO 风暴。按目录 mtime 缓存，管理员真正增删文件后目录指纹会变，下一次查询自然重算；
     * 我们自己挪文件 / 删文件的路径另调 {@link #invalidateUsageCache()} 立刻作废。
     */
    private static String dirKey(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return "missing:" + (dir == null ? "" : dir.getAbsolutePath());
        }
        return dir.getAbsolutePath() + "|" + dir.lastModified();
    }

    /** 两处占用的缓存一起作废（本类动了目录内容之后调）。 */
    private static synchronized void invalidateUsageCache() {
        usageCacheKey = null;
        usageCache = null;
        usageCacheAtMs = 0L;
        rejectUsageCacheKey = null;
        rejectUsageCache = null;
        rejectUsageCacheAtMs = 0L;
    }

    /** 拒收区（`rejected/`）的落脚处；与 `music/`、`store/` 并排。 */
    public static File rejectDir() {
        return new File(modDir(), REJECT_DIR);
    }

    /**
     * 拒收区占用（现算口径；同一份目录指纹内走缓存）。**所有普通文件都算**：这里不只收 `.ogg`，
     * 「格式不对」的 mp3 / flac / wav 也会被挪进来，只统计 `.ogg` 会让上限形同虚设。
     *
     * <p>目录不存在时返回 0/0（跟 {@link #usage()} 一样不抛异常）。
     */
    public static synchronized Usage rejectUsage() {
        File dir = rejectDir();
        String key = dirKey(dir);
        long now = System.currentTimeMillis();
        if (key.equals(rejectUsageCacheKey) && rejectUsageCache != null
            && now - rejectUsageCacheAtMs < USAGE_CACHE_TTL_MS) {
            return rejectUsageCache;
        }
        long limit = ServerSettings.rejectBytes();
        File[] files = dir.listFiles();
        int count = 0;
        long bytes = 0L;
        if (files != null) {
            for (File file : files) {
                if (file.isFile()) {
                    count++;
                    bytes += file.length();
                }
            }
        }
        Usage usage = new Usage(count, bytes, limit);
        rejectUsageCacheKey = key;
        rejectUsageCacheAtMs = now;
        rejectUsageCache = usage;
        return usage;
    }

    /**
     * 按自己的节拍检查拒收区上限（{@link #REJECT_AUDIT_EVERY_SCANS}）。由扫描节拍调用。
     *
     * <p>不直接每个扫描节拍查：那个目录里可能躺着几百份文件，`listFiles()` 不是免费的，而它**99% 的时间
     * 都不变**。真的变了（又拒收了一份）时，{@link #rejectInvalid} 那边会当场收口。
     */
    public static void maybeEnforceRejectLimit() {
        int count;
        // 计数只占极短类锁，真正的目录枚举与删文件在锁外（G9-S12）
        synchronized (DropStore.class) {
            count = ++rejectAuditCount;
        }
        if (count % REJECT_AUDIT_EVERY_SCANS != 0) {
            return;
        }
        enforceRejectLimit();
    }

    /**
     * 服务端关停：把节拍与 WARN 去重状态归零（下一个世界从头数，行为固定）。
     *
     * <p>未交付的清空回调**不能静默丢弃**：在途请求与已经完成但还没被主线程取走的结果，
     * 一律换成确定失败结果排进 {@link #PURGE_DONE}（标记为新代次，下一次 apply 交付），
     * 让发起者能收到"没有清掉"的明确回话（G9-S2）。
     */
    public static synchronized void reset() {
        purgeEpoch++;
        List<Consumer<PurgeResult>> lost = new ArrayList<Consumer<PurgeResult>>();
        PurgeDone old;
        while ((old = PURGE_DONE.poll()) != null) {
            if (old.callback != null) {
                lost.add(old.callback);
            }
        }
        for (PurgeRequest request : PURGE_PENDING) {
            if (request.callback != null) {
                lost.add(request.callback);
            }
        }
        PURGE_PENDING.clear();
        for (Consumer<PurgeResult> callback : lost) {
            PURGE_DONE.add(new PurgeDone(purgeEpoch, callback, PURGE_FAILED));
        }
        rejectAuditCount = 0;
        lastNoEvictableKey = null;
        lastNoEvictableAtMs = 0L;
        invalidateUsageCache();
    }

    /**
     * 拒收区超上限时把**最久以前被拒的**挤掉。
     *
     * <p>与投放口淘汰用同一套 `plan`，但"老"的定义不同：拒收区的 `mtime` 被
     * {@link #rejectInvalid} 盖成了"被拒收的时刻"，所以按它排序 = 按拒收先后。
     * 留下的永远是最近拒的那几份——人回头要找的多半是刚拷错的那一版。
     *
     * <p>**只按"普通文件"筛选，不按扩展名**：格式不对的 mp3 / flac 也在这里，
     * 若还只认 `.ogg`，它们既不计入上限也不会被淘汰，`rejected/` 就会无限长。
     * 代价是管理员自己塞进这个目录的文件同样计入上限、同样会被从旧的删起——这个目录本身
     * 就是"隔离区"，不是给人存东西的。
     *
     * @return 删掉的文件数与释放的字节
     */
    public static Eviction enforceRejectLimit() {
        long limit = ServerSettings.rejectBytes();
        File[] files = rejectDir().listFiles();
        if (files == null) {
            return Eviction.NONE;
        }
        List<DropCapacity.Item> items = new ArrayList<DropCapacity.Item>();
        Map<String, File> byName = new HashMap<String, File>();
        long total = 0L;
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            long size = file.length();
            items.add(new DropCapacity.Item(file.getName(), size, file.lastModified()));
            byName.put(file.getName(), file);
            total += size;
        }
        List<String> doomed = DropCapacity.planReject(items, limit);
        if (doomed.isEmpty()) {
            if (total > limit) {
                Log.warn("reject over limit but nothing evictable files=" + items.size()
                    + " limit=" + limit);
            }
            return Eviction.NONE;
        }
        int removed = 0;
        long freed = 0L;
        for (String name : doomed) {
            File file = byName.get(name);
            if (file == null) {
                continue;
            }
            long size = file.length();
            if (file.delete()) {
                removed++;
                freed += size;
                Log.warn("reject evict name=" + name + " bytes=" + size
                    + " limit=" + limit + " (oldest rejection first)");
            } else {
                // 删不掉（权限 / 被杀毒软件占着）：不假装成功，下一轮再试
                Log.warn("reject evict failed name=" + name + " bytes=" + size);
            }
        }
        if (removed > 0) {
            invalidateUsageCache();
        }
        return new Eviction(removed, freed);
    }

    /**
     * 把**不合格**的文件挪进 {@code rejected/}：格式不在名单里的与超过单文件上限的（U4）。
     *
     * <p>**为什么不直接删**：这些文件不是"老"，是"不合格"——管理员可能只是拷错了码率或格式，
     * 挪走之后还能自己看一眼；直接删掉就没人知道刚才那份哪去了。挪走同样能腾出容量。
     *
     * <p>两类判据一次遍历：格式先判（不看体积），再看是不是超过单文件上限。**正在拷贝的不动**
     * （{@link #SETTLE_MS}）：否则会把半截文件挪走，留下一个写不进去的句柄。
     *
     * <p>`*.ogg.copy` 一律跳过：那是实体复制/上传的中间文件，不是投放内容；它通常只存在几十毫秒，
     * 按"格式"判会把它当成一个没有扩展名的怪文件挪走。
     *
     * @param singleFileLimit 本服单文件上限（{@link DropCapacity#singleFileLimit}）
     * @param formats         投放口认的格式（{@link ServerSettings#formats}，已归一化）
     * @return 挪走的文件数（0 = 没有不合格的）
     */
    public static int rejectInvalid(long singleFileLimit, List<String> formats) {
        return rejectInvalid(CatalogScan.listFiles(CatalogStore.musicDir()), singleFileLimit, formats);
    }

    /**
     * 同 {@link #rejectInvalid(long, List)}，但直接吃调用方已经列好的目录属性。
     *
     * <p>周期扫描在后台线程一次列目录、每文件读一次属性，随后把同一份属性交给扫描与投放口治理；
     * 这里不再自己 `listFiles()` + 逐文件 stat。属性可能比真正挪移早几十毫秒：只对判成不合格的
     * 候选再确认一次 `isFile()`，正在写的文件仍按属性里的 mtime 判 settle。
     */
    public static int rejectInvalid(List<CatalogScan.FileInfo> files, long singleFileLimit,
                                    List<String> formats) {
        if (files == null) {
            return 0;
        }
        long now = System.currentTimeMillis();
        int moved = 0;
        for (CatalogScan.FileInfo info : files) {
            String name = info.name;
            if (name.toLowerCase(Locale.ROOT).endsWith(StoreFiles.COPY_SUFFIX)) {
                continue;
            }
            String reason;
            long size = info.sizeBytes;
            if (!DropFormats.accepts(name, formats)) {
                reason = "format";
            } else if (size > singleFileLimit) {
                reason = "oversize";
            } else {
                continue;
            }
            if (info.mtimeMs > 0L && now - info.mtimeMs < SETTLE_MS) {
                // 正在拷：这一轮不动它，拷完再看（否则会把半截文件挪走，留下一个写不进去的句柄）
                continue;
            }
            File file = new File(CatalogStore.musicDir(), name);
            if (!matchesListed(info, file)) {
                // 列举之后已经被删 / 改名 / 替换成另一份文件：不能用旧属性判当前这份，跳过等下一轮
                continue;
            }
            // 字段名 ASCII、内容可读：这一行是管理员唯一能对上"我刚拷的那首去哪了"的线索
            File target = moveIntoReject(file, name, now, reason);
            if (target == null) {
                // 挪不走（被占用 / 目录建不出来）就留在原地：下次扫描再试，挪移函数里已经记了日志
                continue;
            }
            moved++;
            Log.warn("drop reject name=" + name + " bytes=" + size + " reason=" + reason
                + (reason.equals("oversize") ? " limit=" + singleFileLimit : "")
                + " moved-to=" + target.getAbsolutePath());
        }
        // 挪完当场收口：不这么做的话，一堆 40MiB 的失败品要等到 5 分钟后的节拍才被压回去
        if (moved > 0) {
            invalidateUsageCache();
            enforceRejectLimit();
        }
        return moved;
    }

    /**
     * 超总量时把最老的挤掉（U3）。
     *
     * <p>顺序由 {@link DropCapacity#plan} 决定（加入时间，最老先走）。**只删 {@code .ogg}**：
     * {@code .ogg.copy} 是正在写的半成品，删它等于把一次复制搞坏，而它通常只存在几十毫秒。
     * 所以统计包含它（{@link #usage()}），淘汰不选它——真被半成品撑爆时日志会说"没有可淘汰的"。
     *
     * @return 删掉的文件数与释放的字节
     */
    public static Eviction enforceLimit() {
        return enforceLimit(CatalogScan.listFiles(CatalogStore.musicDir()), ServerSettings.bytes());
    }

    /**
     * 同 {@link #enforceLimit()}，但用调用方已经列好的目录属性——不重新枚举、不逐文件 stat。
     *
     * <p>调用方负责持有 {@code CatalogStore} 的类锁（登记时间 `addedAtOfName` 与索引是同一份状态）；
     * 删除本身仍在这里做，且只在真的超限时发生。
     */
    public static Eviction enforceLimit(List<CatalogScan.FileInfo> files, long limit) {
        if (files == null) {
            return Eviction.NONE;
        }
        long now = System.currentTimeMillis();
        List<DropCapacity.Item> items = new ArrayList<DropCapacity.Item>();
        Map<String, CatalogScan.FileInfo> byName = new HashMap<String, CatalogScan.FileInfo>();
        for (CatalogScan.FileInfo info : files) {
            if (!isOgg(info.name)) {
                continue;
            }
            if (info.mtimeMs > 0L && now - info.mtimeMs < SETTLE_MS) {
                // 同上：正在拷贝的文件大小还在变，此刻淘汰它等于把一次拷贝搞坏
                continue;
            }
            long addedAt = CatalogStore.addedAtOfName(info.name);
            // -1 = 还没登记（刚拷进来、哈希还没轮到）：当它是最新的，不然"刚放进来就被挤掉"
            items.add(new DropCapacity.Item(info.name, info.sizeBytes,
                addedAt < 0L ? Long.MAX_VALUE : addedAt));
            byName.put(info.name, info);
        }
        List<String> doomed = DropCapacity.plan(items, limit);
        if (doomed.isEmpty()) {
            if (DropCapacity.overLimit(items, limit)) {
                // 状态不变时按 60 秒限频，别按扫描间隔刷 latest.log（与 warnStrayFiles 同思路）
                warnNoEvictable(items.size(), limit, now);
            }
            return Eviction.NONE;
        }
        int removed = 0;
        long freed = 0L;
        for (String name : doomed) {
            CatalogScan.FileInfo info = byName.get(name);
            if (info == null) {
                continue;
            }
            File file = new File(CatalogStore.musicDir(), name);
            if (!matchesListed(info, file)) {
                // 列举之后文件被替换 / 修改 / 删除：旧快照的 size 与 mtime 已不代表当前这一份，不能删
                continue;
            }
            long size = info.sizeBytes;
            if (file.delete()) {
                removed++;
                freed += size;
                Log.warn("drop evict name=" + name + " bytes=" + size
                    + " limit=" + limit + " (oldest first; store/ untouched)");
            } else {
                // 删不掉（被播放器占着 / 权限）：不假装成功，下一轮还会再试
                Log.warn("drop evict failed name=" + name + " bytes=" + size);
            }
        }
        if (removed > 0) {
            invalidateUsageCache();
        }
        return new Eviction(removed, freed);
    }

    /**
     * "投放口超限但一个都淘汰不了"那行 WARN 的去重与输出（G9-S12）。
     *
     * <p>{@link #enforceLimit(List, long)} 已不持 DropStore 类锁（删文件的 IO 移到锁外），
     * 去重状态单独用极短类锁保护，免得两个线程同时改 {@code lastNoEvictableKey}。
     */
    private static synchronized void warnNoEvictable(int files, long limit, long now) {
        String key = files + ":" + limit;
        if (key.equals(lastNoEvictableKey)
            && now - lastNoEvictableAtMs < NO_EVICTABLE_WARN_MS) {
            return;
        }
        lastNoEvictableKey = key;
        lastNoEvictableAtMs = now;
        Log.warn("drop over limit but nothing evictable files=" + files + " limit=" + limit);
    }

    /**
     * 当前磁盘上的文件还是列举时那一份吗（G9-S6）：重读属性比对大小 / mtime / fileKey。
     * 任一项对不上就返回 false，调用方跳过动作等下一轮扫描。
     */
    private static boolean matchesListed(CatalogScan.FileInfo info, File file) {
        if (info == null || file == null) {
            return false;
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
            if (!attrs.isRegularFile()) {
                return false;
            }
            if (attrs.size() != info.sizeBytes) {
                return false;
            }
            if (attrs.lastModifiedTime().toMillis() != info.mtimeMs) {
                return false;
            }
            if (info.fileKey != null) {
                Object key = attrs.fileKey();
                if (key == null || !info.fileKey.equals(key.toString())) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** 一次清空的结果：两处分开记账，回话与审计都说得出"各删了几份"。 */
    public static final class PurgeResult {
        public static final PurgeResult NONE = new PurgeResult(0, 0L, 0, 0L, 0, 0);

        /** 投放口删掉的文件数（受管的 `.ogg` / `.ogg.copy`）。 */
        public final int files;
        public final long bytes;
        /** 拒收区删掉的文件数（全部普通文件）。 */
        public final int rejectFiles;
        public final long rejectBytes;
        /** 清之前看到的受管文件数 / 拒收区普通文件数（区分"本来就是空的"与"一份都没删掉"）。 */
        public final int sawFiles;
        public final int sawRejectFiles;

        PurgeResult(int files, long bytes, int rejectFiles, long rejectBytes,
                    int sawFiles, int sawRejectFiles) {
            this.files = files;
            this.bytes = bytes;
            this.rejectFiles = rejectFiles;
            this.rejectBytes = rejectBytes;
            this.sawFiles = sawFiles;
            this.sawRejectFiles = sawRejectFiles;
        }

        /** 两处一份都没删掉（目录本来就空，或全都删不动）。 */
        public boolean clearedNothing() {
            return files <= 0 && rejectFiles <= 0;
        }
    }

    /**
     * 清空投放口**与拒收区**：{@code music/} 里受管的原件 + {@code rejected/} 里所有普通文件。
     *
     * <p><b>为什么拒收区也一起清</b>：{@code rejected/} 里放的全是"不合格"的失败品——超单文件上限的、
     * 格式不在 {@code dropFormats} 里的。它们不影响播放，但会一直占到拒收区上限（默认 512 MiB）
     * 才被挤掉；管理员真正想腾地方时，"清投放口"与"清失败品"是同一个念头。
     *
     * <p>两处都不碰 {@code store/}，也都不是列表的真身：删掉之后重新拷一份原件就能重建，所以这条命令
     * 仍然不需要二次确认码。
     *
     * <p>**拒收区删的是全部普通文件，不按扩展名筛**——那里本就收 mp3 / flac / 说明书，
     * 上限也按全部文件算（见 {@link #enforceRejectLimit}）。同理，管理员自己塞进去的文件也会被清掉：
     * 那个目录是隔离区，不是给人存东西的。子目录不递归删除（不是我们放的东西，也不在统计口径里）。
     *
     * @return 两处各删掉多少；删不掉的各自留一行 WARN——"清空了"与"删了一半"必须能从返回值和日志里分开
     */
    public static synchronized PurgeResult purge() {
        PurgeResult result = purgeBody(-1);
        if (result.files > 0 || result.rejectFiles > 0) {
            invalidateUsageCache();
        }
        return result;
    }

    /** 代次已变（或 reset）就中止后台清空：返回 true 时调用方必须立刻停止继续删。 */
    private static boolean purgeAborted(int epoch) {
        return epoch >= 0 && epoch != purgeEpoch;
    }

    /** 单测检查点；生产为 null。 */
    private static void runPurgeHook(File target) {
        PurgeHook hook = purgeHook;
        if (hook != null) {
            hook.checkpoint(target);
        }
    }

    /**
     * 清空本体（不加类锁、不动占用缓存）：列两处目录并删文件，供同步 {@link #purge()}
     * 与后台 {@link #purgeAsync(Consumer)} 共用。
     *
     * <p>后台调用传入发起时的代次（{@code epoch >= 0}）：列目录前与每次删除前都复核代次，
     * 删除动作在类锁内完成，reset 后放行也不会继续删新世界投放口 / 拒收区里的文件（G9-S2）。
     * 中止时返回 {@code null}（reset 已经为发起者排在 PURGE_DONE 里的失败回调负责兜底）。
     */
    private static PurgeResult purgeBody(int epoch) {
        if (purgeAborted(epoch)) {
            return null;
        }
        int files = 0;
        long bytes = 0L;
        int sawFiles = 0;
        File music = CatalogStore.musicDir();
        runPurgeHook(music);
        if (purgeAborted(epoch)) {
            return null;
        }
        File[] drop = music.listFiles();
        if (drop != null) {
            for (File file : drop) {
                if (!file.isFile() || !isManaged(file.getName())) {
                    continue;
                }
                if (purgeAborted(epoch)) {
                    return null;
                }
                runPurgeHook(file);
                synchronized (DropStore.class) {
                    if (purgeAborted(epoch)) {
                        return null;
                    }
                    sawFiles++;
                    long size = file.length();
                    if (file.delete()) {
                        files++;
                        bytes += size;
                    } else {
                        Log.warn("drop purge failed name=" + file.getName() + " size=" + size);
                    }
                }
            }
        }
        int rejectFiles = 0;
        long rejectBytes = 0L;
        int sawRejectFiles = 0;
        File reject = rejectDir();
        if (purgeAborted(epoch)) {
            return null;
        }
        runPurgeHook(reject);
        if (purgeAborted(epoch)) {
            return null;
        }
        File[] rejects = reject.listFiles();
        if (rejects != null) {
            for (File file : rejects) {
                if (!file.isFile()) {
                    continue;
                }
                if (purgeAborted(epoch)) {
                    return null;
                }
                runPurgeHook(file);
                synchronized (DropStore.class) {
                    if (purgeAborted(epoch)) {
                        return null;
                    }
                    sawRejectFiles++;
                    long size = file.length();
                    if (file.delete()) {
                        rejectFiles++;
                        rejectBytes += size;
                    } else {
                        Log.warn("reject purge failed name=" + file.getName() + " size=" + size);
                    }
                }
            }
        }
        if (files > 0 || rejectFiles > 0) {
            // 字段名 ASCII：latest.log 是平台编码，中文 grep 不到
            Log.info("purge done drop-files=" + files + " drop-bytes=" + bytes
                + " reject-files=" + rejectFiles + " reject-bytes=" + rejectBytes
                + " (store/ untouched)");
        }
        return new PurgeResult(files, bytes, rejectFiles, rejectBytes, sawFiles, sawRejectFiles);
    }

    /**
     * 异步清空（B5）：`/es clear` 不再在 tick 线程删目录。删除在后台 `explainstone-purge`
     * 执行，结果由主线程 {@link #applyPurgeResults()} 作废占用缓存并回调。
     */
    public static void purgeAsync(final Consumer<PurgeResult> callback) {
        if (callback == null) {
            return;
        }
        final PurgeRequest request;
        synchronized (DropStore.class) {
            request = new PurgeRequest(purgeEpoch, callback);
            PURGE_PENDING.add(request);
        }
        try {
            dispatch(PURGE_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    if (request.epoch != purgeEpoch) {
                        return;
                    }
                    PurgeResult result;
                    try {
                        result = purgeBody(request.epoch);
                    } catch (Throwable t) {
                        Log.warn("drop purge failed", t);
                        // 失败回话要落到 purge_failed，而不是"本来就是空的"
                        result = new PurgeResult(0, 0L, 0, 0L, 1, 0);
                    }
                    if (result == null) {
                        // 代次已变被中止：reset 已经为该请求排在 PURGE_DONE 里的失败回调负责交付
                        return;
                    }
                    completePurge(request, result);
                }
            });
        } catch (RuntimeException e) {
            Log.warn("drop purge schedule failed", e);
            if (cancelPurge(request)) {
                callback.accept(PURGE_FAILED);
            }
        }
    }

    /** 后台完成：请求仍在途（没被 reset 结算）才排进结果队列（调用方不持类锁）。 */
    private static void completePurge(PurgeRequest request, PurgeResult result) {
        synchronized (DropStore.class) {
            if (!PURGE_PENDING.remove(request)) {
                return;
            }
            if (request.epoch != purgeEpoch) {
                PURGE_DONE.add(new PurgeDone(purgeEpoch, request.callback, PURGE_FAILED));
                return;
            }
            PURGE_DONE.add(new PurgeDone(request.epoch, request.callback, result));
        }
    }

    /** 调度失败时撤销在途登记；已被 reset 结算返回 false（不能再回调第二次）。 */
    private static boolean cancelPurge(PurgeRequest request) {
        synchronized (DropStore.class) {
            return PURGE_PENDING.remove(request);
        }
    }

    /** 主线程每 tick 取回后台清空结果（{@link CatalogTicker} 调）：作废占用缓存并按序回调。 */
    static void applyPurgeResults() {
        java.util.List<PurgeDone> applied = new ArrayList<PurgeDone>();
        boolean changed = false;
        PurgeDone done;
        while ((done = PURGE_DONE.poll()) != null) {
            if (done.epoch != purgeEpoch) {
                // 迟到结果不能静默丢回调：换成确定失败结果交付
                if (done.callback != null) {
                    applied.add(new PurgeDone(purgeEpoch, done.callback, PURGE_FAILED));
                }
                continue;
            }
            applied.add(done);
            if (done.result.files > 0 || done.result.rejectFiles > 0) {
                changed = true;
            }
        }
        if (changed) {
            invalidateUsageCache();
        }
        for (PurgeDone item : applied) {
            try {
                if (item.callback != null) {
                    item.callback.accept(item.result);
                }
            } catch (RuntimeException e) {
                Log.warn("drop purge callback failed", e);
            }
        }
    }

    /**
     * 这个文件是不是"可能还在被拷贝"（mtime 在 {@link #SETTLE_MS} 以内）。
     *
     * <p>`store/` 的孤儿清扫也用它：`.ogg.copy` / `.ogg.part` 正在被写时 mtime 一直在动，
     * 挪走就是把一次复制 / 上传打断。共用一个判据，免得两边各自定一个窗口。
     */
    public static boolean isSettling(File file) {
        long mtime = file.lastModified();
        return mtime > 0L && System.currentTimeMillis() - mtime < SETTLE_MS;
    }

    /** 受管文件：{@code .ogg} 与上传/复制的半成品 {@code .ogg.copy}。 */
    private static boolean isManaged(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".ogg") || lower.endsWith(".ogg.copy");
    }

    private static boolean isOgg(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".ogg");
    }

    /**
     * 在 {@code rejected/} 里给这个名字找个落脚处；重名时加时间戳后缀。
     *
     * <p>不加后缀会覆盖上一次被拒的那份——管理员回头找时只剩一份，反而更难对上。
     */
    private static File rejectTarget(String name) {
        return rejectTarget(name, System.currentTimeMillis());
    }

    /**
     * 同 {@link #rejectTarget(String)}，但"被拒收的时刻"由调用方给。
     *
     * <p>判重不只看裸名，也看同毫秒加戳的名字：同一个毫秒里连续拒收两份同名失败品，
     * 旧实现两次算出同一个 {@code base-时刻.ext}，后挪的那份会把前一份覆盖掉（G9-I6）。
     * 冲突时依次追加 {@code -1}、{@code -2}……直到找到空位。
     */
    static File rejectTarget(String name, long nowMs) {
        File dir = rejectDir();
        File target = new File(dir, name);
        if (!target.exists()) {
            return target;
        }
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        String stamped = base + "-" + nowMs;
        File candidate = new File(dir, stamped + ext);
        if (!candidate.exists()) {
            return candidate;
        }
        for (int i = 1; ; i++) {
            candidate = new File(dir, stamped + "-" + i + ext);
            if (!candidate.exists()) {
                return candidate;
            }
        }
    }

    /**
     * 把文件挪进 {@code rejected/}，重名不覆盖（G9-I6）。
     *
     * <p>旧做法是 {@code REPLACE_EXISTING} 直接覆盖同名文件：同一毫秒里连续拒收两份同名失败品，
     * 或者拒收期间有另一个线程也挪同名文件，前一份就无声无息消失了。现在按
     * {@link #rejectTarget(String, long)} 挑不冲突的名字，移动本身不带覆盖选项；若两个线程同时
     * 挑中同一个名字，后到的会捕到 {@link FileAlreadyExistsException}，循环里换下一个序号重试。
     *
     * @param source        要挪走的文件
     * @param name          原文件名（日志与目标名用）
     * @param rejectedAtMs  盖到目标上的"被拒收时刻"
     * @param reason        日志里的稳定词（ASCII）
     * @return 挪好之后的落脚处；失败（目录建不出来 / 文件被占用）返回 {@code null}，源文件留在原地
     */
    private static File moveIntoReject(File source, String name, long rejectedAtMs, String reason) {
        File parent = rejectDir();
        if (!parent.isDirectory() && !parent.mkdirs()) {
            Log.warn("drop reject dir create failed: " + parent);
            return null;
        }
        try {
            while (true) {
                File target = rejectTarget(name, rejectedAtMs);
                try {
                    // 不带 REPLACE_EXISTING：目标已存在时抛 FileAlreadyExistsException，换名重试
                    Files.move(source.toPath(), target.toPath());
                    // 把 mtime 盖成"被拒收的时刻"：拒收区的淘汰按它从旧到新（见 planReject）。
                    // 原件自带的 mtime 是"这首歌多老"，对"哪份失败品该先删"没有意义
                    target.setLastModified(rejectedAtMs);
                    return target;
                } catch (FileAlreadyExistsException e) {
                    // 同毫秒撞名（另一个线程刚抢走这个名字）：循环里换下一个后缀重试
                    continue;
                }
            }
        } catch (IOException e) {
            // 挪不走（被占用 / 权限）就留在原地：下次扫描再试，但一定要说出来
            Log.error("drop reject move failed name=" + name + " reason=" + reason, e);
            return null;
        }
    }

    /** {@code config/explainstone/}；`music/`、`store/`、`rejected/` 都挂在它下面。 */
    private static File modDir() {
        return new File(Explainstone.configDir, Explainstone.MODID);
    }

    /**
     * 把一个"不该留在原处"的文件挪进 {@code rejected/}。
     *
     * <p>给 {@link CatalogStore#sweepOrphans(String)} 复用：建目录、重名改名、把 mtime 盖成
     * "被拒收的时刻"（拒收区的淘汰按它从旧到新，见 {@link DropCapacity#planReject}）这三件事
     * 只写一遍，免得两个入口给出两种"拒收长什么样"。
     *
     * <p>**同盘内是 rename**：`store/` 与 `rejected/` 都挂在同一个 config 目录下，所以这一步几乎
     * 不花时间，也不复制字节（不会因为盘满而只挪过去半份）。
     *
     * @param source 要挪走的文件（必须存在且是普通文件）
     * @param reason 日志里的稳定词（ASCII，例如 `store-orphan`）
     * @return 真的挪过去了没有；失败时文件**留在原地**，下一次清扫再试
     */
    public static boolean moveToReject(File source, String reason) {
        if (source == null || !source.isFile()) {
            return false;
        }
        String name = source.getName();
        long bytes = source.length();
        // 与原件的 mtime 无关：拒收区的淘汰问的是"哪份失败品最老"，不是"这首歌多老"
        File target = moveIntoReject(source, name, System.currentTimeMillis(), reason);
        if (target == null) {
            // 挪不走（被占用 / 权限）就留在原地：不能"假装搬走了"，否则下一次清扫又从头判一遍
            return false;
        }
        invalidateUsageCache();
        Log.warn("store reject name=" + name + " bytes=" + bytes + " reason=" + reason
            + " moved-to=" + target.getAbsolutePath());
        return true;
    }
}
