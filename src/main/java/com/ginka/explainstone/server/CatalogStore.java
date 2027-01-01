package com.ginka.explainstone.server;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.AdoptRules;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.media.CatalogScan;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.OggDuration;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.TrackOwner;
import com.ginka.explainstone.playback.PlaybackTimeline;

/**
 * 服务端音频文件列表：内存索引 + 内容寻址实体 + 单调版本号（含 sha1 内容寻址）。
 *
 * <p><b>三份东西，分工见决策 AF</b>：
 * <ul>
 *   <li>{@code music/} —— **投放口**：管理员/上传往这里丢文件；它变没变由 {@link CatalogScan} 的指纹判断；</li>
 *   <li>{@code store/<sha1>.ogg} —— **服务端实体**：登记时从投放口复制过来，之后发数据只读这里（天然去重）；</li>
 *   <li>{@code index.ndjson} —— **唯一事实来源**：重启先读它，再把投放口里新出现的文件合并进来。</li>
 * </ul>
 *
 * <p><b>哈希为什么排队算</b>（决策 AG）：一首 3MB 的歌算 sha1 约 10–20ms，32MB 的上限下能到
 * 一两百毫秒。一次性算完几十首就是好几秒的卡顿，所以排成队列、一次一个。
 *
 * <p><b>但排队不等于"放在 tick 里"</b>：一趟读满 32MB 再写一份到 {@code store/}，放在主线程上就是
 * **一整拍停在那儿**——一次拖进 50 首就是连续 50 拍的重 IO，全服跟着一卡一卡。所以读与写都在
 * {@link HashPipeline} 的后台线程上，主线程只负责「取名字」与「登记结果」；积压时最多
 * `hashThreads` 决定的路数 路并行，登记**按投出顺序**（见 {@link HashPipeline}）。
 *
 * <p><b>版本号与指纹不是一回事</b>（决策 AD）：指纹只用来判断"目录变没变"；
 * 对外的 {@link #version()} 是每次登记/改名 +1 的整数——协议要用 `>` 比较，日志要能看出"第几次变更"。
 *
 * <p><b>U50 拆分后（决策 DK）</b>：本类只保留对外 / 包级门面转发、公共嵌套结果类型、测试注入口与
 * 共享调度口子（{@link #HASH} / {@link #TaskQueue}）；准入住在 {@link CatalogAdmission}，扫描与探测
 * 住在 {@link CatalogScanner} / {@link CatalogMediaProbe}，持久化住在 {@link CatalogPersistence}，
 * 认领住在 {@link CatalogAdoption}，登记 / 删除 / 恢复 / 清扫 / 审计实现住在 {@link CatalogRegistry}。
 *
 * <p>线程：对外方法全部在主线程（ServerTick / 登录事件 / 包处理）调用；facade 方法本身不再持
 * 类锁（决策 DN）：类锁只包住内存读写的小段，`bootstrap` 读盘与长文件 IO 都在锁外执行；
 * 后台线程有四类：{@link HashPipeline} 的哈希任务（不碰静态状态，结果经结果队列交回），
 * {@link CatalogRegistry#RESTORE_EXECUTOR} 的实体补拷贝与 {@link CatalogMediaProbe#PROBE_EXECUTOR}
 * 的时长解析（只读 / 只写文件，结果经各自结果队列交回主线程），{@link CatalogScanner#SCAN_EXECUTOR}
 * 的周期扫描（只列举、读属性、查 `store/` 名单，不碰任何静态状态；结果经
 * {@link CatalogScanner#SCAN_RESULTS} 交回主线程应用），以及 {@link CatalogAdoption#ADOPT_EXECUTOR}
 * 的 `store/` / `cache/` 认领（判合规、删不合规、规范改名、解析页头、复制实体；结果经
 * {@link CatalogAdoption#STORE_ADOPT_DONE} / {@link CatalogAdoption#CACHE_SCAN_DONE} /
 * {@link CatalogAdoption#CACHE_COPY_DONE} 交回主线程登记）。
 * 复制实体（{@link StoreFiles#copy}）可能同时来自这几条线，锁在 {@code StoreFiles} 里。
 */
public final class CatalogStore {

    /** 导入时的哈希调度面（队列 / 线程池 / 投出顺序 / 代次），见 {@link HashPipeline}。 */
    static final HashPipeline HASH = new HashPipeline();

    /**
     * 后台任务的调度口子（单测注入）：把 `ExecutorService.execute` 换成测试自己的队列 / 同步执行，
     * 配合各状态机的 apply* 入口把「提交 → 后台完成 → 主线程应用」拆成确定的几步。
     * 默认 `null` = 照常交给各自的后台线程池。
     */
    interface TaskQueue {
        void execute(ExecutorService fallback, Runnable task);
    }

    private static volatile TaskQueue taskQueue;

    /** 单测注入调度口子（传 `null` 恢复真实线程池）。 */
    static void setTaskQueueForTest(TaskQueue queue) {
        taskQueue = queue;
    }

    static void dispatch(ExecutorService executor, Runnable task) {
        TaskQueue queue = taskQueue;
        if (queue != null) {
            queue.execute(executor, task);
        } else {
            executor.execute(task);
        }
    }

    /** codec 探测口子（单测可替换成计数 / 指定返回值的桩；字段与默认实现住在 {@link CatalogMediaProbe}）。 */
    interface CodecProbe {
        Codec detect(File entity);
    }

    /** 单测注入 codec 探测口子（传 `null` 恢复默认 {@link OggCodec#detect(File)}）。 */
    static void setCodecProbeForTest(CodecProbe probe) {
        CatalogMediaProbe.setCodecProbeForTest(probe);
    }

    /**
     * 认领时的页头探测口子（单测可替换成"读不到"的桩，用来钉死 UNDECIDED 策略）。
     * 默认实现就是 {@link OggCodec#probe(File)}，不改任何行为；字段与默认实现住在 {@link CatalogAdoption}。
     */
    interface AdmissionProbe {
        OggCodec.Head probe(File file);
    }

    /** 单测注入认领页头探测口子（传 `null` 恢复默认 {@link OggCodec#probe(File)}）。 */
    static void setAdmissionProbeForTest(AdmissionProbe probe) {
        CatalogAdoption.setAdmissionProbeForTest(probe);
    }
    // ── ① 构造与目录 ─────────────────────────────────────────────────────────

    private CatalogStore() {
    }

    /** 投放口：管理员直接把 .ogg 丢进来。 */
    public static File musicDir() {
        return AudioStore.musicDir();
    }

