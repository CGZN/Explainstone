package com.ginka.explainstone.server;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.media.CatalogScan;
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
 *       {@link CatalogStore#sweepOrphans(String)} 会把 `store/` 里**没有被任何条目引用**的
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
 *
 * <p>本类是公共门面与静态状态（用量缓存、清空请求、测试钩子）的持有者；实现按职责分在
 * {@link DropUsage}（占用统计与缓存失效）、{@link DropEviction}（淘汰与拒收）、
 * {@link DropPurge}（同步 / 异步清空与回调交付）。所有公共入口仍在这里，一行转发。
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
    static final int REJECT_AUDIT_EVERY_SCANS = 150;

    /** 距上次检查过了几次重扫（{@link #maybeEnforceRejectLimit()} 自己数）。 */
    static int rejectAuditCount;

    /** 后台清空的线程（B5：/es clear 不在 tick 线程删目录）。 */
    static final ExecutorService PURGE_EXECUTOR = Threads.singleLow("explainstone-purge");

    /** 后台清空的结果（后台放、主线程取，见 {@link #applyPurgeResults()}）。 */
    static final Queue<PurgeDone> PURGE_DONE = new ConcurrentLinkedQueue<PurgeDone>();

    /** 已提交但还没有交付回调的清空请求（含后台在途与结果未 apply 的），由类锁保护。 */
    static final List<PurgeRequest> PURGE_PENDING = new ArrayList<PurgeRequest>();

    /** 清空时的确定失败结果（排空 reset 时交付给被丢弃请求的回调）。 */
    static final PurgeResult PURGE_FAILED = new PurgeResult(0, 0L, 0, 0L, 1, 0);

    static final class PurgeRequest {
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

    static volatile PurgeHook purgeHook;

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

    static volatile TaskQueue taskQueue;

    /** 单测注入调度口子（传 `null` 恢复真实线程池）。 */
    static void setTaskQueueForTest(TaskQueue queue) {
        taskQueue = queue;
    }

    /** 一次后台清空的结果（后台线程放，主线程取）。 */
    static final class PurgeDone {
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
    static String lastNoEvictableKey;
    static long lastNoEvictableAtMs;

    /** 状态不变时同一行"无可淘汰项"WARN 的最短重提间隔。 */
    static final long NO_EVICTABLE_WARN_MS = 60_000L;

    /** 占用统计的缓存（按目录指纹 + 短 TTL；见 {@link DropUsage#dirKey(File)}）。 */
    static final long USAGE_CACHE_TTL_MS = 5000L;
    static String usageCacheKey;
    static long usageCacheAtMs;
    static Usage usageCache;
    static String rejectUsageCacheKey;
    static long rejectUsageCacheAtMs;
    static Usage rejectUsageCache;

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
    static final long SETTLE_MS = 5000L;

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

    /**
     * 现算占用；目录不存在或不可读时返回 0/0（不抛异常）。
     *
     * <p>目录指纹、列目录与逐文件 stat 都是磁盘 IO，按决策 DN 不放在类锁里：类锁只包住
     * 缓存字段的读写（命中判断与写回各一小段）。实现见 {@link DropUsage#usage()}。
     */
    public static Usage usage() {
        return DropUsage.usage();
    }

    /** 拒收区（`rejected/`）的落脚处；与 `music/`、`store/` 并排。 */
    public static File rejectDir() {
        return new File(modDir(), REJECT_DIR);
    }

    /**
     * 拒收区占用（现算口径；同一份目录指纹内走缓存）。实现见 {@link DropUsage#rejectUsage()}。
     */
    public static Usage rejectUsage() {
        return DropUsage.rejectUsage();
    }

    /**
     * 按自己的节拍检查拒收区上限（{@link #REJECT_AUDIT_EVERY_SCANS}）。由扫描节拍调用。
     * 实现见 {@link DropEviction#maybeEnforceRejectLimit()}。
     */
    public static void maybeEnforceRejectLimit() {
        DropEviction.maybeEnforceRejectLimit();
    }

    /**
     * 服务端关停：把节拍与 WARN 去重状态归零（下一个世界从头数，行为固定）。
     *
     * <p>未交付的清空回调**不能静默丢弃**：在途请求与已经完成但还没被主线程取走的结果，
     * 一律换成确定失败结果排进 {@link #PURGE_DONE}（标记为新代次，下一次 apply 交付），
     * 让发起者能收到"没有清掉"的明确回话（G9-S2）。
     */
    public static synchronized void reset() {
        // 统一会话代次由重置入口（ServerState.reset / CatalogStore.reset）先推进；这里只结算在途请求
        int currentEpoch = ServerSessionEpoch.current();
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
            PURGE_DONE.add(new PurgeDone(currentEpoch, callback, PURGE_FAILED));
        }
        rejectAuditCount = 0;
        lastNoEvictableKey = null;
        lastNoEvictableAtMs = 0L;
        DropUsage.invalidateUsageCache();
    }

    /**
     * 拒收区超上限时把**最久以前被拒的**挤掉。实现见 {@link DropEviction#enforceRejectLimit()}。
     *
     * @return 删掉的文件数与释放的字节
     */
    public static Eviction enforceRejectLimit() {
        return DropEviction.enforceRejectLimit();
    }

    /**
     * 把**不合格**的文件挪进 {@code rejected/}：格式不在名单里的与超过单文件上限的（U4）。
     * 实现见 {@link DropEviction#rejectInvalid(long, List)}。
     *
     * @param singleFileLimit 本服单文件上限（{@link DropCapacity#singleFileLimit}）
     * @param formats         投放口认的格式（{@link ServerSettings#formats}，已归一化）
     * @return 挪走的文件数（0 = 没有不合格的）
     */
    public static int rejectInvalid(long singleFileLimit, List<String> formats) {
        return DropEviction.rejectInvalid(singleFileLimit, formats);
    }

    /**
     * 同 {@link #rejectInvalid(long, List)}，但直接吃调用方已经列好的目录属性。
     * 实现见 {@link DropEviction#rejectInvalid(List, long, List)}。
     */
    public static int rejectInvalid(List<CatalogScan.FileInfo> files, long singleFileLimit,
                                    List<String> formats) {
        return DropEviction.rejectInvalid(files, singleFileLimit, formats);
    }

    /**
     * 超总量时把最老的挤掉（U3）。实现见 {@link DropEviction#enforceLimit()}。
     *
     * @return 删掉的文件数与释放的字节
     */
    public static Eviction enforceLimit() {
        return DropEviction.enforceLimit();
    }

    /**
     * 同 {@link #enforceLimit()}，但用调用方已经列好的目录属性。
     * 实现见 {@link DropEviction#enforceLimit(List, long)}。
     */
    public static Eviction enforceLimit(List<CatalogScan.FileInfo> files, long limit) {
        return DropEviction.enforceLimit(files, limit);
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
     * 实现见 {@link DropPurge#purge()}。
     *
     * @return 两处各删掉多少；删不掉的各自留一行 WARN——"清空了"与"删了一半"必须能从返回值和日志里分开
     */
    public static PurgeResult purge() {
        return DropPurge.purge();
    }

    /**
     * 异步清空（B5）：`/es clear` 不再在 tick 线程删目录。删除在后台 `explainstone-purge`
     * 执行，结果由主线程 {@link #applyPurgeResults()} 作废占用缓存并回调。
     * 实现见 {@link DropPurge#purgeAsync(Consumer)}。
     */
    public static void purgeAsync(final Consumer<PurgeResult> callback) {
        DropPurge.purgeAsync(callback);
    }

    /** 主线程每 tick 取回后台清空结果（{@link CatalogTicker} 调）：作废占用缓存并按序回调。 */
    static void applyPurgeResults() {
        DropPurge.applyPurgeResults();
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
    static boolean isManaged(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".ogg") || lower.endsWith(".ogg.copy");
    }

    static boolean isOgg(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".ogg");
    }

    /** 在 {@code rejected/} 里给这个名字找个落脚处（实现见 {@link DropEviction#rejectTarget(String, long)}）。 */
    static File rejectTarget(String name, long nowMs) {
        return DropEviction.rejectTarget(name, nowMs);
    }

    /** {@code config/explainstone/}；`music/`、`store/`、`rejected/` 都挂在它下面。 */
    private static File modDir() {
        return new File(Explainstone.configDir, Explainstone.MODID);
    }

    /**
     * 把一个"不该留在原处"的文件挪进 {@code rejected/}。
     *
     * <p>给 {@link CatalogStore#sweepOrphans(String)} 复用：建目录、重名改名、把 mtime 盖成
     * "被拒收的时刻"（拒收区的淘汰按它从旧到新，见 {@link DropCapacity#planReject}）。
     * 实现见 {@link DropEviction#moveToReject(File, String)}。
     *
     * @param source 要挪走的文件（必须存在且是普通文件）
     * @param reason 日志里的稳定词（ASCII，例如 `store-orphan`）
     * @return 真的挪过去了没有；失败时文件**留在原地**，下一次清扫再试
     */
    public static boolean moveToReject(File source, String reason) {
        return DropEviction.moveToReject(source, reason);
    }
}