    /**
     * 内容寻址实体：`store/<sha1>.ogg`。**服务端内部存储，不要往里放东西**。
     *
     * <p>为什么叫 `store/` 而不叫 `audio/`：它和投放口 `music/` 并排放在 config/explainstone/ 下，
     * 名字比 `music/` 更像"音频文件夹"时，有人会直接把 `.ogg` 拷进来，于是"补歌不生效、
     * 版本不变、日志一个字都没有"——扫描只认 `music/`。**不认旧目录 `audio/`，也不搬它**：
     * 这里不考虑 0.x 的目录布局，放错地方的文件由 {@link CatalogScanner#inspectStore} + {@link CatalogScanner#applyStoreView} 指名报出来。
     */
    public static File audioDir() {
        return StoreFiles.dir();
    }

    // ------------------------------------------------------------------ 加载 / 扫描

    // ── ② 启动与闸 ──────────────────────────────────────────────────────────

    /**
     * 启动 / 换世界时把一切叫醒：读三本账 → 建立基线 → 审计 → 清扫 → 首扫。
     *
     * <p>**它不是"账本读盘"**（见 PLAN §4.14.7）：读盘那一段已经在 2c-2 收进
     * {@link IndexLedger#loadFrom()}，本方法只剩"按顺序叫醒各子系统"的编排。
     *
     * <p>改名（`ensureLoaded` → `bootstrap`）是为了让名字说明它做的事：调用方要的是
     * "可以用了没有"，不是"重新读一遍文件"。
     */
    public static void bootstrap() {
        CatalogPersistence.bootstrap();
    }




    /**
     * 基线可信吗（见 {@link IndexLedger#trusted}）：{@code false} 时所有落盘都被禁，上传也会被拒。
     *
     * <p>顺手跑一次 {@link #bootstrap}——它内部有 5 秒退避，调用方每 tick 问一次也不会变成
     * 每 tick 撞一次坏盘。
     */
    public static boolean isTrusted() {
        return CatalogPersistence.isTrusted();
    }

    /**
     * "现在允许写盘吗"：{@code loaded && !writesBlocked()}。
     *
     * <p>给 {@link HistoryLog} 用——三本账拆出去之后，"禁写"这件事只能有一个判断来源，
     * 各写一份迟早不一致，那就是"停写期间还写盘"那类事故。
     */
    static boolean writesAllowed() {
        return CatalogPersistence.writesAllowed();
    }


    /**
     * 扫一次投放口，把"新出现或内容变了"的名字排进哈希队列（**同步**，在当前线程做完 IO）。
     *
     * <p>只给首次登录的 {@link #ensureScanned()}、手动 {@link #rescanNow()} 与单测用；周期节拍
     * 走 {@link #requestRefreshAsync()}（在后台线程扫、{@link #applyScanned()} 回主线程应用），
     * 不在 tick 线程上列目录。同步扫描会作废更早提交的后台结果。
     *
     * <p>这里**不做哈希**——哈希在 {@link #pumpHashQueue} 里按 tick 摊开。
     *
     * @return true = 有新的待处理项
     */
    public static boolean refreshIfChanged() {
        return CatalogScanner.refreshIfChanged();
    }

    /**
     * 周期扫描的入口（{@link CatalogTicker} 的扫描节拍调）：把"列目录 + 读文件属性 + 查 store/"
     * 交给后台 `explainstone-scan` 线程做，主线程**立刻返回**。
     *
     * <p>结果由下一个 tick 的 {@link #applyScanned()} 应用。同一时间最多一个在途；扫描节拍
     * 比扫描本身还密时直接跳过这一拍（不会排队堆任务）。基线不可信时不提交——那期间扫了也不
     * 该登记（理由见 {@link CatalogScanner#scanOnce}）。
     *
     * @return true = 这次真的提交了后台扫描
     */
    static boolean requestRefreshAsync() {
        return CatalogScanner.requestRefreshAsync();
    }

    /**
     * 异步手动重扫（B5）：{@code /es server rescan} 与集成服的「全局同步」都改走这里。
     * 重 IO（列目录 / 读属性 / 查 store/）在后台线程，主线程只在 {@link #applyScanned()} 里
     * 应用结果并回调；回调在主线程执行，结果口径与同步 {@link #rescanNow()} 相同。
     */
    public static void rescanAsync(final Consumer<RescanResult> callback) {
        CatalogScanner.rescanAsync(callback);
    }

    /**
     * 主线程每 tick 调一次（{@link CatalogTicker}）：取回后台扫描结果并应用。
     *
     * <p>常驻路径：通常第一步检查队列就是空的，几乎零成本。治理（挪走不合格文件 / 淘汰超限）
     * 与审计整理放在类锁之外：前者是文件操作，后者只读扫描列出的名字集合；只有更新指纹 /
     * 排队 / 审计结论这几步才重新拿类锁并复核代次（B3：类锁内不再删挪文件）。
     */
    static void applyScanned() {
        CatalogScanner.applyScanned();
    }

    static boolean isTrustedForScan() {
        return CatalogPersistence.isTrustedForScan();
    }

    static boolean isIndexMissingRead() {
        return CatalogPersistence.isIndexMissingRead();
    }

    /**
     * 索引文件丢了没有：{@code true} = 闸已经触发，`store/` 里还有实体等着被认领。
     *
     * <p>给 {@code /es server adopt} 判"适用条件"，也让命令层能把"索引丢了"与"读盘失败"
     * 分开回话——两种处境下管理员的下一步完全不同。
     */
    public static boolean indexMissing() {
        return CatalogPersistence.indexMissing();
    }


    // ── ③ 查询与只读视图 ───────────────────────────────────────────────────────

    /**
     * 目录里还有这个名字吗。
     *
     * <p>给"正在播的那一首被下架了"用（见 {@code TimelineTicker}）：**只在
     * {@link #isTrusted()} 为真时才有意义**——基线不可信时表是空的（或只有半份），
     * 拿它当"没有这首"会把所有在播的方块一起停掉。
     */
    public static boolean hasTrack(String name) {
        bootstrap();
        synchronized (CatalogStore.class) {
            if (name == null || name.isEmpty()) {
                return false;
            }
            return IndexLedger.CATALOG.entryByName(name) != null;
        }
    }

    /**
     * 曲目的时长（tick）；索引里没有、或还不知道，返回 0。
     *
     * <p>时长优先来自服务端对 `store/&lt;id&gt;.ogg` 页头的解析（{@link OggDuration}）；
     * 解析不出时保持索引里的值不动（可能是旧版本客户端首报留下的），新版本的客户端上报
     * 不再写索引，只作用于方块自己的时间轴（见 {@link #syncDurationFromFile}）。
     */
    public static int durationTicksOf(String name) {
        bootstrap();
        synchronized (CatalogStore.class) {
            TrackId id = name == null ? null : IndexLedger.CATALOG.resolveName(name);
            TrackEntry entry = id == null ? null : IndexLedger.CATALOG.entry(id);
            if (entry == null || entry.durationMs() <= 0L) {
                return 0;
            }
            // 至少 1 tick：上报的毫秒小于 50 时换算成 0 会让调用方以为"还不知道"
            return (int) Math.max(1L, entry.durationMs() / PlaybackTimeline.MILLIS_PER_TICK);
        }
    }

    // ------------------------------------------------------------------ 查询


    /** 当前版本号；0 = 还没加载。 */
    public static int version() {
        bootstrap();
        synchronized (CatalogStore.class) {
            return IndexLedger.version();
        }
    }

    /**
     * 条目快照（按登记顺序）。
     *
     * <p>现在直接给 {@link TrackEntry}（带 id）——线上协议、客户端缓存、索引三处从此是同一种条目，
     * 不再有"扫描结果去掉 id 再拼回去"这种丢信息的转换。
     */
    public static List<TrackEntry> entries() {
        bootstrap();
        synchronized (CatalogStore.class) {
            return IndexLedger.CATALOG.entries();
        }
    }

    public static int size() {
        bootstrap();
        synchronized (CatalogStore.class) {
            return IndexLedger.CATALOG.size();
        }
    }

    /** 名字在不在列表里。 */
    public static boolean contains(String name) {
        bootstrap();
        synchronized (CatalogStore.class) {
            return name != null && IndexLedger.CATALOG.resolveName(name) != null;
        }
    }

    /** 这个 id 在不在列表里（按 id 要文件时的准入判断）。 */
    public static boolean containsId(TrackId id) {
        bootstrap();
        synchronized (CatalogStore.class) {
            return id != null && IndexLedger.CATALOG.entry(id) != null;
        }
    }

    /** id → 条目；没登记过返回 null（上传去重时要拿它的名字回话）。 */
    public static TrackEntry entryOf(TrackId id) {
        bootstrap();
        synchronized (CatalogStore.class) {
            return id == null ? null : IndexLedger.CATALOG.entry(id);
        }
    }

    /** 名字 → id；没登记过返回 null。 */
    public static TrackId idOf(String name) {
        bootstrap();
        synchronized (CatalogStore.class) {
            return name == null ? null : IndexLedger.CATALOG.resolveName(name);
        }
    }

    /**
     * 这个名字在投放口里是否已经有一份还没登记的文件（或正在哈希）（G9-S13）。
     * 上传询问用它占名：否则上传先完成、扫描随后登记投放口同名内容时会把刚登记的条目顶掉。
     */
    static boolean dropNamePending(String name) {
        if (name == null) {
            return false;
        }
        synchronized (CatalogStore.class) {
            if (HASH.isQueuedOrRunning(name)) {
                return true;
            }
        }
        // 磁盘 stat 不持类锁（决策 DN）
        File dir = musicDir();
        return dir != null && new File(dir, name).exists();
    }

    /** id → 名字；没登记过返回 null。 */
    public static String nameOf(TrackId id) {
        bootstrap();
        synchronized (CatalogStore.class) {
            return id == null ? null : IndexLedger.CATALOG.nameOf(id);
        }
    }

    /**
     * 读线程查询（{@code AudioStore} 读线程专用）：只读已加载的内存索引，**不触发 bootstrap / 读盘**；
     * 未加载或读盘失败窗口内返回 {@code null}（AUD-S1-5）。
     */
    static String nameOfForReader(TrackId id) {
        synchronized (CatalogStore.class) {
            return id == null ? null : IndexLedger.CATALOG.nameOf(id);
        }
    }

    /** 读线程版的 id 存在性查询（不触发 bootstrap / 读盘）。 */
    static boolean containsIdForReader(TrackId id) {
        synchronized (CatalogStore.class) {
            return id != null && IndexLedger.CATALOG.entry(id) != null;
        }
    }

    /** 读线程版的名字反查（不触发 bootstrap / 读盘）。 */
    static TrackId idOfForReader(String name) {
        synchronized (CatalogStore.class) {
            return name == null ? null : IndexLedger.CATALOG.resolveName(name);
        }
    }

    /** 读线程版 "保证首扫已提交"：不触发 bootstrap / 读盘（见 CatalogScanner 同名方法）。 */
    static boolean requestEnsureScannedAsyncForReader() {
        return CatalogScanner.requestEnsureScannedAsyncForReader();
    }

    /**
     * 按 **sha1 前缀**找条目（管理员用 {@code store/<sha1>.ogg} 或摘要前 8 位下架时用）。
     *
     * <p>返回列表而不是单个：前缀天然可能撞车，**撞了就得多给几位**，不能随便挑一个删掉。
     * 结果按名字排序，让"对上了哪几首"的提示每次一致。
     */
    public static List<TrackEntry> findByPrefix(String hexPrefix) {
        bootstrap();
        synchronized (CatalogStore.class) {
            List<TrackEntry> hits = new ArrayList<TrackEntry>();
            if (hexPrefix == null || hexPrefix.isEmpty()) {
                return hits;
            }
            String prefix = hexPrefix.toLowerCase(Locale.ROOT);
            for (TrackEntry entry : IndexLedger.CATALOG.entries()) {
                if (entry.id().hex().startsWith(prefix)) {
                    hits.add(entry);
                }
            }
            Collections.sort(hits, new java.util.Comparator<TrackEntry>() {
                @Override
                public int compare(TrackEntry a, TrackEntry b) {
                    return a.name().compareToIgnoreCase(b.name());
                }
            });
            return hits;
        }
    }

    /**
     * 保证"索引读过 + 目录至少扫过一次"。
     *
     * <p>用途：第一次有人要列表/要文件时，不必等 {@link CatalogTicker} 的扫描节拍（默认 1–2 秒，间隔见 `settings.json`）。
     * **注意它不负责算哈希**——哈希要按 tick 摊（决策 AG），所以刚扫描完的那一瞬间列表可能还短，
     * 几秒后才补齐；这是有意的，不要为了"立刻完整"把哈希塞进这条路。
     */
    public static void ensureScanned() {
        CatalogScanner.ensureScanned();
    }

    /**
     * 首次登录时保证"索引读过 + 扫描已提交"（B5）：只提交后台扫描，不在 tick 线程列目录。
     * 同步 {@link #ensureScanned()} 保留给单测与需要立即可见结果的路径。
     *
     * @return true = 真的提交了一轮后台扫描
     */
    public static boolean requestEnsureScannedAsync() {
        return CatalogScanner.requestEnsureScannedAsync();
    }

    /** 曲库总占用（字节）：**索引里所有条目**的大小之和（不是 `store/` 目录的实测占用），
     *  `/es server usage` 用它报账，`storeLimitBytes` 也按它判。 */
    public static long storeBytes() {
        return CatalogAdmission.storeBytes();
    }

    /** 曲库条目数（不是实体文件数：实体可能缺、也可能多）。 */
    public static int trackCount() {
        bootstrap();
        synchronized (CatalogStore.class) {
            return IndexLedger.CATALOG.size();
        }
    }

    /** 某个玩家已上传的总字节数（配额判定用）。只算"上传"的，管理员放进投放口的不算谁的。 */
    public static long uploadedBytesOf(String playerUuid) {
        return CatalogAdmission.uploadedBytesOf(playerUuid);
    }

    /** 某个玩家已上传的曲目数（配额判定用）。 */
    public static int uploadedCountOf(String playerUuid) {
        return CatalogAdmission.uploadedCountOf(playerUuid);
    }


    // ------------------------------------------------------------------ 时长

    /**
     * 名字 → 首次进列表的毫秒时刻；{@code -1} = **还没登记**（刚拷进投放口、哈希还没轮到）。
     *
     * <p>返回 -1 而不是 0：0 在 {@link TrackOwner} 里表示"升级前的老条目"（那时没有这个字段），
     * 它是**真的老**，淘汰时排最前；而"还没登记"是**最新**的，两者不能混成一个值。
     */
    public static long addedAtOfName(String name) {
        bootstrap();
        synchronized (CatalogStore.class) {
            if (name == null) {
                return -1L;
            }
            TrackId id = IndexLedger.IDS.get(name);
            if (id == null) {
                return -1L;
            }
            TrackOwner owner = IndexLedger.OWNERS.get(id);
            return owner == null ? 0L : owner.addedAt();
        }
    }


    /**
     * 下发用的**简表**：只有内容 id，没有名字。
     *
     * <p>客户端拿它做上传前的第一道比对（只比哈希），所以名字一个字节都不用发——
     * 512 条 × 40 位十六进制 ≈ 21 KB，整份一个包就装得下（上限 32 KB）。
     */
    public static List<TrackId> deletedIds() {
        bootstrap();
        synchronized (CatalogStore.class) {
            return DeletedLedger.ids();
        }
    }

    /** 这份内容在删除账本里吗。**服务端才是权威**：客户端那份镜像可能落后 10 秒。 */
    public static boolean isDeleted(TrackId id) {
        bootstrap();
        synchronized (CatalogStore.class) {
            return DeletedLedger.contains(id);
        }
    }

    /** 账本版本（见字段注释）；下发给客户端的那份简表用它判"要不要更新"。 */
    public static int deletedVersion() {
        bootstrap();
        synchronized (CatalogStore.class) {
            return DeletedLedger.version();
        }
    }



    // ── ④ 扫描与投放口治理 ──────────────────────────────────────────────────────

    /**
     * 管理员要的"现在立刻重扫一遍"（{@code /es server rescan}；OP 与控制台可用）。
     *
     * <p>与每 1–2 秒一轮的自动扫描（间隔见 `settings.json`）是**同一条路**，只是把"指纹没变就提前返回"这一步跳过：
     * 扫描、投放口治理、拒收区上限、实体审计全部照旧跑一遍，因此不会出现"手动重扫和平时扫出
     * 两种结果"这种第二套口径。之后新增 / 变过的文件照常排队，哈希仍按 tick 摊开（不在这里
     * 抢主线程），所以命令回话先给"排队多少首"，几秒后列表才补齐。
     *
     * <p><b>它不重新哈希"大小与 mtime 都没变"的文件</b>：判据就是 {@link CatalogScanner#isUnchanged}，
     * 与自动扫描完全一致。要强制换掉一份同大小、同时间戳的内容，先 touch 一下那个文件。
     *
     * <p>`store/` 不是发现源（决策 AF）：这里做的是实体审计——看索引里的条目还在不在、
     * 该补的补、两处都没有的摘掉。往 `store/` 里直接丢文件仍然不会被登记。
     */
    public static RescanResult rescanNow() {
        return CatalogScanner.rescanNow();
    }

    /**
     * 把 `store/` 里**没有任何条目引用**的文件挪进 `rejected/`。
     *
     * <p>为什么要有：`store/` 是内部存储，但它是普通目录——上传中断、复制中断、改过名字、
     * 索引被手工编辑过，都会在这里留下"没人认领"的字节。它们既不会被列表发出去、也不会被扫描看到，
     * 只是静静占盘，而下次 `adopt` 还要拿它们逐个判合规。
     *
     * <p>**什么时候跑**：服务端启动、玩家登录、玩家登出（{@code Explainstone#serverStarting} 与
     * {@link CatalogTicker}）。这三个时刻没有正在进行的列表变更，挪文件不会和扫描 / 上传交错。
     *
     * <p>**什么算孤儿**：
     * <ul>
     *   <li>名字像实体（`<sha1>.ogg`）但索引里没有这个 id；</li>
     *   <li>半成品（`.ogg.copy` / `.ogg.part` / `.ogg.rename`）——崩溃 / 中断的残留，下一次复制或
     *       上传会重新生成；</li>
     *   <li>其他任何普通文件（`store/` 里不该有，扫描也永远看不到它们）。</li>
     * </ul>
     * 子目录与特殊文件一概不动。
     *
     * <p>**两条保护，缺一不可**：
     * <ol>
     *   <li>mtime 在 {@link DropStore#isSettling} 窗口内的不碰：那是正在写的上传（`.part`）或
     *       复制（`.copy`），挪走就是把一次进行中的写入打断；</li>
     *   <li>索引不可信（`indexMissing` / 读盘失败）时**一个实体都不挪**：那时候"索引里没有"
     *       不等于"没人要"，挪走等于把整个 `store/` 搬进拒收区。残片与怪名字与索引无关，
     *       照常清——它们在任何状态下都不是数据。</li>
     * </ol>
     *
     * <p>挪进 `rejected/` 而不是删：这些字节可能是唯一一份真身，管理员还能自己看一眼；
     * 拒收区本来就有上限（{@link DropCapacity#planReject}）与清空入口（{@code /es clear}）。
     *
     * @param trigger 日志里的来源（`startup` / `login` / `logout`），用来分辨是谁触发的
     */
    public static OrphanSweep sweepOrphans(String trigger) {
        return CatalogRegistry.sweepOrphans(trigger);
    }

    /**
     * 异步孤儿清扫（B5）：登录 / 下线不再在 tick 线程里列举 `store/` 并挪文件。
     *
     * <p>在类锁内取一份"哪些 id 还被引用"的快照与代次，重 IO（列目录、判孤儿、挪进 `rejected/`）
     * 交给后台 `explainstone-sweep`；索引不可信时不做实体判定。同一时间最多一个在途，重复触发
     * 直接忽略。{@link #reset()} 推进代次，后台任务在开始前核一次代次；已在遍历中的 sweep 不会被中断（见附录 G.9）。
     */
    public static void sweepOrphansAsync(final String trigger) {
        CatalogRegistry.sweepOrphansAsync(trigger);
    }

    // ── ⑤ 导入管道（哈希 → 登记） ─────────────────────────────────────────────────

    /**
     * 哈希队列是不是已经跑空：没有待算的名字，也没有在飞的任务（或等主线程登记的结果）。
     *
     * <p>{@code CatalogTicker} 用它决定"现在能不能喊一声目录变了"：一批文件同时落进投放口时，
     * 中途每一次登记都喊，客户端就会被拉着反复拉整份列表；等队列空了再喊，只需一次。
     *
     * <p>**别把它当成"目录已经稳定"**——刚算完的这一批是稳定了，但下一拍的重扫随时可能发现新文件。
     * 它只回答"手上这一批处理完了没有"。
     */
    public static boolean hashQueueIdle() {
        return CatalogRegistry.hashQueueIdle();
    }

    /**
     * 推进哈希队列（每个 tick 调一次）。
     *
     * <p>只做三件轻活：登记上一轮算好的结果、取名字、把任务丢给后台。**整读文件与整写实体都不在
     * 这里**——那两步在 {@link HashPipeline} 上做，主线程这一段只有几次 `isFile()`。
     *
     * <p>这一拍投几个由积压决定：队列里只有一首就只投一首，有积压才填满到
     * `hashThreads` 决定的路数。算完不直接登记，见 {@link HashPipeline#drain}。
     *
     * <p>任何一步失败都只记一行日志并跳过这个名字——**不能让一个坏文件挡住后面几十首**。
     *
     * @param allowParallel 允许积压时两路并行。集成服务端为 {@code true}；专用服为 {@code false}
     *                      ——那边可能是机械盘或网络盘，两路读会把寻道打散，整批反而更慢
     */
    public static void pumpHashQueue(boolean allowParallel) {
        CatalogRegistry.pumpHashQueue(allowParallel);
    }




    // ── ⑥ 上传收尾与认领门面 ──────────────────────────────────────────────────

    /**
     * 登记一份**玩家上传**的内容。调用前 `store/<id>.ogg` 必须已经就位。
     *
     * <p>与扫描路径 {@link CatalogRegistry#register} 的区别只有三处：
     * <ol>
     *   <li>没有投放口原件，所以**不写 IndexLedger.MTIME**——`music/` 里没这个文件，写一个 mtime 只会让
     *       下一次扫描认为"文件变了"（其实根本没有文件可扫）；</li>
     *   <li>写来源记录（owner），个人配额靠它统计；</li>
     *   <li>**同内容换名不自动改名**：上传是显式声明，但别人可能正引用着旧名字，
     *       悄悄改名会让那些方块一起显示"缺失"。返回 {@link TrackCatalog.AddResult#ALREADY_PRESENT}，
     *       由调用方告诉上传者"这份内容已经在列表里，名字是 X"。</li>
     * </ol>
     *
     * @param freshContent 三处都没有这份内容（{@link com.ginka.explainstone.logic.SubmissionRule}）。
     *                     为 {@code false} 时条目照登、**归属不写**：盘上已有残留说明这份内容
     *                     不是他带来的，记他名下会把他没贡献的体积算进他的配额
     */
    public static TrackCatalog.AddResult registerUploaded(TrackId id, String name,
                                                                      long sizeBytes, String ownerName,
                                                                      String ownerUuid, long addedAt,
                                                                      boolean freshContent) {
        return CatalogRegistry.registerUploaded(id, name, sizeBytes, ownerName, ownerUuid, addedAt,
            freshContent);
    }

    /**
     * 同 {@link #registerUploaded}，但编码与时长已由后台线程从落好的 `store/&lt;id&gt;.ogg` 解析好
     * （上传收尾线程用：校验 / 落盘 / 读页头都在后台做完，主线程只做内存登记与落账，不碰文件 IO）。
     */
    static TrackCatalog.AddResult registerUploadedKnown(TrackId id, String name,
                                                                     long sizeBytes, String ownerName,
                                                                     String ownerUuid, long addedAt,
                                                                     boolean freshContent, Codec codec,
                                                                     long durationMs) {
        return CatalogRegistry.registerUploadedKnown(id, name, sizeBytes, ownerName, ownerUuid,
            addedAt, freshContent, codec, durationMs);
    }







    /**
     * **认领 `store/` 里的实体**（{@code /es server adopt}；OP 与控制台可用）。
     *
     * <p>只在一个状态下可用：索引这一份**没有可用内容**（文件不见了，或被截成 0 字节 / 读不出来），
     * 而 `store/` 里还留着实体（{@link IndexLedger#indexMissing}）。正常状态下这条命令没有意义——列表本来就有
     * 条目，再"认领"一遍只会被 {@link TrackCatalog#add} 判成 ALREADY_PRESENT。
     *
     * <p>做三件事：
     * <ol>
     *   <li>**判合规**（{@link AdoptRules}）：名字必须是 `<sha1>.ogg`、体积大于 0、页头认得出
     *       Vorbis / Opus。不合规的直接删——`store/` 是内容寻址目录，那些字节本来就不可能被
     *       发送路径认出来，留着只占盘。中间文件（`.ogg.copy` / `.ogg.part`）不动。</li>
     *   <li>**强制认领**留下的：不看配额、不看来源，名字优先取内容历史里该 id 最后一次的名字
     *       （`history.ndjson` 里就有），没有就退回 `<sha1>.ogg`。</li>
     *   <li>**记账**：历史里记一条 {@link History.Kind#ADOPTED}，来源写 {@code unknown}——
     *       这条时间线要说的正是"这份内容的来源已经无从查起"；账本里若记着"删过"，一并抹掉
     *       （列表里有它、又提示"服务端删过"，玩家每次提交都会被多问一句）。</li>
     * </ol>
     *
     * <p>做完建立基线（{@link IndexLedger#trusted} = true）并整份压缩落盘：此刻盘上还没有索引，追加没有意义。
     * 顺序是"先改内存、再写盘"——写盘失败时内存里仍是这份认领结果，下一次 flush 会再试。
     */
    public static AdoptResult adoptStore() {
        return CatalogAdoption.adoptStore();
    }

    /**
     * 非阻塞入口（{@code /es server adopt} 用）：扫描 / 删改 / 解析时长全在
     * {@link CatalogAdoption#ADOPT_EXECUTOR} 上做，主线程在 {@link #applyAdoptions()} 里登记并把结果交给
     * {@code callback}（**回调总在主线程上**；参数会等下一/几拍 tick）。
     */
    public static void adoptStoreAsync(final Consumer<AdoptResult> callback) {
        CatalogAdoption.adoptStoreAsync(callback);
    }

    /**
     * **把本机 `cache/` 里"曲库没有"的内容收进 `store/`**（{@code /es adoptcache}）。
     *
     * <p>为什么需要：多人下载落的是 {@code cache/<sha1>.ogg}——那是**别人那个服**在这台机器上的
     * 副本，只服务于"那个服"、不参与本地列表；换服或清缓存就没了。收进 `store/` 之后它们才成为
     * "我的曲目"：进列表、能播，重启与清扫都不会动它们。
     *
     * <p>做法是「登记 + 搬字节」，顺序不能反：
     * <ol>
     *   <li>按 id 判曲库有没有（{@link TrackCatalog#entry}）：已经有就跳过，**不改目录、不涨版本**；</li>
     *   <li>名字优先取内容历史里最后一次用过的那个（{@link CatalogAdmission#historyNameOf}），没有就退回
     *       `<sha1>.ogg`——与 {@code /es server adopt} 同一条规则（{@link CatalogAdmission#adoptedName}）。
     *       从别的服取回来的内容，本地历史里通常没有名字，所以大多数条目会是哈希名；</li>
     *   <li>登记走 {@link CatalogRegistry#register}：它顺手把实体复制进 `store/`（已存在就跳过），并写索引、
     *       涨版本、标脏——于是 `store/` 里这份**立刻有了索引条目**，不会被
     *       {@link #sweepOrphans} 当孤儿清走（这是这步必须先登记的原因）；</li>
     *   <li>复制成功、且 `store/` 那份字节数对得上，才删 `cache/` 那份（"移动"）。删不掉就留着：
     *       两份内容相同，多占的是缓存，不是数据。</li>
     * </ol>
     *
     * <p>**只收合规的量**（名字 `<sha1>.ogg`、非 0 字节、页头认得出 Vorbis / Opus，
     * 判据就是 {@link AdoptRules#check}）：不合规的留在 `cache/` 原地——那不是我们的目录，
     * 替玩家决定"这份没用了"是越界。
     *
     * <p>**索引不可信时一个都不收**：与 {@link #rescanNow()} / {@link #sweepOrphans} 同一条底线，
     * 那时"曲库有没有"这个问题没有答案。
     */
    public static CacheAdoptResult adoptCache() {
        return CatalogAdoption.adoptCache();
    }

    /**
     * 非阻塞入口（`/es adoptcache` 用）：扫描 / 复制都在 {@link CatalogAdoption#ADOPT_EXECUTOR} 上做，
     * 主线程只做内存登记与删缓存；结果经 {@link #applyAdoptions()} 交 {@code callback}。
     */
    public static void adoptCacheAsync(final Consumer<CacheAdoptResult> callback) {
        CatalogAdoption.adoptCacheAsync(callback);
    }

    /**
     * 主线程每 tick 取回认领作业的后台结果（{@link CatalogTicker} 调）。
     *
     * <p>类锁只包住内存状态的推进；真正的回调（回聊天框 / 审计）在锁外执行，
     * 免得回调里再碰 {@code CatalogStore} 的其他同步入口时把锁嵌套出意外。
     */
    static void applyAdoptions() {
        CatalogAdoption.applyAdoptions();
    }

    // ── ⑦ 单条动作与审计门面 ─────────────────────────────────────────────────────

    /**
     * **下架一首歌**：删 {@code store/<id>.ogg} 与投放口原件，再摘索引条目（U7，管理员专属）。
     *
     * <p><b>为什么必须两处一起删</b>（PLAN §4.13 U3 限制④）：只剩 {@code store/} 时，
     * {@code auditEntities} 下轮就从投放口原件重建；只剩投放口时，下一轮扫描会把
     * 同一个文件重新登记回来——两种"删除"都会表现为"删了又出现"。
     *
     * <p><b>删不干净就不摘条目</b>：文件被播放器占着（Windows）时删除会失败，这时保留条目、
     * 返回 {@code ok=false}，管理员能重试；硬摘条目只会让"文件还在、列表里没了"变成更难查的状态。
     *
     * @param actor 操作者名（审计与历史里记这个）
     */
    public static DeleteResult deleteTrack(TrackId id, String actor) {
        return CatalogRegistry.deleteTrack(id, actor);
    }

    /**
     * 非阻塞下架入口（/es delete 用，决策 DN）：文件删除交给后台线程，条目摘除与回话/审计
     * 由主线程在 {@link #applyDeletes()} 里完成（下一/几拍 tick）。
     */
    public static void deleteTrackAsync(final TrackId id, final String actor,
                                        final Consumer<DeleteResult> callback) {
        CatalogRegistry.deleteTrackAsync(id, actor, callback);
    }

    /** 主线程每 tick 取回后台下架结果（{@link CatalogTicker} 调）：摘条目、记日志并回调。 */
    static void applyDeletes() {
        CatalogRegistry.applyDeletes();
    }



    /**
     * 从 `store/&lt;id&gt;.ogg` 同步权威时长到索引（{@code REPORT_DURATION} 到达时调用）。
     *
     * <p><b>不在 tick 线程读盘</b>：页头解析由登记 / 补拷贝在后台做好并存进
     * {@link CatalogMediaProbe#SERVER_DURATIONS}；本方法只查缓存。缓存未命中（典型是重启后第一次碰到某 id）时
     * 交给 {@link CatalogMediaProbe#PROBE_EXECUTOR} 解析并**立刻返回 false**，下一拍 {@link #applyDurationSyncs()}
     * 回填缓存并改正索引（时间轴由 {@code TimelineTicker} 随后对齐）。
     *
     * <p><b>客户端报上来的数值不再写进全局索引</b>：48 格内任何玩家都能伪造这个数；若按
     * "首个有效上报者胜出"落盘，一首曲目的时长就成了全服持久事实（所有引用它的方块一起中招），
     * 而服务端明明有文件却可能因为读不出页头（冷门编码 / 截断）把权交给客户端。现在：
     * <ul>
     *   <li>**能读出文件时长就以文件为准**：{@code store/&lt;id&gt;.ogg} 的 Ogg 页头/granule
     *       （{@link OggDuration}）是唯一权威值；索引里的旧值若与它不同（包括旧版本被客户端
     *       首报写坏的），直接改正——向上向下都改；</li>
     *   <li>**读不出文件时长就不落盘**：返回 false，什么都不写。调用方
     *       （{@code PacketSpeakerAction} 的 {@code REPORT_DURATION} 分支）只把客户端报值
     *       交给**当前方块自己的时间轴**兜底（{@code SpeakerTileEntity.reportDuration}，
     *       同一方块只认第一个有效值、值域夹进 1 秒–30 分钟），不跨方块、不持久进索引；</li>
     *   <li>**列表外的名字**：没有 id，也没有可持久化的位置，直接返回 false。</li>
     * </ul>
     *
     * @param name 曲目名（方块 NBT 里存的那个名字）
     * @return 条目存在且服务端解析出了权威时长（并已校正索引）时为 true
     */
    public static boolean syncDurationFromFile(String name) {
        return CatalogMediaProbe.syncDurationFromFile(name);
    }

    /**
     * 主线程每 tick 取回后台时长解析结果（{@link CatalogTicker} 调）：
     * 回填 {@link CatalogMediaProbe#SERVER_DURATIONS}，索引条目还在且时长不同就按文件权威值改正并落盘。
     */
    static void applyDurationSyncs() {
        CatalogMediaProbe.applyDurationSyncs();
    }

    /**
     * 主线程每 tick 取回后台 codec 探测结果（{@link CatalogTicker} 调）：条目还在且编码不同就
     * 改正编码并记脏回写；探测结果 {@link Codec#UNKNOWN} 时保持 Vorbis 兜底不动。
     */
    static void applyCodecProbes() {
        CatalogMediaProbe.applyCodecProbes();
    }

    /**
     * 保证 `store/<id>.ogg` 存在；投放口里还有原件就把补拷贝排进后台线程。
     *
     * <p>为什么需要：`store/` 是服务端实体，但它是普通目录，人可能删掉/搬走里面的文件
     * （实测有人把 `store/*.ogg` 当垃圾清了）。实体没了只靠"回落投放口原件"能播，
     * 可一旦管理员再删掉投放口原件，这首就彻底没了。这里在发文件前或实体审计时排一次补拷贝。
     *
     * <p><b>不要在调用线程上拷</b>：调用方全在服务端 tick 线程（审计每 5–10 秒最多挑一份、
     * 下载按分片请求触发），而整文件复制最长 32 MiB，机械盘上会卡 tick 数秒。这里只做 stat 与
     * 把任务交给 {@link CatalogRegistry#RESTORE_EXECUTOR}，立刻返回；同一 id 在途时不重复排，队列满额时拒绝。
     *
     * @return 实体当前已经可用，或补拷贝已受理（排队 / 正在拷）。**此刻能不能发文件仍要自己看
     *         `store/<id>.ogg` 是否存在且非空**（{@code AudioStore} 会继续回落投放口原件）
     */
    public static boolean ensureEntity(TrackId id, String name) {
        return CatalogRegistry.ensureEntity(id, name);
    }

    /** 读线程版实体补拷贝：不触发 bootstrap / loadFrom（AUD-S1-5）。 */
    static boolean ensureEntityForReader(TrackId id, String name) {
        return CatalogRegistry.ensureEntityForReader(id, name);
    }


    /**
     * 主线程：把后台补拷贝交回的结果落到索引（{@code CatalogTicker} 每 tick 调一次）。
     *
     * <ul>
     *   <li>条目还在：清一下时长缓存，把后台解析出的时长当作权威值改正索引
     *       （此前实体缺失时 {@code SERVER_DURATIONS} 缓存过 0，索引里可能还留着客户端首报）；</li>
     *   <li>条目已不在（后台拷贝期间被下架 / 改名）：原子改名写回的实体是孤儿，当场删掉，
     *       不留到下一次 {@code sweepOrphans}。</li>
     * </ul>
     */
    static void applyRestoredEntities() {
        CatalogRegistry.applyRestoredEntities();
    }

    /**
     * 下载路径发现"实体发不出去、又没有原件"时登记一下，下一轮审计处理
     * （见 {@link EntityAuditor#suspect(TrackId)}）。
     */
    public static void suspectBrokenEntity(TrackId id) {
        CatalogRegistry.suspectBrokenEntity(id);
    }


    // ── ⑧ 落盘、版本与脏标记 ─────────────────────────────────────────────────────

    /** 取走"有没有变化"的标记：{@link CatalogTicker} 在看家节拍用它决定要不要广播。 */
    public static boolean takeDirty() {
        return CatalogPersistence.takeDirty();
    }
    // ------------------------------------------------------------------ 生命周期

    /**
     * 服务端关停：把整份内存索引丢掉。**只清内存，不碰磁盘**。
     *
     * <p>为什么要有这一步：这些字段全是 {@code static}，而 mod 类只加载一次——单人游戏退出存档、
     * 再进另一个存档（或换一个专用服配置重启）时，进程不换、类不换，`loaded` 还是 true，
     * 于是**新世界直接沿用上一个世界的列表**：版本号从上一个世界接着涨、`music/` 与 `store/`
     * 指向上一个存档的目录、投放在旧目录里的文件被当成"这个世界也有"。症状是"进存档后列表里
     * 有一堆听不了的歌"，而日志里连一行 `catalog dir=` 都没有（因为它没重新加载）。
     *
     * <p>写盘在后台线程上，所以"内存改过了"不等于"盘上已经有了"。
     * 所以关停时要 {@link WriteQueue#flushAndWait(long)} 等最后一次落完——等不到（超时）只记一行，
     * 该关还是关：文件还在 {@code music/}，下次启动会重扫，只是版本号会回退。{@code dirty} 只是
     * "要不要广播"的标记，关停时没有客户端可广播。
     *
     * <p>`loaded=false` 是这里唯一真正重要的一行：下一次 `bootstrap` 会重新读 index.ndjson、
     * 重扫投放口、重算待哈希队列。
     */




    public static void reset() {
        CatalogPersistence.reset();
    }
    /**
     * 把攒下的变更交给 {@link WriteQueue}（{@link CatalogTicker} 每个看家节拍调一次）。
     *
     * <p><b>这里只编码增量行，不写盘</b>：一次上传/扫描改几条就编几条（几十到几百字节），
     * 与库的总规模无关。序列化与写盘仍在
     * {@code explainstone-writer} 上，落盘时刻由 {@code WriteSchedule} 定（静默 1 秒 / 最迟 2 秒）。
     *
     * <p><b>什么时候转成压缩</b>，三条路：
     * <ol>
     *   <li>这一轮脏的 id 超过全表一半（或超过 {@link CatalogPersistence#MAX_DELTA_ROWS}）：编 500 行 put 不比
     *       写一份全量省，而且留下更多历史行等下一轮压缩来吃；</li>
     *   <li>历史待追加事件攒到 {@link HistoryLog} 的待追加上限（`MAX_PENDING`）：压缩天然包含它们；</li>
     *   <li>文件已经长了（{@link WriteQueue#shouldCompact}）——**即使这一轮没有新变更也要压**：
     *       追加写会让文件无限长，只有压缩能把它收回去。</li>
     * </ol>
     *
     * <p>两次写盘之间没有跨文件事务：三份文件各写各的，先写哪个都不影响正确性
     * （最坏是崩溃时索引多一条、账本少一条；前者下一轮扫描会自愈，后者只影响"要不要提示删过"）。
     *
     * <p><b>多一条前置判据</b>：盘上那份文件比已知基线**小**（被删 / 被截断）时，
     * 这一轮不追加、直接整份重写。判据来自 {@link WriteQueue#baselineLost}（定时看门狗：
     * 没人写、只是文件被删）与 {@link WriteQueue#rebuildNeeded}（写线程在"写之前那一刻"发现，
     * 覆盖看门狗之后、这次写落地之前的那几百毫秒）。不这么做的话，下一次追加会在 0 字节上
     * 重建一个"只有后几行"的文件：重启读得出来（{@code ok=true}）、条目却少一大半，
     * 而且绕过"索引丢了"的闸——"列表全部变成已删除"就是这么来的。
     */
    public static void flushDeferred() {
        CatalogPersistence.flushDeferred();
    }
    /** 扫描路径的索引写盘：先攒着，由 {@link #flushDeferred()} 合并提交。 */
    static void saveIndexDeferred() {
        CatalogPersistence.saveIndexDeferred();
    }
    /** 扫描路径的历史写盘：同上。 */
    static void saveHistoryDeferred() {
        CatalogPersistence.saveHistoryDeferred();
    }
    /**
     * 立即提交索引（玩家显式动作：上传、下架、时长修正）。
     *
     * <p>"立即"= 不等静默，**不是**在主线程上写：写盘永远在 {@code explainstone-writer} 上。
     * 顺手取消掉攒着的那次，免得稍后再写一遍同样的内容。
     */
    static void saveIndexNow() {
        CatalogPersistence.saveIndexNow();
    }
    /** 立即提交历史（玩家显式动作）。 */
    static void saveHistoryNow() {
        CatalogPersistence.saveHistoryNow();
    }
    /** 立即提交账本。 */
    static void saveDeletedNow() {
        CatalogPersistence.saveDeletedNow();
    }
    /** 手动重扫的结果。{@code ok=false} = 基线读不出来，什么都没扫。 */
    public static final class RescanResult {
        public final boolean ok;
        /**
         * 拒绝的原因是不是"索引文件不见了、`store/` 里却还有实体"。
         *
         * <p>与"读盘失败"分开报：两者的处置完全不同——前者要管理员做决定
         * （{@code /es server adopt} 或恢复备份），后者只是等 5 秒重试。
         */
        public final boolean indexMissing;
        /** 投放口里被扫描到的 `.ogg` 数（不含被拒收 / 被忽略的）。 */
        public final int files;
        /** 这次新排进哈希队列的（含之前没算完的）。 */
        public final int queued;
        public final int missing;
        public final int restored;
        public final int dropped;
        public final int deferred;

        RescanResult(boolean ok, boolean indexMissing, int files, int queued, int missing,
                     int restored, int dropped, int deferred) {
            this.ok = ok;
            this.indexMissing = indexMissing;
            this.files = files;
            this.queued = queued;
            this.missing = missing;
            this.restored = restored;
            this.dropped = dropped;
            this.deferred = deferred;
        }
    }

    /** 认领的结果（{@code /es server adopt}）。 */
    public static final class AdoptResult {
        /** 真的执行了（可能一首都没认领，比如 `store/` 里只剩中间文件）。 */
        public final boolean ok;
        /** 没执行，而且是"`store/` 读不出名单"（另一个没执行的原因是忙，见 {@link #busy}）。 */
        public final boolean unreadable;
        /** 没执行，因为上一次认领还在后台进行中（G.8 A4：与"不需要认领"分开回话）。 */
        public final boolean busy;
        /** 认领进列表的实体数。 */
        public final int adopted;
        /** 判为不合规、删掉的实体数。 */
        public final int dropped;
        /** 账本里"删过"被抹掉的条数（认领回来的内容不该再问"服务端删过"）。 */
        public final int cleared;
        /** 名字取自内容历史的条数（其余是 `<sha1>.ogg`）。 */
        public final int named;

        AdoptResult(boolean ok, boolean unreadable, int adopted, int dropped, int cleared,
                    int named) {
            this(ok, unreadable, false, adopted, dropped, cleared, named);
        }

        AdoptResult(boolean ok, boolean unreadable, boolean busy, int adopted, int dropped,
                    int cleared, int named) {
            this.ok = ok;
            this.unreadable = unreadable;
            this.busy = busy;
            this.adopted = adopted;
            this.dropped = dropped;
            this.cleared = cleared;
            this.named = named;
        }
    }

    /**
     * 一次 `store/` 孤儿清扫的结果。
     */
    public static final class OrphanSweep {
        /** 挪进 `rejected/` 的文件数。 */
        public final int moved;
        /** 留在 `store/` 里的文件数（索引引用的实体、正在写的半成品、索引不可信时的全部实体）。 */
        public final int kept;
        /** 想挪但挪不走的（被占用 / 权限）；这些下一轮还会再试。 */
        public final int failed;

        OrphanSweep(int moved, int kept, int failed) {
            this.moved = moved;
            this.kept = kept;
            this.failed = failed;
        }
    }


    /**
     * 一次「把 `cache/` 收进曲库」的结果（{@code /es adoptcache}）。
     */
    public static final class CacheAdoptResult {
        /** {@code false} = 索引不可信或忙，一个文件都没动（见 {@link #indexMissing} / {@link #busy}）。 */
        public final boolean ok;
        public final boolean indexMissing;
        /** 没执行，因为上一次收缓存还在后台进行中（G.8 A4：与"索引不可信"分开回话）。 */
        public final boolean busy;
        /** `cache/` 里名字像实体的文件数（子目录与杂物不算）。 */
        public final int scanned;
        /** 真正进了列表的份数。 */
        public final int adopted;
        /** 曲库本来就有这个 id，跳过的份数。 */
        public final int already;
        /** 名字 / 体积 / 页头不合规，留在原地没动的份数。 */
        public final int skipped;
        /** 登记失败的份数（复制出错、名字腾不出来）。 */
        public final int failed;
        /** 收完之后从 `cache/` 删掉的份数（真的"搬"过去了）。 */
        public final int moved;
        /** 其中没有名字、只能挂 `<sha1>.ogg` 的份数。 */
        public final int hashNamed;

        CacheAdoptResult(boolean ok, boolean indexMissing, int scanned, int adopted,
                         int already, int skipped, int failed, int moved, int hashNamed) {
            this(ok, indexMissing, false, scanned, adopted, already, skipped, failed, moved,
                hashNamed);
        }

        CacheAdoptResult(boolean ok, boolean indexMissing, boolean busy, int scanned,
                         int adopted, int already, int skipped, int failed, int moved,
                         int hashNamed) {
            this.ok = ok;
            this.indexMissing = indexMissing;
            this.busy = busy;
            this.scanned = scanned;
            this.adopted = adopted;
            this.already = already;
            this.skipped = skipped;
            this.failed = failed;
            this.moved = moved;
            this.hashNamed = hashNamed;
        }
    }


    /** 管理员删条目（U7）的结果。 */
    public static final class DeleteResult {
        /** 条目是否真的被摘掉（两处文件都清干净了才算）。 */
        public final boolean ok;
        /** 条目的名字；没找到时为 {@code null}。 */
        public final String name;
        /** 两处合计释放的字节数（删除前取的长度）。 */
        public final long bytes;
        /** 投放口原件是否被删掉（原本就不存在也算"清干净"）。 */
        public final boolean dropRemoved;
        /** {@code store/} 实体是否被删掉。 */
        public final boolean entityRemoved;

        DeleteResult(boolean ok, String name, long bytes, boolean dropRemoved,
                     boolean entityRemoved) {
            this.ok = ok;
            this.name = name;
            this.bytes = bytes;
            this.dropRemoved = dropRemoved;
            this.entityRemoved = entityRemoved;
        }
    }

}
