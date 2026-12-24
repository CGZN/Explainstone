package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.AdmissionRules;
import com.ginka.explainstone.logic.AdoptRules;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.EntityAudit;
import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.media.CatalogScan;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.OggDuration;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.TrackOwner;
import com.ginka.explainstone.playback.PlaybackTimeline;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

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
 * <p>线程：对外方法全部在主线程（ServerTick / 登录事件 / 包处理）调用，并且 `synchronized`；
 * 后台线程有四类：{@link HashPipeline} 的哈希任务（不碰静态状态，结果经结果队列交回），
 * {@link #RESTORE_EXECUTOR} 的实体补拷贝与 {@link #PROBE_EXECUTOR} 的时长解析（只读 / 只写文件，
 * 结果经各自结果队列交回主线程），{@link #SCAN_EXECUTOR} 的周期扫描（只列举、读属性、查 `store/`
 * 名单，不碰任何静态状态；结果经 {@link #SCAN_RESULTS} 交回主线程应用），以及 {@link #ADOPT_EXECUTOR}
 * 的 `store/` / `cache/` 认领（判合规、删不合规、规范改名、解析页头、复制实体；结果经
 * {@link #STORE_ADOPT_DONE} / {@link #CACHE_SCAN_DONE} / {@link #CACHE_COPY_DONE} 交回主线程登记）。
 * 复制实体（{@link StoreFiles#copy}）可能同时来自这几条线，锁在 {@code StoreFiles} 里。
 */
public final class CatalogStore {

    /**
     * 这个世界**最后一次有效读到的版本**：`bootstrap` 每次清表重读前把它记下来。
     *
     * <p>只有一个用途——{@code adopt} 重建索引时用"它 + 1"收尾，保证新版本严格大于客户端
     * 在闸之前拿到的任何一份目录。否则"认领 N 首 → 版本 N、客户端也是 N"会让客户端收到
     * UNCHANGED，守着旧目录永远不换。
     */
    private static int versionBeforeReset;

    /** 内存索引：id → 条目 + 名字别名（规则全在 {@link TrackCatalog}，那边有 16 条单测）。 */
    // 包级可见：IndexLedger 拆分的第一步要"直读过渡"，见 PLAN §4.14.7

    /**
     * 投放口里每个名字上一次见到的 mtime（大小另有出处：{@link TrackEntry#sizeBytes()}）。
     * 两者一起才足以判断"这份文件是不是换了内容"——只比大小会漏掉"同大小改写"。
     * **必须持久化**（写进 index.ndjson）：不然每次重启都会把全部文件重算一遍 sha1。
     */
    /**
     * 上一次打过的"被忽略文件"清单。只在**发生变化**时打日志：目录里有几个常驻的 `.txt`
     * 不该每个扫描节拍刷一行，但"刚丢了首 `.mp3` 进来"必须立刻看得见。
     */
    private static String lastSkippedLog;

    /** 上一次报过的"放错目录"的文件集合（变了才打）。 */
    private static String lastStrayLog;

    /** 重扫次数，用来决定多久跑一次"实体审计"（启动时另有一次）。 */
    private static int scanCount;

    /**
     * 实体审计的间隔（次重扫）。默认专用服 5 × 2 秒 = 10 秒、单人 5 × 1 秒 = 5 秒（随扫描间隔按比例变长）：`store/` 里少了一份，
     * 一两轮扫描内就下架，又不至于每 tick 都去遍历目录。判"在不在"只看一次 `list()` 的名字集合，不逐条 stat。
     */
    private static final int AUDIT_EVERY_SCANS = 5;

    /** 名字 → 已登记的 id，省去每次反查。 */
    /**
     * id → 来源记录：谁上传的、什么时候。**个人配额的唯一依据**，必须与 index.ndjson 一起落盘。
     * 投放口扫描登记的条目**没有**记录（不是谁上传的），读取时统一当 {@link TrackOwner#untracked()}。
     */
    /** 导入时的哈希调度面（队列 / 线程池 / 投出顺序 / 代次），见 {@link HashPipeline}。 */
    private static final HashPipeline HASH = new HashPipeline();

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

    private static void dispatch(ExecutorService executor, Runnable task) {
        TaskQueue queue = taskQueue;
        if (queue != null) {
            queue.execute(executor, task);
        } else {
            executor.execute(task);
        }
    }

    /**
     * 周期扫描的后台线程（单线程 daemon、优先级低一档）：**只读**（列举 `music/`、每文件读一次属性、
     * 查 `store/` 是否有放错的文件），不碰索引 / 账本 / 任何静态状态；结果经 {@link #SCAN_RESULTS}
     * 交回主线程应用（登记排队、治理、日志与审计都在主线程做）。
     *
     * <p>为什么要搬出 tick 线程：`music/` 有几千首、盘是机械盘 / 杀软实时扫描时，一趟目录枚举 +
     * 每文件属性读取可达数百毫秒；放在 `CatalogTicker` 的扫描节拍里会在 `CatalogStore` 类锁内
     * 卡住服务端 tick，也把登录 / 下线 / 包处理里所有 synchronized 入口一起排队。生产者在扫描
     * 节拍只提交任务，应用结果的路径每 tick 查一次空队列，通常什么都不做。
     */
    private static final ExecutorService SCAN_EXECUTOR = Threads.singleLow("explainstone-scan");

    /** 孤儿清扫的后台线程（B5：登录 / 下线只提交任务，不在 tick 线程列目录）。 */
    private static final ExecutorService SWEEP_EXECUTOR = Threads.singleLow("explainstone-sweep");

    /** 是否有一次孤儿清扫在途（同一时间最多一个；代次校验都在类锁内）。 */
    private static volatile boolean orphanSweepRunning;

    /** 孤儿清扫代次：{@link #reset()} 递增，旧世界的在途任务据此放弃（后台逐文件复核）。 */
    private static volatile int sweepEpoch;

    /** 是否有一次后台扫描在途（同一时间最多一个，避免扫描节拍比扫描本身还密时堆积）。 */
    private static boolean scanInFlight;

    /**
     * 扫描请求代次：每次提交后台扫描 / 每次同步扫描 / reset 都递增。后台结果回来时代次对不上
     * 直接丢弃——同步 `refreshIfChanged` / `rescanNow` 刚跑完一轮时，更早提交的后台结果已过时；
     * `reset` 换存档时旧存档在途的任务也必须作废。
     */
    private static int scanSeq;
    private static int scanEpoch;

    /** 后台扫描交回的结果队列（后台只放，主线程取）。 */
    private static final Queue<ScanResult> SCAN_RESULTS = new ConcurrentLinkedQueue<ScanResult>();

    /** 等待轮到手动重扫的回调（B5：/es rescan 与全局同步不再在 tick 线程做全目录扫描）。 */
    private static final ArrayDeque<Consumer<RescanResult>> PENDING_RESCANS =
        new ArrayDeque<Consumer<RescanResult>>();

    /** 一次后台扫描的结果：扫描快照 + `store/` 名字集合与放错文件的信息。 */
    private static final class ScanResult {
        final int epoch;
        final int seq;
        /** 提交这次扫描时的 `store/` 名册版本：应用时变了就不拿旧名字集合下审计结论（G.8 A1）。 */
        final int storeRoster;
        /** {@code null} = 后台扫描本身失败（已经记过日志），主线程只负责清在途标记。 */
        final CatalogScan.Listing listing;
        final StoreView store;
        /** 手动重扫的回调（非空 = 这一次扫描是 /es rescan 或全局同步发起的）。 */
        final Consumer<RescanResult> rescanCallback;

        ScanResult(int epoch, int seq, int storeRoster, CatalogScan.Listing listing, StoreView store,
                   Consumer<RescanResult> rescanCallback) {
            this.epoch = epoch;
            this.seq = seq;
            this.storeRoster = storeRoster;
            this.listing = listing;
            this.store = store;
            this.rescanCallback = rescanCallback;
        }
    }

    /** `store/` 一次名字列举的结果（同时给实体审计与"放错目录"日志用）。 */
    private static final class StoreView {
        /** 文件名数组；{@code null} = `store/` 读不出名单（实体审计不下任何结论）。 */
        final String[] names;
        final int strayCount;
        final String strayFound;

        StoreView(String[] names, int strayCount, String strayFound) {
            this.names = names;
            this.strayCount = strayCount;
            this.strayFound = strayFound;
        }
    }

    /**
     * 扫描路径攒下的"要落盘"标记（{@link #flushDeferred()} 一次提交）。
     *
     * <p>攒的是 {@link #DIRTY_INDEX} 里那批**变过的 id**，不是整份快照：一次拖进 50 首，
     * 1–2 秒后只编 50 行（约 10KB），写成本只与"改了几条"有关，与库的总规模无关
     * （整份快照的写法在 5000 首的服上改一首也要写 1 MB）。
     *
     * <p>上传/下架这类玩家显式动作不等这 1–2 秒（走 {@code saveIndexNow}），但仍然异步。
     */
    private static boolean indexSaveDeferred;

    private static boolean historySaveDeferred;

    private static boolean deletedSaveDeferred;

    /**
     * 这一轮改过的曲目 id（十六进制）。**"哪条变过"就够了**，不需要描述变了哪个字段——
     * 追加写的是整行 `put`，覆盖即最新。
     *
     * <p>用 {@link LinkedHashSet}：同一首在一轮里被改两次（扫描登记 + 补时长）只追加一行；
     * 顺序稳定，出问题时日志/文件都能对上。
     */
    /** 这一轮动过的账本 id：编码时按**当前**账本状态决定写 `add` 还是 `del`。 */
    /**
     * 上一次提交出去的索引版本号。
     *
     * <p>追加写只在版本变了时才带一条 `v` 行：不带的话重启会读回旧版本号，客户端列表版本回退
     * （表现为"明明加了歌，客户端还是老的"）。每个扫描节拍都带一条又太浪费（一天几万行）。
     */
    /**
     * 单次增量最多编多少行。超过就改成整份压缩：一次写 500 条 put 行（约 100KB）未必比
     * 写一份全量（几千条，几百 KB）省，而且留下更多历史行等下一轮压缩来吃。
     */
    // 包级可见：IndexLedger.put() 用它判"该整份重写还是写增量"
    static final int MAX_DELTA_ROWS = 512;

    /** 上一次扫描的指纹；{@link Long#MIN_VALUE} = 还没扫过。 */
    private static long lastFingerprint = Long.MIN_VALUE;

    /**
     * id → 服务端从 `store/&lt;id&gt;.ogg` 页头算出的时长（毫秒；0 = 读不出，时长保持未知 / 旧值）。
     *
     * <p>只为"一会话不重复读文件尾"：同一 id 的内容寻址实体不会变。{@link #reset()} 时清空，
     * 换存档后重新读；键/值在主线程同步方法里读写，后台补拷贝成功时也会移除对应项，所以用并发映射。
     */
    private static final Map<TrackId, Long> SERVER_DURATIONS =
        new ConcurrentHashMap<TrackId, Long>();

    /**
     * 页头时长解析的后台线程：单线程 daemon、低一档。
     *
     * <p>给 {@link #syncDurationFromFile} 的缓存未命中用（典型：重启后索引读回、进程内时长缓存是空的，
     * 第一次 `REPORT_DURATION` 才碰到某个 id）。解析要读 8 KB 头 + 最多 256 KB 尾，不能放在 tick 线程。
     */
    private static final ExecutorService PROBE_EXECUTOR = Threads.singleLow("explainstone-probe");

    /** 已排队 / 正在后台解析时长的 id（hex）；同一 id 不重复排。 */
    private static final Set<String> DURATION_PENDING =
        Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /** 后台时长解析的结果（后台放、主线程取，见 {@link #applyDurationSyncs()}）。 */
    private static final Queue<DurationDone> DURATION_DONE =
        new ConcurrentLinkedQueue<DurationDone>();

    /** 时长探测自己的代次（决策 CR：不再复用补拷贝的 {@code restoreEpoch}）。 */
    private static int durationEpoch;

    /**
     * 旧索引缺 codec 字段的后台探测（B5）：读盘阶段只把条目按 Vorbis 兜底并记下 id，
     * 8KB 页头在后台线程读，结果由主线程 {@link #applyCodecProbes()} 改正编码并记脏回写。
     */
    private static final Set<String> CODEC_PENDING =
        Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Queue<CodecDone> CODEC_DONE = new ConcurrentLinkedQueue<CodecDone>();
    private static int codecEpoch;

    /** codec 探测口子（单测可替换成计数 / 指定返回值的桩）。 */
    interface CodecProbe {
        Codec detect(File entity);
    }

    private static final CodecProbe REAL_CODEC_PROBE = new CodecProbe() {
        @Override
        public Codec detect(File entity) {
            // 这里只是**查编码**（写进索引给客户端看），不是准入判定；准入走 logic/AdmissionRules
            return OggCodec.detect(entity);
        }
    };

    private static volatile CodecProbe codecProbe = REAL_CODEC_PROBE;

    static void setCodecProbeForTest(CodecProbe probe) {
        codecProbe = probe == null ? REAL_CODEC_PROBE : probe;
    }

    private static final class CodecDone {
        final int epoch;
        final TrackId id;
        final Codec codec;

        CodecDone(int epoch, TrackId id, Codec codec) {
            this.epoch = epoch;
            this.id = id;
            this.codec = codec;
        }
    }

    private static final class DurationDone {
        final int epoch;
        final TrackId id;
        final long durationMs;

        DurationDone(int epoch, TrackId id, long durationMs) {
            this.epoch = epoch;
            this.id = id;
            this.durationMs = durationMs;
        }
    }

    /**
     * 实体补拷贝的后台线程：单线程 daemon、优先级低一档。
     *
     * <p>为什么不能在调用线程上拷：{@link #ensureEntity} 的调用方都在服务端 tick 线程
     * （实体审计每 5–10 秒最多补一份、下载路径按分片请求触发），一次整文件复制最长 32 MiB；
     * 机械盘上足以把 tick 卡住数秒。复制只写 `store/<id>.ogg.ogg.copy`（实体名 + `.ogg.copy`）再原子改名成实体，
     * 不碰索引与任何账本；单线程也让机械盘上不会多路复制互相打散寻道。
     */
    private static final ExecutorService RESTORE_EXECUTOR = Threads.singleLow("explainstone-restore");

    private static final ExecutorService ADOPT_EXECUTOR = Threads.singleLow("explainstone-adopt");

    /** store 认领的代次：{@link #reset()} 递增；旧世界的后台扫描结果一律丢弃（决策 CR：与 cache 认领各用各的）。 */
    private static volatile int storeAdoptEpoch;
    /** cache 认领的代次：{@link #reset()} 递增；旧世界的后台扫描 / 复制结果一律丢弃。 */
    private static volatile int cacheAdoptEpoch;
    private static boolean storeAdoptRunning;
    private static boolean cacheAdoptRunning;
    private static long storeAdoptJob;
    private static long cacheAdoptJobSeq;
    private static CacheAdoptJob activeCacheJob;
    private static final Queue<StoreDone> STORE_ADOPT_DONE =
        new ConcurrentLinkedQueue<StoreDone>();
    private static final Queue<CacheScanDone> CACHE_SCAN_DONE =
        new ConcurrentLinkedQueue<CacheScanDone>();
    private static final Queue<CacheCopyDone> CACHE_COPY_DONE =
        new ConcurrentLinkedQueue<CacheCopyDone>();

    /**
     * 最多同时挂多少个补拷贝任务（排队 + 正在拷）。
     *
     * <p>上限只为防"一次要补几十首 / 恶意逐 id 请求分片"把队列撑大：满额时 {@link #ensureEntity}
     * 直接回 false，由下一轮审计或 60 秒冷却后的请求再试；下载路径此时仍会回落投放口原件，不影响播放。
     */
    private static final int MAX_PENDING_RESTORES = 8;

    /**
     * 已经受理、正在排队或拷贝中的实体 id（hex）。
     *
     * <p>并发集合：主线程在类锁内添加，后台任务结束后移除。作用有两个：同一 id 不重复排
     * （否则两路会抢同一个 `<id>.ogg.ogg.copy` 临时名），以及给队列一个在途计数。
     */
    private static final Set<String> RESTORES =
        Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /**
     * 后台补拷贝完成后交回主线程处理的队列（见 {@link #applyRestoredEntities()}）。
     *
     * <p>后台只写实体文件并把结果（含在后台解析出的时长）放进这里；改索引、清缓存、删孤儿与
     * 落盘仍只在主线程做。{@link #restoreEpoch} 用来丢弃换存档前旧任务的迟到结果。
     */
    private static final Queue<Restored> RESTORED = new ConcurrentLinkedQueue<Restored>();

    /** 换存档代次：{@link #reset()} 递增，旧代次的后台结果在 {@link #applyRestoredEntities()} 丢弃。 */
    private static int restoreEpoch;

    /** 一次补拷贝的结果（后台线程写，主线程读）。 */
    private static final class Restored {
        final int epoch;
        final TrackId id;
        final String name;
        final File target;
        /** 后台解析出的实体时长（毫秒；0 = 读不出）。 */
        final long durationMs;

        Restored(int epoch, TrackId id, String name, File target, long durationMs) {
            this.epoch = epoch;
            this.id = id;
            this.name = name;
            this.target = target;
            this.durationMs = durationMs;
        }
    }

    /** 读盘失败后隔多久再试（毫秒）：别每个 tick 都去撞同一个坏文件。 */
    private static final long LOAD_RETRY_MS = 5000L;

    /** 下一次允许尝试读盘的时刻；0 = 随时可以。 */
    private static long nextLoadAttempt;

    /**
     * "写入被禁"那行日志只打一次。
     *
     * <p>闸关着的时候 {@link #bootstrap} 每 5 秒重试一次，而每次重试都会让排队的写盘再撞一次
     * 闸——所以这一位**只在读盘成功时复位**（失败时保持已打），否则就成了每 5 秒一行的噪声。
     */
    private static boolean blockedLogged;

    /** "读不出来"那一行也只打一次，理由同上。 */
    private static boolean unreadableLogged;

    /**
     * **索引文件不见了，可 `store/` 里还有实体**。
     *
     * <p>为什么不能当成"全新安装"：`index.ndjson` 不存在是两种完全不同的处境——
     * <ul>
     *   <li>这个服还没用过（`store/` 也是空的）：空表就是事实，接着写没问题；</li>
     *   <li>索引被删 / 丢了（`store/` 里还躺着几十个实体）：空表**不是**事实。当成全新安装会
     *       立刻把 `v` 行写回去，之后每次上传都压在这份空索引上，那些实体从此谁也认不出——
     *       而旧 `index.json` 迁移完成后即删，没有第二份可回滚。</li>
     * </ul>
     * 所以这一位为 true 时走"不可信"（{@link IndexLedger#trusted} = false，禁写、5 秒重试），
     * 由管理员决定：恢复备份，或者用 `/es server adopt` 把实体认领回来（{@link #adoptStore()}）。
     */
    /** "索引丢了但有实体"那行错误日志只打一次：它不是自愈状态，每 5 秒刷一行只会淹没别的东西。 */
    private static boolean indexMissingLogged;

    /** 自上次广播以来有没有变化（由 {@link CatalogTicker} 在看家节拍收一次）。 */
    private static boolean dirty;

    /**
     * 最近一次扫描看到的文件数，只给 {@link #rescanNow()} 回话用。
     *
     * <p>审计那四个计数已经跟着 {@link EntityAuditor} 走了（`lastMissing()` 一族）：
     * 审计是每 10 秒自动跑的，手动重扫只是"现在立刻再跑一次"；两个入口读同一组字段，
     * 日志里的 `catalog audit …` 与命令回话才不会出现两套口径。
     */
    private static int lastScanFiles;

    /**
     * 审计要用的四个动作，全在这里——{@link EntityAuditor} 只认这一份接口，不认本类的字段。
     *
     * <p>`has` 是"原件还在不在"：投放口目录整个不在时一律回"不知道"。盘没挂上、目录被改名，
     * 都会让"逐个文件都不存在"，这时候下"内容真没了"的结论等于把整个列表删掉——比缺几首歌
     * 严重得多。
     *
     * <p>`flush` 是"一次审计里改掉多条，合并落一次盘"：必须是三个 `save*Now` 连着，
     * 一条一交会把一次审计变成 N 份快照。
     */
    private static final EntityAuditor.Ops AUDIT_OPS = new EntityAuditor.Ops() {
        @Override
        public Boolean has(String name) {
            File music = musicDir();
            if (!music.isDirectory()) {
                return null;
            }
            return Boolean.valueOf(new File(music, name).exists());
        }

        @Override
        public boolean restore(TrackId id, String name) {
            return ensureEntity(id, name);
        }

        @Override
        public boolean drop(TrackId id, String name) {
            return dropEntity(id, name);
        }

        @Override
        public void flush() {
            saveIndexNow();
            saveDeletedNow();
            saveHistoryNow();
        }
    };

    /**
     * 把后台算好的结果登记进索引（**主线程**）。
     *
     * <p>这一段必须在主线程：它改 {@code IndexLedger.CATALOG} / {@code IndexLedger.IDS} / {@code version}，还会写
     * `index.ndjson`——这些状态没有一处是并发安全的，也不该为了一条后台线程去加锁。
     *
     * <p>**登记按投出顺序**：结果先收进 {@link HashPipeline}，再从头 {@link HashPipeline} 逐个取；前面
     * 的名字没回来，后面的就等着。代价是慢的那首会拖住紧邻的一首（至多一个任务的时间），换来的是
     * 一次导入的目录次序确定（理由见 {@link HashPipeline}）。
     */
    /** 哈希结果的登记落点：由 {@link HashPipeline#drain} 在主线程、按投出顺序回调。 */
    private static final HashPipeline.Sink SINK = new HashPipeline.Sink() {
        @Override
        public void apply(HashPipeline.Result result) {
            applyHashed(result);
        }
    };

    /**
     * 关停时等最后一次落盘的上限（毫秒）。盘真卡死时宁可丢掉最后一版也不能让关服挂在这里——
     * 5 秒是"机械盘寻道 + 几百 KB 写完"的几十倍余量。
     */
    private static final long FLUSH_TIMEOUT_MS = 5000L;

    // ── ① 构造与目录 ─────────────────────────────────────────────────────────

    private CatalogStore() {
    }

    // ------------------------------------------------------------------ 目录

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
     * 这里不考虑 0.x 的目录布局，放错地方的文件由 {@link #inspectStore} + {@link #applyStoreView} 指名报出来。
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
    public static synchronized void bootstrap() {
        IndexLedger.LoadResult loaded = prepareLoad();
        if (loaded == null) {
            return;
        }
        if (!reportLoad(loaded)) {
            return;
        }
        wakeSubsystems();
        scheduleCodecProbes(loaded.pendingCodecs);
    }

    /**
     * 这一轮要不要读盘：要就返回读的结果，不要就返回 {@code null}。
     *
     * <p>{@code null} 有两种情形——**已经就绪**（loaded 且 trusted），或者**还在退避**
     * （上一轮读失败，{@code LOAD_RETRY_MS} 没到）。两种都不该重复撞同一个坏文件，
     * 也不该把空表当成"读好了"。
     *
     * <p>`IndexLedger.loaded = true` 在这里就置上（不是读成功之后）：读的这段时间里
     * 调用方会继续进来问"可以用了没有"，答案必须是"在处理"，而不是"没读过、再来一遍"。
     */
    private static IndexLedger.LoadResult prepareLoad() {
        if (IndexLedger.loaded && IndexLedger.trusted) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (now < nextLoadAttempt) {
            // 上一轮读失败了，还没到重试的时刻：不重复撞同一个坏文件，也不把空表当成"读好了"
            return null;
        }
        nextLoadAttempt = now + LOAD_RETRY_MS;
        IndexLedger.loaded = true;
        // **追加写的基线**：这一次读盘看到的三份文件有多大，就是"往后追加之后应该
        // 不少于"的起点。放在这里而不是成功路径的末尾，是因为**闸分支也要记**——索引不见了 /
        // 读不出来时基线必须归零，否则等 `adopt` 重建完、第一条追加就会被"比基线小"挡住。
        // `noteBaseline` 自己会跳过"正有内容在排队"的槽（那时的文件大小不代表写完之后的大小）
        WriteQueue.noteBaseline(WriteQueue.Kind.INDEX);
        WriteQueue.noteBaseline(WriteQueue.Kind.DELETED);
        WriteQueue.noteBaseline(WriteQueue.Kind.HISTORY);
        // **清表前记住这个世界最后一次有效版本**：`adopt` 重建索引时要给出一个
        // 比客户端手上那份更大的版本号——否则"认领 11 首 → 版本 11、客户端也是 11"会让
        // 客户端收到 UNCHANGED，守着旧目录永远不换（闸之前它拿到的就是 11）
        if (IndexLedger.version() > versionBeforeReset) {
            versionBeforeReset = IndexLedger.version();
        }
        // 清表在 {@link IndexLedger#loadFrom()} 里（它从零开始读），这里只作废本类的两样东西：
        // 指纹（失败的那一轮里扫描可能已经跑过、并把指纹更新成了"当前目录"——重试成功后
        // 不清它，那些文件就再也不会被排进哈希队列）与在飞结果（内存已清空，旧结果回来会串号）
        lastFingerprint = Long.MIN_VALUE;
        HASH.reset();
        // **读三本账**收进 {@link IndexLedger#loadFrom()}（2c-2）：那边清表、读盘、补齐反向索引，
        // 并一并做完半行压缩、codec 回填、旧格式迁移与版本基线对齐；本方法只按结论编排——
        // 读不了就一个字都别往下叫醒。
        return IndexLedger.loadFrom();
    }

    /**
     * 按读盘结论决定"能不能往下走"：{@code true} = 三本账都在、可以叫醒子系统。
     *
     * <p>两种失败各自只报一行（5 秒重试会把这里反复走一遍，刷成心跳就没有信息量了）；
     * 成功时把三条"只打一次"的日志重新上膛，下一次出问题能再各报一行。
     */
    private static boolean reportLoad(IndexLedger.LoadResult loaded) {
        if (loaded.outcome == IndexLedger.LoadResult.INDEX_MISSING) {
            // 索引这一份没有可用内容：**缺失**（fresh = 可能被删了）或**读不出来**（!ok = 被截成
            // 0 字节 / 读盘失败）。两种都不是"空索引"，而只要 `store/` 里还有实体，就必须当成
            // "索引丢了"处理——当成新装的服接着写，等于立刻把空表落盘，那些实体从此
            // 谁也认不出。旧 `index.json` 迁移完成后即删、没有第二份可回滚，所以这一定是闸
            if (!indexMissingLogged) {
                indexMissingLogged = true;
                Log.error("catalog index lost but store has entities count=" + loaded.entities
                    + " fresh=" + loaded.indexFresh + " readable=" + loaded.indexOk
                    + " -> writes disabled"
                    + " (restore index.ndjson, or claim them with /explainstone adopt)"
                    + " store=" + audioDir().getAbsolutePath());
            }
            return false;
        }
        if (loaded.outcome == IndexLedger.LoadResult.UNREADABLE) {
            // 退出"索引丢了"那个状态（恢复正常读盘 / 认领完成）后，下次再丢能再报一次
            indexMissingLogged = false;
            // 5 秒重试会把这里反复走一遍：一行就够，别把日志刷成心跳
            if (!unreadableLogged) {
                unreadableLogged = true;
                Log.error("catalog unreadable: writes disabled until it loads"
                    + " index=" + loaded.indexOk + " deleted=" + loaded.deletedOk
                    + " history=" + loaded.historyOk + " retryMs=" + LOAD_RETRY_MS
                    + " dir=" + musicDir().getAbsolutePath());
            }
            return false;
        }
        // 这一轮读成功了：两条"只打一次"的日志重新上膛，下一次出问题能再各报一行。
        // 三张表与 `IDS` / `MTIME` / `OWNERS` 已由 `loadFrom` 填好（它清表、读盘、补齐反向索引）。
        indexMissingLogged = false;
        blockedLogged = false;
        unreadableLogged = false;
        return true;
    }

    /**
     * 三本账都读出来了，按顺序把子系统叫醒：审计 → 孤儿/残片警告 → 投放口警告 → 整份日志。
     *
     * <p>**顺序不能重排**：审计要在清扫之前（它可能补实体、摘条目），首扫与警告都在它们之后，
     * 否则日志里报的数是"还没对齐"的。
     */
    private static void wakeSubsystems() {
        // **残片不在这里删**：`<id>.ogg.part` / `.ogg.copy` 由
        // {@link #sweepOrphans(String)} 挪进 `rejected/`——删掉就再也找不回来了，而它们可能是
        // 一次中断事故里唯一能看的现场。启动与玩家进出各跑一次，见 {@code Explainstone#serverStarting}
        // 与 {@link CatalogTicker}。这里删的话，sweep 永远看不到它们
        auditEntities();
        applyStoreView(inspectStore(audioDir()));
        if (!musicDir().isDirectory()) {
            // 目录整个不在（盘没挂、被改名、被删）：条目一律保留，但要让人知道"现在补不回来"
            Log.warn("catalog warn music-dir-missing dir="
                + musicDir().getAbsolutePath() + " (entries kept, nothing can be restored)");
        }
        // **无论空不空都打一行，而且带目录**：放错目录是"补歌不生效"最常见的原因
        // （多人的客户端 music/ 与被扫的服务端 music/ 是两个目录）。字段名一律 ASCII，
        // 因为客户端/服务端的控制台编码不同，中文 grep 不到（附录 C.34）。
        Log.info("catalog dir=" + musicDir().getAbsolutePath()
            + " loaded version=" + IndexLedger.version() + " tracks=" + IndexLedger.CATALOG.size());
    }

    /**
     * 基线可信吗（见 {@link IndexLedger#trusted}）：{@code false} 时所有落盘都被禁，上传也会被拒。
     *
     * <p>顺手跑一次 {@link #bootstrap}——它内部有 5 秒退避，调用方每 tick 问一次也不会变成
     * 每 tick 撞一次坏盘。
     */
    public static synchronized boolean isTrusted() {
        bootstrap();
        return IndexLedger.trusted;
    }

    /**
     * "现在允许写盘吗"：{@code loaded && !writesBlocked()}。
     *
     * <p>给 {@link HistoryLog} 用——三本账拆出去之后，"禁写"这件事只能有一个判断来源，
     * 各写一份迟早不一致，那就是"停写期间还写盘"那类事故。
     */
    static boolean writesAllowed() {
        return IndexLedger.loaded && !writesBlocked();
    }

    private static boolean writesBlocked() {
        if (IndexLedger.trusted) {
            return false;
        }
        if (!blockedLogged) {
            blockedLogged = true;
            Log.error("catalog write blocked: baseline unreadable, nothing is written"
                + " (waiting for the next load attempt)");
        }
        return true;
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
    public static synchronized boolean refreshIfChanged() {
        return scanOnce(true);
    }

    /**
     * 周期扫描的入口（{@link CatalogTicker} 的扫描节拍调）：把"列目录 + 读文件属性 + 查 store/"
     * 交给后台 `explainstone-scan` 线程做，主线程**立刻返回**。
     *
     * <p>结果由下一个 tick 的 {@link #applyScanned()} 应用。同一时间最多一个在途；扫描节拍
     * 比扫描本身还密时直接跳过这一拍（不会排队堆任务）。基线不可信时不提交——那期间扫了也不
     * 该登记（理由见 {@link #scanOnce}）。
     *
     * @return true = 这次真的提交了后台扫描
     */
    static synchronized boolean requestRefreshAsync() {
        if (scanInFlight) {
            return false;
        }
        bootstrap();
        if (!IndexLedger.trusted) {
            return false;
        }
        return submitScanLocked(null);
    }

    /**
     * 异步手动重扫（B5）：{@code /es server rescan} 与集成服的「全局同步」都改走这里。
     * 重 IO（列目录 / 读属性 / 查 store/）在后台线程，主线程只在 {@link #applyScanned()} 里
     * 应用结果并回调；回调在主线程执行，结果口径与同步 {@link #rescanNow()} 相同。
     */
    public static void rescanAsync(final Consumer<RescanResult> callback) {
        if (callback == null) {
            return;
        }
        RescanResult immediate = null;
        synchronized (CatalogStore.class) {
            bootstrap();
            if (!IndexLedger.trusted) {
                immediate = new RescanResult(false, IndexLedger.indexMissing, 0, 0, 0, 0, 0, 0);
            } else {
                PENDING_RESCANS.addLast(callback);
                lastFingerprint = Long.MIN_VALUE;
                submitPendingRescanLocked();
            }
        }
        if (immediate != null) {
            callback.accept(immediate);
        }
    }

    /** 有空闲时依次把手动重扫排给后台（调用方持有类锁）。 */
    private static void submitPendingRescanLocked() {
        if (scanInFlight || PENDING_RESCANS.isEmpty()) {
            return;
        }
        Consumer<RescanResult> callback = PENDING_RESCANS.removeFirst();
        lastFingerprint = Long.MIN_VALUE;
        if (!submitScanLocked(callback)) {
            PENDING_RESCANS.addFirst(callback);
        }
    }

    /** 提交一次后台扫描（调用方持有类锁且已确认可信 / 不在途）。 */
    private static boolean submitScanLocked(final Consumer<RescanResult> rescanCallback) {
        final int epoch = scanEpoch;
        final int seq = ++scanSeq;
        final int roster = StoreFiles.rosterVersion();
        final File music = musicDir();
        final File store = audioDir();
        final long singleFileLimit = DropCapacity.singleFileLimit(ServerSettings.bytes());
        scanInFlight = true;
        try {
            dispatch(SCAN_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    CatalogScan.Listing listing = null;
                    StoreView storeView = null;
                    try {
                        listing = CatalogScan.inspect(music, singleFileLimit);
                    } catch (Throwable t) {
                        Log.warn("catalog scan failed dir=" + music.getAbsolutePath(), t);
                    }
                    try {
                        storeView = inspectStore(store);
                    } catch (Throwable t) {
                        Log.warn("catalog store inspect failed dir=" + store.getAbsolutePath(), t);
                        storeView = new StoreView(null, 0, "");
                    }
                    SCAN_RESULTS.add(new ScanResult(epoch, seq, roster, listing, storeView, rescanCallback));
                }
            });
        } catch (RuntimeException e) {
            scanInFlight = false;
            Log.warn("catalog scan schedule failed", e);
            return false;
        }
        return true;
    }

    /**
     * 主线程每 tick 调一次（{@link CatalogTicker}）：取回后台扫描结果并应用。
     *
     * <p>常驻路径：通常第一步检查队列就是空的，几乎零成本。治理（挪走不合格文件 / 淘汰超限）
     * 与审计整理放在类锁之外：前者是文件操作，后者只读扫描列出的名字集合；只有更新指纹 /
     * 排队 / 审计结论这几步才重新拿类锁并复核代次（B3：类锁内不再删挪文件）。
     */
    static void applyScanned() {
        while (true) {
            ScanResult result = takeValidScan();
            if (result == null) {
                break;
            }
            boolean trusted = isTrustedForScan();
            if (result.listing == null || !trusted) {
                deliverRescan(result, new RescanResult(false, isIndexMissingRead(),
                    0, 0, 0, 0, 0, 0));
                continue;
            }
            RescanResult outcome = null;
            boolean requeued = false;
            boolean applied = false;
            try {
                if (runDropGovernance(result.listing)) {
                    synchronized (CatalogStore.class) {
                        if (result.rescanCallback != null) {
                            PENDING_RESCANS.addFirst(result.rescanCallback);
                            submitPendingRescanLocked();
                            requeued = true;
                        } else {
                            // 治理动过文件：当前调用里立刻重排下一轮扫描，不等下一个最长 300 秒的节拍（G.8 A3）
                            requestRefreshAsync();
                        }
                    }
                    continue;
                }
                synchronized (CatalogStore.class) {
                    if (result.epoch != scanEpoch || result.seq != scanSeq) {
                        continue;
                    }
                    if (!IndexLedger.trusted) {
                        if (result.rescanCallback != null) {
                            outcome = new RescanResult(false, IndexLedger.indexMissing,
                                0, 0, 0, 0, 0, 0);
                        }
                    } else {
                        boolean manual = result.rescanCallback != null;
                        if (manual && result.storeRoster != StoreFiles.rosterVersion()) {
                            // store/ 名册在扫描期间变了：旧名字集合不下审计结论，重扫一轮再回话
                            PENDING_RESCANS.addFirst(result.rescanCallback);
                            submitPendingRescanLocked();
                            requeued = true;
                        } else {
                            applyAsyncScanLocked(result, manual);
                            applied = true;
                            if (manual) {
                                outcome = buildRescanResultLocked();
                            }
                        }
                    }
                }
                if (applied && !requeued) {
                    try {
                        DropStore.maybeEnforceRejectLimit();
                    } catch (RuntimeException e) {
                        // 拒收区治理异常不能把已经应用成功的扫描报成失败（G9-S9）
                        Log.warn("drop reject limit check failed", e);
                    }
                }
            } catch (RuntimeException e) {
                // 扫描结果应用失败不能把服务端 tick 带崩：下一拍还会重扫，记一行继续
                Log.warn("catalog scan result apply failed", e);
                if (!requeued && result.rescanCallback != null && outcome == null) {
                    outcome = new RescanResult(false, false, 0, 0, 0, 0, 0, 0);
                }
            }
            // 回调一律在 try 之外交付且只交付一次：accept 抛异常被吞掉并记日志，不再回调第二次（G9-S9）
            if (!requeued && outcome != null) {
                deliverRescan(result, outcome);
            }
        }
        synchronized (CatalogStore.class) {
            submitPendingRescanLocked();
        }
    }

    /** 交付一次重扫回调：异常只记日志，不再回调第二次（G9-S9）。 */
    private static void deliverRescan(ScanResult result, RescanResult value) {
        if (result.rescanCallback == null) {
            return;
        }
        try {
            result.rescanCallback.accept(value);
        } catch (RuntimeException e) {
            Log.warn("catalog rescan callback failed", e);
        }
    }

    /** 取一个代次仍有效的结果并清在途标记（空队列 / 过时结果返回 null）。 */
    private static synchronized ScanResult takeValidScan() {
        ScanResult result;
        while ((result = SCAN_RESULTS.poll()) != null) {
            if (result.epoch != scanEpoch || result.seq != scanSeq) {
                // reset / 同步扫描已经让这次结果过时
                continue;
            }
            scanInFlight = false;
            return result;
        }
        return null;
    }

    private static synchronized boolean isTrustedForScan() {
        return IndexLedger.trusted;
    }

    private static synchronized boolean isIndexMissingRead() {
        return IndexLedger.indexMissing;
    }

    /** 投放口治理（锁外，文件操作）：命中返回 true，调用方按原规则重排一轮扫描。 */
    private static boolean runDropGovernance(CatalogScan.Listing listing) {
        long singleFileLimit = DropCapacity.singleFileLimit(ServerSettings.bytes());
        if (DropStore.rejectInvalid(listing.files(), singleFileLimit, ServerSettings.formats()) > 0) {
            return true;
        }
        return DropStore.enforceLimit(listing.files(), ServerSettings.bytes()).files > 0;
    }

    /** 应用一次后台扫描结果（调用方持有类锁、且已确认代次与可信状态）。 */
    private static void applyAsyncScanLocked(ScanResult result, boolean manual) {
        CatalogScan.Listing listing = result.listing;
        CatalogScan.Snapshot snapshot = listing.snapshot();
        lastScanFiles = snapshot.entries().size();
        logSkipped(snapshot.skipped());
        applyStoreView(result.store);
        scanCount++;
        if (manual) {
            auditEntities(listing, result.store);
        } else if (scanCount % AUDIT_EVERY_SCANS == 0) {
            if (result.storeRoster == StoreFiles.rosterVersion()) {
                auditEntities(listing, result.store);
            } else {
                // 提交扫描之后 store/ 名册又变了（刚认领 / 刚收完上传）：这份旧名字集合会漏掉新实体，
                // 拿它下审计结论会把刚收进来的歌误下架；这一轮不下结论，等下一次审计
                Log.debug("catalog audit skipped: store roster changed since scan");
            }
        }
        enqueueChanges(snapshot);
    }

    /** 手动重扫完成后的回话数字（与同步 {@link #rescanNow()} 同一组字段）。 */
    private static RescanResult buildRescanResultLocked() {
        Log.info("catalog rescan files=" + lastScanFiles + " queued=" + HASH.pendingSize()
            + " missing=" + EntityAuditor.lastMissing() + " restored=" + EntityAuditor.lastRestored()
            + " dropped=" + EntityAuditor.lastDropped() + " deferred=" + EntityAuditor.lastDeferred());
        return new RescanResult(true, false, lastScanFiles, HASH.pendingSize(),
            EntityAuditor.lastMissing(), EntityAuditor.lastRestored(),
            EntityAuditor.lastDropped(), EntityAuditor.lastDeferred());
    }

    /**
     * 索引文件丢了没有：{@code true} = 闸已经触发，`store/` 里还有实体等着被认领。
     *
     * <p>给 {@code /es server adopt} 判"适用条件"，也让命令层能把"索引丢了"与"读盘失败"
     * 分开回话——两种处境下管理员的下一步完全不同。
     */
    public static synchronized boolean indexMissing() {
        return IndexLedger.indexMissing;
    }

    /**
     * 这一份文件的追加基线丢了吗：{@code true} = 这一轮必须整份重写。
     *
     * <p>已经有全量在排队 / 在写时不算——那份快照写完就把基线立回去了，再拍一份只是重复劳动。
     * 两条来源见 {@link #flushDeferred} 的注释。
     */
    private static boolean baselineLost(WriteQueue.Kind kind) {
        if (WriteQueue.compactQueued(kind)) {
            return false;
        }
        return WriteQueue.rebuildNeeded(kind) || WriteQueue.baselineLost(kind);
    }

    // ── ③ 查询与只读视图 ───────────────────────────────────────────────────────

    /**
     * 目录里还有这个名字吗。
     *
     * <p>给"正在播的那一首被下架了"用（见 {@code TimelineTicker}）：**只在
     * {@link #isTrusted()} 为真时才有意义**——基线不可信时表是空的（或只有半份），
     * 拿它当"没有这首"会把所有在播的方块一起停掉。
     */
    public static synchronized boolean hasTrack(String name) {
        bootstrap();
        if (name == null || name.isEmpty()) {
            return false;
        }
        return IndexLedger.CATALOG.entryByName(name) != null;
    }

    /**
     * 曲目的时长（tick）；索引里没有、或还不知道，返回 0。
     *
     * <p>时长优先来自服务端对 `store/&lt;id&gt;.ogg` 页头的解析（{@link OggDuration}）；
     * 解析不出时保持索引里的值不动（可能是旧版本客户端首报留下的），新版本的客户端上报
     * 不再写索引，只作用于方块自己的时间轴（见 {@link #syncDurationFromFile}）。
     */
    public static synchronized int durationTicksOf(String name) {
        bootstrap();
        TrackId id = name == null ? null : IndexLedger.CATALOG.resolveName(name);
        TrackEntry entry = id == null ? null : IndexLedger.CATALOG.entry(id);
        if (entry == null || entry.durationMs() <= 0L) {
            return 0;
        }
        // 至少 1 tick：上报的毫秒小于 50 时换算成 0 会让调用方以为"还不知道"
        return (int) Math.max(1L, entry.durationMs() / PlaybackTimeline.MILLIS_PER_TICK);
    }

    // ------------------------------------------------------------------ 查询

    /** 时长：以索引里的值为准（新登记由 {@link OggDuration} 解析；读不出时保持 0 或旧索引值）。 */
    private static long durationOf(TrackId id) {
        TrackEntry existing = IndexLedger.CATALOG.entry(id);
        return existing == null ? 0L : existing.durationMs();
    }

    /**
     * 记下（或读回缓存）服务端从 `store/&lt;id&gt;.ogg` 页头算出的时长；0 = 读不出。
     *
     * <p>单独缓存是因为 {@link #syncDurationFromFile} 可能被不同客户端的 {@code REPORT_DURATION}
     * 反复触发：同一份内容寻址实体的页头不会变，不能每收一条上报就读一次文件尾。
     */
    private static long serverDurationOf(TrackId id, File file) {
        if (id == null) {
            return 0L;
        }
        Long cached = SERVER_DURATIONS.get(id);
        if (cached != null) {
            return cached.longValue();
        }
        long ms = OggDuration.durationMsOf(file);
        SERVER_DURATIONS.put(id, Long.valueOf(ms));
        return ms;
    }

    /**
     * 把索引里某条曲目的时长改成服务端从文件页头算出的值（可能是向下修正旧版本被写坏的值）。
     * 只有解析出有效时长、且与索引现值不同时才落盘。
     */
    private static void correctDuration(TrackId id, String name, long authoritativeMs, boolean immediate) {
        if (id == null || authoritativeMs <= 0L) {
            return;
        }
        TrackEntry existing = IndexLedger.CATALOG.entry(id);
        if (existing == null || existing.durationMs() == authoritativeMs) {
            return;
        }
        long old = existing.durationMs();
        IndexLedger.CATALOG.updateDuration(id, authoritativeMs);
        IndexLedger.bump();
        dirty = true;
        IndexLedger.mark(id);
        if (immediate) {
            saveIndexNow();
        } else {
            saveIndexDeferred();
        }
        Log.info("catalog duration name=" + name + " id=" + id.shortHex()
            + " ms=" + authoritativeMs + " source=ogg-page"
            + (old > 0L ? " (revised from " + old + "ms)" : "")
            + " version=" + IndexLedger.version());
    }

    /**
     * 某条曲目实体的编码（读 `store/<sha1>.ogg` 的页头）。
     *
     * <p>认不出就记 {@link Codec#UNKNOWN}——那是"照老样子对所有人可见"，不是把歌藏起来。
     * 上传通道**不信任客户端自报的 codec**：这条路径只认磁盘上的字节，否则一个改过的客户端
     * 就能把自己的 Opus 歌伪装成 Vorbis 塞给 2.x 玩家。
     */
    private static Codec codecOf(TrackId id) {
        if (id == null) {
            return Codec.UNKNOWN;
        }
        // 这里只是**查编码**，不是准入判定；准入走 logic/AdmissionRules
        return OggCodec.detect(new File(audioDir(), id.hex() + ".ogg"));
    }

    /** 当前版本号；0 = 还没加载。 */
    public static synchronized int version() {
        bootstrap();
        return IndexLedger.version();
    }

    /**
     * 条目快照（按登记顺序）。
     *
     * <p>现在直接给 {@link TrackEntry}（带 id）——线上协议、客户端缓存、索引三处从此是同一种条目，
     * 不再有"扫描结果去掉 id 再拼回去"这种丢信息的转换。
     */
    public static synchronized List<TrackEntry> entries() {
        bootstrap();
        return IndexLedger.CATALOG.entries();
    }

    public static synchronized int size() {
        bootstrap();
        return IndexLedger.CATALOG.size();
    }

    /** 名字在不在列表里。 */
    public static synchronized boolean contains(String name) {
        bootstrap();
        return name != null && IndexLedger.CATALOG.resolveName(name) != null;
    }

    /** 这个 id 在不在列表里（按 id 要文件时的准入判断）。 */
    public static synchronized boolean containsId(TrackId id) {
        bootstrap();
        return id != null && IndexLedger.CATALOG.entry(id) != null;
    }

    /** id → 条目；没登记过返回 null（上传去重时要拿它的名字回话）。 */
    public static synchronized TrackEntry entryOf(TrackId id) {
        bootstrap();
        return id == null ? null : IndexLedger.CATALOG.entry(id);
    }

    /** 名字 → id；没登记过返回 null。 */
    public static synchronized TrackId idOf(String name) {
        bootstrap();
        return name == null ? null : IndexLedger.CATALOG.resolveName(name);
    }

    /** id → 名字；没登记过返回 null。 */
    /**
     * 这个名字在投放口里是否已经有一份还没登记的文件（或正在哈希）（G9-S13）。
     * 上传询问用它占名：否则上传先完成、扫描随后登记投放口同名内容时会把刚登记的条目顶掉。
     */
    static synchronized boolean dropNamePending(String name) {
        if (name == null) {
            return false;
        }
        if (HASH.isQueuedOrRunning(name)) {
            return true;
        }
        File dir = musicDir();
        return dir != null && new File(dir, name).exists();
    }

    public static synchronized String nameOf(TrackId id) {
        bootstrap();
        return id == null ? null : IndexLedger.CATALOG.nameOf(id);
    }

    /**
     * 按 **sha1 前缀**找条目（管理员用 {@code store/<sha1>.ogg} 或摘要前 8 位下架时用）。
     *
     * <p>返回列表而不是单个：前缀天然可能撞车，**撞了就得多给几位**，不能随便挑一个删掉。
     * 结果按名字排序，让"对上了哪几首"的提示每次一致。
     */
    public static synchronized List<TrackEntry> findByPrefix(String hexPrefix) {
        bootstrap();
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

    /**
     * 保证"索引读过 + 目录至少扫过一次"。
     *
     * <p>用途：第一次有人要列表/要文件时，不必等 {@link CatalogTicker} 的扫描节拍（默认 1–2 秒，间隔见 `settings.json`）。
     * **注意它不负责算哈希**——哈希要按 tick 摊（决策 AG），所以刚扫描完的那一瞬间列表可能还短，
     * 几秒后才补齐；这是有意的，不要为了"立刻完整"把哈希塞进这条路。
     */
    public static synchronized void ensureScanned() {
        bootstrap();
        if (lastFingerprint == Long.MIN_VALUE) {
            refreshIfChanged();
        }
    }

    /**
     * 首次登录时保证"索引读过 + 扫描已提交"（B5）：只提交后台扫描，不在 tick 线程列目录。
     * 同步 {@link #ensureScanned()} 保留给单测与需要立即可见结果的路径。
     *
     * @return true = 真的提交了一轮后台扫描
     */
    public static synchronized boolean requestEnsureScannedAsync() {
        bootstrap();
        if (lastFingerprint != Long.MIN_VALUE) {
            return false;
        }
        return requestRefreshAsync();
    }

    /** 曲库总占用（字节）：**索引里所有条目**的大小之和（不是 `store/` 目录的实测占用），
     *  `/es server usage` 用它报账，`storeLimitBytes` 也按它判。 */
    public static synchronized long storeBytes() {
        bootstrap();
        long total = 0L;
        for (TrackEntry entry : IndexLedger.CATALOG.entries()) {
            total += entry.sizeBytes();
        }
        return total;
    }

    /** 曲库条目数（不是实体文件数：实体可能缺、也可能多）。 */
    public static synchronized int trackCount() {
        bootstrap();
        return IndexLedger.CATALOG.size();
    }

    /** 某个玩家已上传的总字节数（配额判定用）。只算"上传"的，管理员放进投放口的不算谁的。 */
    public static synchronized long uploadedBytesOf(String playerUuid) {
        bootstrap();
        if (playerUuid == null || playerUuid.isEmpty()) {
            return 0L;
        }
        long total = 0L;
        for (TrackEntry entry : IndexLedger.CATALOG.entries()) {
            TrackOwner owner = IndexLedger.OWNERS.get(entry.id());
            if (owner != null && owner.belongsTo(playerUuid)) {
                total += entry.sizeBytes();
            }
        }
        return total;
    }

    /** 某个玩家已上传的曲目数（配额判定用）。 */
    public static synchronized int uploadedCountOf(String playerUuid) {
        bootstrap();
        if (playerUuid == null || playerUuid.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (TrackEntry entry : IndexLedger.CATALOG.entries()) {
            TrackOwner owner = IndexLedger.OWNERS.get(entry.id());
            if (owner != null && owner.belongsTo(playerUuid)) {
                count++;
            }
        }
        return count;
    }


    // ------------------------------------------------------------------ 时长

    /**
     * 名字 → 首次进列表的毫秒时刻；{@code -1} = **还没登记**（刚拷进投放口、哈希还没轮到）。
     *
     * <p>返回 -1 而不是 0：0 在 {@link TrackOwner} 里表示"升级前的老条目"（那时没有这个字段），
     * 它是**真的老**，淘汰时排最前；而"还没登记"是**最新**的，两者不能混成一个值。
     */
    public static synchronized long addedAtOfName(String name) {
        bootstrap();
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


    /**
     * 下发用的**简表**：只有内容 id，没有名字。
     *
     * <p>客户端拿它做上传前的第一道比对（只比哈希），所以名字一个字节都不用发——
     * 512 条 × 40 位十六进制 ≈ 21 KB，整份一个包就装得下（上限 32 KB）。
     */
    public static synchronized List<TrackId> deletedIds() {
        bootstrap();
        return DeletedLedger.ids();
    }

    /** 这份内容在删除账本里吗。**服务端才是权威**：客户端那份镜像可能落后 10 秒。 */
    public static synchronized boolean isDeleted(TrackId id) {
        bootstrap();
        return DeletedLedger.contains(id);
    }

    /** 账本版本（见字段注释）；下发给客户端的那份简表用它判"要不要更新"。 */
    public static synchronized int deletedVersion() {
        bootstrap();
        return DeletedLedger.version();
    }


    /** 名字是不是本模组写的实体（40 位十六进制 + .ogg）。 */
    private static boolean isEntityName(String name) {
        if (name == null || name.length() != TrackId.HEX_LENGTH + 4
            || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".ogg")) {
            return false;
        }
        String base = name.substring(0, TrackId.HEX_LENGTH);
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    /** 下架时那几笔账：删除账本（客户端提交前的比对）、账本版本、内容历史、一行警告。 */
    private static void droppedLog(TrackId id, String name) {
        // **记一笔"这首被删过"**：客户端提交时才知道该不该问一句。
        // 记的是内容哈希 + 删掉时的名字——同名换内容的重新上传不该被当成"还是那一首"。
        DeletedLedger.record(id, name);
        markDeleted(id);
        // 账本变了：客户端那份 10 秒镜像要跟着变，否则上传前的第一道比对会漏
        bumpDeletedVersion();
        // 同一件事在**历史**里也留一条：账本会被重新登记抹掉，历史不会（U12）
        HistoryLog.record(id, History.Kind.DELETED, name, "server");
        Log.warn("catalog drop id=" + id.shortHex()
            + " name=" + name + " reason=no-entity-no-source");
    }

    private static boolean takenByOther(String name, TrackId id) {
        TrackId owner = IndexLedger.CATALOG.resolveName(name);
        return owner != null && !owner.equals(id);
    }

    /** 认领时给一条实体取名字：优先历史里最后一次的名字，冲突就退回 `<sha1>.ogg`。 */
    private static String adoptedName(TrackId id, String preferred) {
        String fallback = id.hex() + ".ogg";
        if (preferred != null) {
            String safe = TrackNames.sanitize(preferred);
            if (safe != null && !takenByOther(safe, id)) {
                return safe;
            }
        }
        return takenByOther(fallback, id) ? null : fallback;
    }

    /**
     * 某份内容在历史里最后用过的名字；没有返回 {@code null}。
     *
     * <p>这里用 {@link History#group} 的深拷贝版本：认领是管理员手动触发的低频动作，
     * 一次几十上百份内容，拷贝量可以忽略（热路径才需要 {@code earlierOf} 那种不吃拷贝的取法）。
     */
    private static String historyNameOf(TrackId id) {
        History.Group group = HistoryLog.group(id);
        if (group == null) {
            return null;
        }
        String latest = group.latestName();
        return latest == null || latest.isEmpty() ? null : latest;
    }

    // ── ④ 扫描与投放口治理 ──────────────────────────────────────────────────────

    /**
     * 扫描本体。
     *
     * @param periodicAudit 到点要不要顺手做实体审计（自动节拍为 true；手动重扫为 false——
     *                      那边紧接着会自己做一次，避免一次命令跑两轮审计、把"补/摘"算两遍）
     */
    private static boolean scanOnce(boolean periodicAudit) {
        bootstrap();
        if (!IndexLedger.trusted) {
            // **基线不可信时一次都不扫**。这条路径每个扫描节拍来一次（默认 1–2 秒），而 bootstrap 每 5 秒
            // 会把内存表清空重读（它必须从零开始，否则重试成功时旧内容会叠在新数据上）。两者一撞，
            // 就出现"版本从 1 一路涨到 N、5 秒后又归零"的震荡：客户端每 5 秒收到一份空目录，
            // 界面上勾着的曲目全部变成"已不在目录"。
            //
            // 禁写期间登记出来的条目本来就落不了盘（见 writesBlocked），扫了没有任何意义；
            // 恢复可信后 bootstrap 会把指纹作废，第一次扫描仍然会把这些文件重新排队。
            return false;
        }
        // 同步路径（首次登录的 ensureScanned / 手动重扫 / 单测）：让更早提交的后台扫描结果作废，
        // 否则它回来时可能拿较旧的目录快照覆盖这次刚算出的指纹。
        invalidateBackgroundScan();
        long singleFileLimit = DropCapacity.singleFileLimit(ServerSettings.bytes());
        // **一次列目录 + 每文件一次属性读取**：扫描与治理共用这份结果，不再各 list 一遍
        CatalogScan.Listing listing = CatalogScan.inspect(musicDir(), singleFileLimit);
        // 投放口容量与格式治理放在扫描之前（U3/U4）：格式不在 `settings.json` 的 `dropFormats`
        // 里的、超单文件上限的都先挪进 rejected/，超总量的按加入时间挤掉最老的。
        // 治理真动了文件就重列一次，让快照看到挪完 / 删完的目录。
        if (listing.readable()) {
            if (DropStore.rejectInvalid(listing.files(), singleFileLimit, ServerSettings.formats()) > 0) {
                listing = CatalogScan.inspect(musicDir(), singleFileLimit);
            }
            if (DropStore.enforceLimit(listing.files(), ServerSettings.bytes()).files > 0) {
                listing = CatalogScan.inspect(musicDir(), singleFileLimit);
            }
        }
        CatalogScan.Snapshot snapshot = listing.snapshot();
        lastScanFiles = snapshot.entries().size();
        // **先记"被忽略的文件"，再判指纹**：不合格的文件不进指纹，若放在 early return 之后，
        // 往目录里丢一个 .mp3 会完全静默（"补歌不生效"最常见的一类）。
        logSkipped(snapshot.skipped());
        StoreView store = inspectStore(audioDir());
        applyStoreView(store);
        // 实体审计也要能周期性跑：管理员在服务端运行中删掉 store/ 里的文件时，
        // 只靠启动那次审计就得等到重启才摘掉死条目。
        if (++scanCount % AUDIT_EVERY_SCANS == 0 && periodicAudit) {
            auditEntities(listing, store);
        }
        // 拒收区（rejected/）也要有上限：它只会在"有文件被拒收"时变大，所以平时不用扫；
        // 这里按自己的节拍（5 分钟）看一次，顺带兜住"管理员自己往里面塞东西"
        DropStore.maybeEnforceRejectLimit();
        return enqueueChanges(snapshot);
    }

    /** 同步 / 异步两条扫描路径共用的后半段：指纹变了才把新名字 / 变过的名字排进哈希队列。 */
    private static boolean enqueueChanges(CatalogScan.Snapshot snapshot) {
        if (snapshot.fingerprint == lastFingerprint) {
            return false;
        }
        lastFingerprint = snapshot.fingerprint;
        boolean queued = false;
        for (CatalogScan.Entry entry : snapshot.entries()) {
            if (HASH.isQueuedOrRunning(entry.name)) {
                continue;
            }
            TrackId known = IndexLedger.IDS.get(entry.name);
            if (known != null && isUnchanged(entry.name, known, entry)) {
                continue;
            }
            // 新名字，或同名文件被换过（大小/mtime 变了）-> 需要（重新）算 id
            HASH.enqueue(entry.name);
            queued = true;
        }
        if (queued) {
            Log.debug("catalog scan files=" + snapshot.entries().size()
                + " queued=" + HASH.pendingSize() + " dir=" + musicDir().getAbsolutePath());
        }
        return queued;
    }

    /** 让在途的后台扫描结果作废：同步扫描开始，或换存档 / 停服。 */
    private static void invalidateBackgroundScan() {
        scanSeq++;
        scanInFlight = false;
    }

    /**
     * 管理员要的"现在立刻重扫一遍"（{@code /es server rescan}；OP 与控制台可用）。
     *
     * <p>与每 1–2 秒一轮的自动扫描（间隔见 `settings.json`）是**同一条路**，只是把"指纹没变就提前返回"这一步跳过：
     * 扫描、投放口治理、拒收区上限、实体审计全部照旧跑一遍，因此不会出现"手动重扫和平时扫出
     * 两种结果"这种第二套口径。之后新增 / 变过的文件照常排队，哈希仍按 tick 摊开（不在这里
     * 抢主线程），所以命令回话先给"排队多少首"，几秒后列表才补齐。
     *
     * <p><b>它不重新哈希"大小与 mtime 都没变"的文件</b>：判据就是 {@link #isUnchanged}，
     * 与自动扫描完全一致。要强制换掉一份同大小、同时间戳的内容，先 touch 一下那个文件。
     *
     * <p>`store/` 不是发现源（决策 AF）：这里做的是实体审计——看索引里的条目还在不在、
     * 该补的补、两处都没有的摘掉。往 `store/` 里直接丢文件仍然不会被登记。
     */
    public static synchronized RescanResult rescanNow() {
        bootstrap();
        if (!IndexLedger.trusted) {
            // 基线读不出来时"重扫"是危险的：内存里是空表，扫完再落盘就把真实索引盖掉了。
            // 索引文件丢了（indexMissing）与读盘失败分开报：前者要管理员拍板，后者等 5 秒重试
            return new RescanResult(false, IndexLedger.indexMissing, 0, 0, 0, 0, 0, 0);
        }
        // 指纹作废：否则目录没变时 refreshIfChanged 会在"指纹相同"那里直接返回，
        // 而"目录没变"正是自动扫描早就知道的事——手动命令的意义是**现在再确认一次**
        lastFingerprint = Long.MIN_VALUE;
        scanOnce(false);
        // 审计不必等 10 秒那一拍：命令的语义就是"store/ 也现在看"
        auditEntities();
        Log.info("catalog rescan files=" + lastScanFiles + " queued=" + HASH.pendingSize()
            + " missing=" + EntityAuditor.lastMissing() + " restored=" + EntityAuditor.lastRestored()
            + " dropped=" + EntityAuditor.lastDropped() + " deferred=" + EntityAuditor.lastDeferred());
        return new RescanResult(true, false, lastScanFiles, HASH.pendingSize(), EntityAuditor.lastMissing(),
            EntityAuditor.lastRestored(), EntityAuditor.lastDropped(), EntityAuditor.lastDeferred());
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
    public static synchronized OrphanSweep sweepOrphans(String trigger) {
        bootstrap();
        // 索引不可信时不能下"没人引用"的结论：那时表是空的，判实体等于把整个 store/ 搬走
        StoreFiles.Sweep sweep = StoreFiles.sweep(trigger, IndexLedger.trusted && !IndexLedger.indexMissing,
            new StoreFiles.Reference() {
                @Override
                public boolean contains(TrackId id) {
                    return IndexLedger.CATALOG.entry(id) != null;
                }
            });
        return new OrphanSweep(sweep.moved, sweep.kept, sweep.failed);
    }

    /**
     * 异步孤儿清扫（B5）：登录 / 下线不再在 tick 线程里列举 `store/` 并挪文件。
     *
     * <p>在类锁内取一份"哪些 id 还被引用"的快照与代次，重 IO（列目录、判孤儿、挪进 `rejected/`）
     * 交给后台 `explainstone-sweep`；索引不可信时不做实体判定。同一时间最多一个在途，重复触发
     * 直接忽略。{@link #reset()} 推进代次，后台任务在开始前核一次代次；已在遍历中的 sweep 不会被中断（见附录 G.9）。
     */
    public static void sweepOrphansAsync(final String trigger) {
        final boolean judge;
        final Set<String> referenced;
        final int epoch;
        synchronized (CatalogStore.class) {
            bootstrap();
            if (orphanSweepRunning) {
                return;
            }
            judge = IndexLedger.trusted && !IndexLedger.indexMissing;
            referenced = new HashSet<String>();
            if (judge) {
                for (TrackEntry entry : IndexLedger.CATALOG.entries()) {
                    referenced.add(entry.id().hex());
                }
            }
            epoch = sweepEpoch;
            orphanSweepRunning = true;
        }
        try {
            dispatch(SWEEP_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    try {
                        if (epoch != sweepEpoch) {
                            return;
                        }
                        StoreFiles.sweep(trigger, judge, new StoreFiles.Reference() {
                            @Override
                            public boolean contains(TrackId id) {
                                return id != null && referenced.contains(id.hex());
                            }
                        }, new StoreFiles.Cancel() {
                            @Override
                            public boolean cancelled() {
                                return epoch != sweepEpoch;
                            }
                        });
                    } catch (Throwable t) {
                        Log.warn("catalog orphan sweep failed trigger=" + trigger, t);
                    } finally {
                        synchronized (CatalogStore.class) {
                            if (epoch == sweepEpoch) {
                                orphanSweepRunning = false;
                            }
                        }
                    }
                }
            });
        } catch (RuntimeException e) {
            synchronized (CatalogStore.class) {
                if (epoch == sweepEpoch) {
                    orphanSweepRunning = false;
                }
            }
            Log.warn("catalog orphan sweep schedule failed trigger=" + trigger, e);
        }
    }

    /**
     * 列一次 `store/` 的名字并找出"放错目录"的文件（`.ogg` 但不是 `<sha1>.ogg`）。
     *
     * <p>给两条路复用：周期扫描在后台线程调（交 {@link StoreView} 回主线程应用），同步扫描与启动
     * 直接在调用线程调。**只按名字筛，只有疑似放错的才 `isFile()`**——几千个正常实体不 stat。
     *
     * @param store `store/` 目录
     * @return {@code names == null} = 目录在但列举失败（实体审计据此不下结论）；目录不存在时
     *         返回空名字集合
     */
    private static StoreView inspectStore(File store) {
        if (!store.isDirectory()) {
            return new StoreView(new String[0], 0, "");
        }
        String[] names = store.list();
        if (names == null) {
            return new StoreView(null, 0, "");
        }
        int count = 0;
        StringBuilder found = new StringBuilder();
        for (String name : names) {
            if (name == null
                || !name.toLowerCase(Locale.ROOT).endsWith(".ogg")
                || isEntityName(name)) {
                continue;
            }
            File file = new File(store, name);
            if (!file.isFile()) {
                continue;
            }
            if (count++ < 5) {
                if (found.length() > 0) {
                    found.append(" | ");
                }
                found.append(file.getAbsolutePath());
            }
        }
        return new StoreView(names, count, found.toString());
    }

    /** 把 {@link #inspectStore} 的结果按"变了才打"的规矩落日志。只在主线程调（读写 lastStrayLog）。 */
    private static void applyStoreView(StoreView view) {
        String text = view.strayCount + ":" + view.strayFound;
        if (text.equals(lastStrayLog)) {
            return;
        }
        lastStrayLog = text;
        if (view.strayCount == 0) {
            return;
        }
        Log.warn("catalog warn stray-ogg count=" + view.strayCount + " files=" + view.strayFound
            + " hint=move them into " + musicDir().getAbsolutePath()
            + " (store/ is internal storage, it is NOT scanned)");
    }

    /** 已登记的名字，文件是否与索引里那份一致。 */
    private static boolean isUnchanged(String name, TrackId id, CatalogScan.Entry scanned) {
        TrackEntry entry = IndexLedger.CATALOG.entry(id);
        if (entry == null || entry.sizeBytes() != scanned.sizeBytes) {
            return false;
        }
        Long knownMtime = IndexLedger.MTIME.get(name);
        return knownMtime != null && knownMtime.longValue() == scanned.mtimeMs;
    }

    /** 目录里有、但不会被收进列表的文件：变了才打一行（字段名 ASCII，中文内容只作说明）。 */
    private static void logSkipped(List<String> skipped) {
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < skipped.size() && i < 5; i++) {
            if (i > 0) {
                joined.append(" | ");
            }
            joined.append(skipped.get(i));
        }
        String text = skipped.size() + ":" + joined;
        if (text.equals(lastSkippedLog)) {
            return;
        }
        lastSkippedLog = text;
        if (skipped.isEmpty()) {
            // 之前有、现在没有：说明用户把文件改好/挪走了，也值得留一行
            Log.debug("catalog skip count=0 (ok)");
            return;
        }
        Log.warn("catalog skip count=" + skipped.size()
            + " names=" + joined + " dir=" + musicDir().getAbsolutePath());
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
    public static synchronized boolean hashQueueIdle() {
        return HASH.idle();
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
    public static synchronized void pumpHashQueue(boolean allowParallel) {
        bootstrap();
        if (!IndexLedger.trusted) {
            // 同 {@link #scanOnce}：清表与登记交替的 5 秒循环里，这里再登记一条会让"版本归零"
            // 之后又冒出一条孤立的条目。在跑的哈希任务 epoch 已经被 bootstrap 作废，
            // 它的结果到了会被 drain 丢掉
            return;
        }
        HASH.drain(SINK);
        int limit = HASH.threadLimit(allowParallel);
        while (HASH.inFlight() < limit) {
            String name = HASH.poll();
            if (name == null) {
                return;
            }
            File source = new File(musicDir(), name);
            if (!source.isFile()) {
                IndexLedger.MTIME.remove(name);
                continue;
            }
            HASH.start(name, source);
        }
    }

    /** 登记一条算好的结果（主线程，且已经轮到它）。 */
    private static void applyHashed(HashPipeline.Result done) {
        if (done.sourceChanged) {
            // 读取期间 / 落成后源文件就变了：结果可能是旧内容或半截内容，不能登记
            discardUnregisteredEntity(done.id);
            IndexLedger.MTIME.remove(done.name);
            HASH.enqueue(done.name);
            Log.warn("hash source changed name=" + done.name
                + " id=" + (done.id == null ? "-" : done.id.shortHex())
                + " bytes=" + done.lengthBytes + " mtime=" + done.mtimeMs);
            return;
        }
        if (done.error != null) {
            // 还没算出 id 的失败才记时间防重复重试；已经算出内容 id（实体可能已落盘）的失败不记，
            // 否则之后扫描会因 "大小与 mtime 没变" 永远跳过这首，条目永远登记不上（G.8 A2）
            if (done.id == null) {
                IndexLedger.MTIME.put(done.name, Long.valueOf(done.mtimeMs));
            }
            Log.error("hash failed name=" + done.name, done.error);
            return;
        }
        if (done.id == null) {
            // 文件在排队与读取之间消失了：当它没出现过，等下一轮扫描重新发现
            IndexLedger.MTIME.remove(done.name);
            return;
        }
        if (done.notAudio) {
            // 内容**确定**不是可播音频（页头里没有 Vorbis / Opus）：不登记，也不留实体。
            // 判据与上传、认领同一条（{@code logic/AdmissionRules}）：三处口径一致，坏内容才不会从
            // 投放口溜进共享曲库，让每个客户端都白等一次。
            //
            // **原件留在投放口里**：服务端不替人删文件；要挪走或删掉由管理员自己决定。
            // 也不写 MTIME：文件没变的话下一轮扫描的指纹不变，不会再排一遍队。
            discardUnregisteredEntity(done.id);
            Log.warn("catalog reject name=" + done.name + " id=" + done.id.shortHex()
                + " why=not-ogg bytes=" + done.lengthBytes
                + "（内容不是可播的 Ogg 音频；投放口原件保留，请自行处理）");
            return;
        }
        register(done.name, new File(musicDir(), done.name), done.id,
            done.lengthBytes, done.mtimeMs, done.codec, done.durationMs);
    }

    /** 源文件快照已变化时回滚刚落成的实体：只有目录里没人引用它才删，免得删掉已在播放的内容。 */
    private static void discardUnregisteredEntity(TrackId id) {
        if (id == null || IndexLedger.CATALOG.entry(id) != null) {
            return;
        }
        File entity = new File(audioDir(), id.hex() + ".ogg");
        if (entity.isFile() && !entity.delete()) {
            Log.warn("orphan entity kept (locked): " + entity.getName());
        }
    }

    /**
     * 后台任务：算 sha1 + 落实体。**不碰任何静态可变状态**，结果只往 HashPipeline 的结果队列 里放一条。
     *
     * <p>异常必须自己吞掉并交一条"失败结果"回去：漏一条，它的名字就永远留在 {@link HashPipeline}
     * 里，后面的结果全被它堵住、整个队列从此停摆（而且日志里什么都看不到）。
     */

    // ── ⑥ 登记与认领 ─────────────────────────────────────────────────────────

    private static void register(String name, File source, TrackId id, long lengthBytes,
                                 long mtimeMs, Codec codec, long durationMs) {
        if (!sourceMatchesSnapshot(name, source, id, lengthBytes, mtimeMs)) {
            return;
        }
        File target = new File(audioDir(), id.hex() + ".ogg");
        if (!target.isFile()) {
            // settle 与登记之间实体被移走 / 删掉了：不在 tick 线程同步整文件复制（最长 32 MiB 会阻塞
            // tick 与所有 CatalogStore 同步入口），清掉旧时间戳后重新排队由后台哈希线程再落实体（G9-S11）
            IndexLedger.MTIME.remove(name);
            HASH.enqueue(name);
            Log.warn("catalog register entity missing name=" + name
                + " id=" + id.shortHex() + " (requeued)");
            return;
        }
        // 登记前再复核一次源文件快照：不一致就回滚实体并重新入队
        if (!sourceMatchesSnapshot(name, source, id, lengthBytes, mtimeMs)) {
            return;
        }
        // **同一份内容换个名字出现：扫描不替玩家改名**（实测踩到过：把一首歌拷成副本，
        // 目录里原本那首会被"改名"成副本名，引用旧名字的方块全变"缺失"）。
        // 改名只由上传触发（那是玩家的显式声明）；扫描只负责"发现新文件"。
        if (sameContentOtherName(name, id, mtimeMs)) {
            return;
        }
        evictSameName(name, id);
        // 编码 / 时长由哈希线程从落好的实体页头解析（{@link HashPipeline}），主线程不再为每首新曲目读盘；
        // 时长仍从同一份文件的 Ogg 页头/granule 算出来，不依赖客户端上报。
        SERVER_DURATIONS.put(id, Long.valueOf(durationMs));
        long parsedDuration = durationMs;
        TrackEntry entry = new TrackEntry(id, name, lengthBytes,
            parsedDuration > 0L ? parsedDuration : durationOf(id), codec);
        TrackCatalog.AddResult result = IndexLedger.CATALOG.add(entry);
        switch (result) {
            case ADDED:
            case RENAMED:
                settleAdded(entry, name, id, mtimeMs);
                break;
            case ALREADY_PRESENT:
                settleAlreadyPresent(name, id, mtimeMs);
                // 旧索引里可能留着客户端写坏的时长（例如 30 分钟上限）：重扫到这份文件时
                // 用页头算出的权威值改正（涨版本号与落盘由 correctDuration 处理）
                correctDuration(id, name, parsedDuration, false);
                break;
            case NAME_TAKEN:
                // 两个不同内容抢同一个名字：保留先来的，拒后来的（决策 O：名字全局唯一）
                Log.warn("catalog reject name=" + name
                    + " id=" + id.shortHex() + " (name taken)");
                break;
            default:
                break;
        }
    }

    /**
     * 登记一份**玩家上传**的内容。调用前 `store/<id>.ogg` 必须已经就位。
     *
     * <p>与扫描路径 {@link #register} 的区别只有三处：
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
    public static synchronized TrackCatalog.AddResult registerUploaded(TrackId id, String name,
                                                                      long sizeBytes, String ownerName,
                                                                      String ownerUuid, long addedAt,
                                                                      boolean freshContent) {
        bootstrap();
        return registerUploadedCore(id, name, sizeBytes, ownerName, ownerUuid, addedAt,
            freshContent, false, null, 0L);
    }

    /**
     * 同 {@link #registerUploaded}，但编码与时长已由后台线程从落好的 `store/&lt;id&gt;.ogg` 解析好
     * （上传收尾线程用：校验 / 落盘 / 读页头都在后台做完，主线程只做内存登记与落账，不碰文件 IO）。
     */
    static synchronized TrackCatalog.AddResult registerUploadedKnown(TrackId id, String name,
                                                                     long sizeBytes, String ownerName,
                                                                     String ownerUuid, long addedAt,
                                                                     boolean freshContent, Codec codec,
                                                                     long durationMs) {
        bootstrap();
        return registerUploadedCore(id, name, sizeBytes, ownerName, ownerUuid, addedAt,
            freshContent, true, codec, durationMs);
    }

    private static TrackCatalog.AddResult registerUploadedCore(TrackId id, String name,
                                                               long sizeBytes, String ownerName,
                                                               String ownerUuid, long addedAt,
                                                               boolean freshContent, boolean known,
                                                               Codec codec, long knownDurationMs) {
        if (id == null || name == null) {
            return TrackCatalog.AddResult.NAME_TAKEN;
        }
        TrackEntry existing = IndexLedger.CATALOG.entry(id);
        if (existing != null) {
            Log.debug("catalog upload dup id=" + id.shortHex()
                + " name=" + name + " already known as " + existing.name());
            return TrackCatalog.AddResult.ALREADY_PRESENT;
        }
        TrackId nameOwner = IndexLedger.CATALOG.resolveName(name);
        if (nameOwner != null && !nameOwner.equals(id)) {
            Log.warn("catalog upload reject name=" + name
                + " id=" + id.shortHex() + " (name taken)");
            return TrackCatalog.AddResult.NAME_TAKEN;
        }
        // 时长从刚落到 store/ 的实体页头算（不是客户端在 DONE 里声明的）；
        // 上传通道不信任客户端的任何声明，和编码一样只认磁盘上的字节。
        long parsedDuration;
        Codec usedCodec;
        if (known) {
            parsedDuration = knownDurationMs;
            usedCodec = codec == null ? Codec.UNKNOWN : codec;
            // 后台已读过实体页头：把结果放进同一份缓存，后续 REPORT_DURATION / 同步入口不再读盘
            SERVER_DURATIONS.put(id, Long.valueOf(parsedDuration));
        } else {
            parsedDuration = serverDurationOf(id, new File(audioDir(), id.hex() + ".ogg"));
            usedCodec = codecOf(id);
        }
        TrackCatalog.AddResult result = IndexLedger.CATALOG.add(new TrackEntry(id, name, sizeBytes,
            parsedDuration, usedCodec));
        if (result == TrackCatalog.AddResult.ADDED || result == TrackCatalog.AddResult.RENAMED) {
            IndexLedger.IDS.put(name, id);
            // 上传历史从这里开始记（U12）：latest.log 会轮转，旧账留不住，历史文件不会。
            // 先记 uploaded，再让 forgetDeleted 补 reregistered（这份内容删过又回来时才有）
            HistoryLog.record(id, History.Kind.UPLOADED, name, ownerName);
            forgetDeleted(id, name, ownerName, true);
            saveHistoryNow();
            // 只有"三处都为空"的提交才写归属：盘上还有残留时，这份内容不是他带来的，
            // 写了他的名字就会把别人的内容算进他的配额（见 SubmissionRule）
            if (freshContent) {
                IndexLedger.OWNERS.put(id, new TrackOwner(ownerName, ownerUuid, addedAt));
            }
            IndexLedger.bump();
            dirty = true;
            IndexLedger.mark(id);
            saveIndexNow();
            // 字段名一律 ASCII：控制台是平台编码（中文 Windows = GBK），中文 grep 不到（附录 C.34）
            Log.info("catalog upload name=" + name + " id=" + id.shortHex()
                + " by=" + ownerName + " bytes=" + sizeBytes
                + " owner=" + (freshContent ? "new" : "kept")
                + " codec=" + IndexLedger.CATALOG.entry(id).codec().name() + " version=" + IndexLedger.version()
                + " tracks=" + IndexLedger.CATALOG.size());
        }
        return result;
    }

    /**
     * 源文件当前是否仍是后台哈希时读到的那一份（长度与 mtime 都相同）。
     *
     * <p>不一致时不能把"现在这个文件的属性"写进条目与 {@code IndexLedger.MTIME}：实体是旧 / 半截内容，
     * 索引却记着新文件的长度与时间戳，下一轮扫描会永久判"未变"而不再重哈希（G9-S1）。
     * 这里统一回滚未登记实体、清掉旧 MTIME 并把名字重新排入哈希队列。
     */
    private static boolean sourceMatchesSnapshot(String name, File source, TrackId id,
                                                 long lengthBytes, long mtimeMs) {
        if (source.isFile() && source.length() == lengthBytes
            && source.lastModified() == mtimeMs) {
            return true;
        }
        discardUnregisteredEntity(id);
        IndexLedger.MTIME.remove(name);
        HASH.enqueue(name);
        Log.warn("hash source changed before register name=" + name
            + " id=" + id.shortHex()
            + " snapshot=" + lengthBytes + "/" + mtimeMs
            + " current=" + source.length() + "/" + source.lastModified());
        return false;
    }

    /**
     * 同一份内容已经以**别的名字**登记过：{@code true} = 已处理，调用方直接返回。
     *
     * <p>只补一条"名字 → id"的反查与 mtime，**不改目录里的名字**（理由见调用点的注释）。
     * 这样引用新名字的方块也能解析到同一个 id；列表里显示的仍是第一次登记的那个名字。
     */
    private static boolean sameContentOtherName(String name, TrackId id, long mtimeMs) {
        TrackEntry sameContent = IndexLedger.CATALOG.entry(id);
        if (sameContent == null || sameContent.name().equals(name)) {
            return false;
        }
        IndexLedger.IDS.put(name, id);
        IndexLedger.MTIME.put(name, Long.valueOf(mtimeMs));
        Log.debug("catalog dup name=" + name + " id=" + id.shortHex()
            + " already known as " + sameContent.name() + " (ignored)");
        return true;
    }

    /**
     * 同名文件换了内容：旧 id 让位，否则 {@code add()} 会因为"名字被占用"拒收。
     *
     * <p>四件事都要做，少一件就留一个后患：从目录与反查里摘掉、给旧 id 编一条 `del`
     * （否则重启后它会"复活"）、删 `store/` 里那个孤儿实体（一个 id 只对应一个名字，
     * 不删的话每次"修好文件再传一遍"都会留一份几十兆的垃圾）、清掉来源记录
     * （留着只会在配额统计里凭空多出一份用量）。最后在历史里记一条 `deleted`——
     * 不记的话这首的时间线就断在"上传"上，看不出它是被顶掉还是自己没的。
     */
    private static void evictSameName(String name, TrackId id) {
        TrackId previous = IndexLedger.CATALOG.resolveName(name);
        if (previous == null || previous.equals(id)) {
            return;
        }
        IndexLedger.CATALOG.remove(previous);
        SERVER_DURATIONS.remove(previous);
        IndexLedger.IDS.remove(name);
        // 旧 id 从列表里消失了：追加写要把它编成一条 `del`，否则重启后它会"复活"
        IndexLedger.mark(previous);
        // 一个 id 只对应一个名字，所以"名字被顶掉"之后这个 id 就成了孤儿。
        // 不删的话，每次"修好文件再传一遍"都会在 store/ 里留一份几十兆的垃圾。
        if (IndexLedger.CATALOG.entry(previous) == null) {
            File orphan = new File(audioDir(), previous.hex() + ".ogg");
            if (orphan.isFile() && !orphan.delete()) {
                Log.warn("orphan entity kept (locked): " + orphan.getName());
            }
            // 条目已经没了，来源记录也一起清：留着只会在配额统计里凭空多出一份用量
            IndexLedger.OWNERS.remove(previous);
        }
        // 旧内容从列表里消失了（同名换了内容），历史里记一条 deleted：
        // 不记的话这首的时间线就断在"上传"上，看不出它是被顶掉还是自己没的
        HistoryLog.record(previous, History.Kind.DELETED, name, "server");
        saveHistoryDeferred();
    }

    /** `ADDED` / `RENAMED`：新条目真的进列表了，补反查、涨版本、标脏、记首次见到、落盘。 */
    private static void settleAdded(TrackEntry entry, String name, TrackId id, long mtimeMs) {
        IndexLedger.IDS.put(name, id);
        forgetDeleted(id, name, "server", false);
        IndexLedger.bump();
        dirty = true;
        IndexLedger.mark(id);
        IndexLedger.MTIME.put(name, Long.valueOf(mtimeMs));
        rememberFirstSeen(id);
        saveIndexDeferred();
        Log.info("catalog add name=" + name
            + " id=" + id.shortHex() + " codec=" + entry.codec().name()
            + " version=" + IndexLedger.version() + " tracks=" + IndexLedger.CATALOG.size());
    }

    /**
     * `ALREADY_PRESENT`：内容没变、条目已经在。**不动版本号**——客户端不需要重拉。
     *
     * <p>唯一的活是"mtime 被外部动过"（拷贝 / 还原文件）：刷新持久化的 mtime，否则每次重启
     * 都会把这首重算一遍 sha1。mtime 也是 `put` 行的一部分，所以不标脏的话这一轮什么都没有
     * 提交，重启又重算一次。
     */
    private static void settleAlreadyPresent(String name, TrackId id, long mtimeMs) {
        IndexLedger.IDS.put(name, id);
        forgetDeleted(id, name, "server", false);
        Long knownMtime = IndexLedger.MTIME.get(name);
        if (knownMtime == null || knownMtime.longValue() != mtimeMs) {
            IndexLedger.MTIME.put(name, Long.valueOf(mtimeMs));
            IndexLedger.mark(id);
            saveIndexDeferred();
        }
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
    public static synchronized AdoptResult adoptStore() {
        bootstrap();
        if (!IndexLedger.indexMissing) {
            return new AdoptResult(false, false, 0, 0, 0, 0);
        }
        File store = audioDir();
        return applyStoreScan(scanStoreForAdopt(store, storeAdoptEpoch));
    }

    /**
     * 后台线程做 `store/` 的认领 IO：列目录、判合规（读 8 KB 页头）、删不合规文件、规范改名、
     * 解析时长（最多再读 256 KB 尾）；**不碰任何索引 / 账本 / 内存条目**。结果交回主线程
     * {@link #applyStoreScan} 登记。
     */
    private static final class StoreClaim {
        final TrackId id;
        final File file;
        final long bytes;
        final Codec codec;
        final long durationMs;
        final long mtimeMs;

        StoreClaim(TrackId id, File file, long bytes, Codec codec, long durationMs, long mtimeMs) {
            this.id = id;
            this.file = file;
            this.bytes = bytes;
            this.codec = codec;
            this.durationMs = durationMs;
            this.mtimeMs = mtimeMs;
        }
    }

    private static final class StoreScan {
        final int epoch;
        final File store;
        final boolean unreadable;
        final boolean aborted;
        final List<StoreClaim> claims;
        final int dropped;

        StoreScan(int epoch, File store, boolean unreadable, boolean aborted,
                  List<StoreClaim> claims, int dropped) {
            this.epoch = epoch;
            this.store = store;
            this.unreadable = unreadable;
            this.aborted = aborted;
            this.claims = claims;
            this.dropped = dropped;
        }
    }

    private static final class StoreDone {
        final int epoch;
        final long jobId;
        final StoreScan scan;
        final AdoptResult immediate;
        final Consumer<AdoptResult> callback;

        StoreDone(int epoch, long jobId, StoreScan scan, AdoptResult immediate,
                  Consumer<AdoptResult> callback) {
            this.epoch = epoch;
            this.jobId = jobId;
            this.scan = scan;
            this.immediate = immediate;
            this.callback = callback;
        }
    }

    /** 后台：按文件名排序逐条判 `store/`；不合规的当场删、合规的规范改名并解析页头。 */
    private static StoreScan scanStoreForAdopt(File store, int epoch) {
        String[] names = store.isDirectory() ? store.list() : null;
        if (names == null) {
            return new StoreScan(epoch, store, true, false,
                Collections.<StoreClaim>emptyList(), 0);
        }
        // 名字有冲突时的先后顺序不能由目录顺序决定：同一个 `store/` 每次读出来的顺序可能不同，
        // 认领结果就会跟着变。按文件名排，至少是同一条命令永远给同一个结果
        Arrays.sort(names);
        List<StoreClaim> claims = new ArrayList<StoreClaim>();
        int dropped = 0;
        for (int i = 0; i < names.length; i++) {
            if (epoch != storeAdoptEpoch) {
                return new StoreScan(epoch, store, false, true,
                    Collections.<StoreClaim>emptyList(), 0);
            }
            String fileName = names[i];
            File file = new File(store, fileName);
            TrackId id = AdoptRules.idOf(fileName);
            long bytes = file.isFile() ? file.length() : -1L;
            // 判据与投放口登记、上传落盘同一条（logic/AdmissionRules）：认得出 / 确定认不出 / 读不到判不了
            OggCodec.Head head = bytes > 0L ? OggCodec.probe(file) : null;
            AdmissionRules.Decision decision = AdmissionRules.decide(head);
            Codec codec = head == null ? Codec.UNKNOWN : head.codec;
            AdoptRules.Verdict verdict = AdoptRules.check(fileName, bytes, decision);
            if (verdict == AdoptRules.Verdict.SKIP_TEMP) {
                continue;
            }
            if (verdict == AdoptRules.Verdict.SKIP_UNREADABLE) {
                // **读不到 = 判不了，不是判不合格**：这一轮别动它（删掉就是删用户自己的一份好歌）
                Log.info("catalog adopt skip file=" + fileName + " why=" + AdoptRules.reason(verdict));
                continue;
            }
            if (verdict != AdoptRules.Verdict.CLAIM || id == null) {
                if (deleteAdopted(file, verdict)) {
                    dropped++;
                }
                continue;
            }
            // **认领之前先把文件名规范成 `<小写 id>.ogg`**（理由见 StoreFiles#canonical）
            File canonical = StoreFiles.canonical(store, file, id);
            if (canonical == null) {
                continue;
            }
            file = canonical;
            long durationMs = OggDuration.durationMsOf(file);
            long mtimeMs = file.lastModified();
            claims.add(new StoreClaim(id, file, bytes, codec, durationMs, mtimeMs));
        }
        return new StoreScan(epoch, store, false, false, claims, dropped);
    }

    /** 主线程（持有类锁）：把后台扫描结果登记进索引、建基线并整份落盘。 */
    private static AdoptResult applyStoreScan(StoreScan scan) {
        File store = scan.store;
        if (scan.unreadable) {
            // 目录不在 / 读不出名单：**什么都不动**。认领一半再放弃，比不认领更难收拾
            Log.error("catalog adopt cannot list dir=" + store.getAbsolutePath());
            return new AdoptResult(false, true, 0, 0, 0, 0);
        }
        if (scan.aborted) {
            return new AdoptResult(false, false, 0, 0, 0, 0);
        }
        AdoptTally tally = new AdoptTally();
        tally.dropped = scan.dropped;
        for (int i = 0; i < scan.claims.size(); i++) {
            StoreClaim claim = scan.claims.get(i);
            TrackId id = claim.id;
            String preferred = historyNameOf(id);
            String name = adoptedName(id, preferred);
            if (name == null) {
                // 连 `<sha1>.ogg` 都腾不出来（名字被别的条目占着）：留着文件、下次再说
                Log.warn("catalog adopt skip name taken id=" + id.shortHex());
                continue;
            }
            SERVER_DURATIONS.put(id, Long.valueOf(claim.durationMs));
            TrackEntry entry = new TrackEntry(id, name, claim.bytes,
                claim.durationMs > 0L ? claim.durationMs : durationOf(id), claim.codec);
            if (IndexLedger.CATALOG.add(entry) != TrackCatalog.AddResult.ADDED) {
                Log.warn("catalog adopt skip add refused id=" + id.shortHex()
                    + " name=" + name);
                continue;
            }
            tally.adopted++;
            if (preferred != null && preferred.equals(name)) {
                tally.named++;
            }
            IndexLedger.IDS.put(name, id);
            IndexLedger.MTIME.put(name, Long.valueOf(claim.mtimeMs));
            // 来源不明：既不写玩家名也不写 UUID（配额统计按 UUID 过滤，空 UUID 不匹配任何人）
            IndexLedger.OWNERS.put(id, TrackOwner.untracked());
            IndexLedger.mark(id);
            IndexLedger.bump();
            HistoryLog.record(id, History.Kind.ADOPTED, name, "unknown");
            if (DeletedLedger.forget(id)) {
                // 账本里记着"删过"：现在它在列表里，那条提示必须跟着消失（与重新登记同一口径）
                markDeleted(id);
                deletedSaveDeferred = true;
                bumpDeletedVersion();
                tally.cleared++;
            }
        }
        setOldIndexAside();
        adoptBaseline(tally);
        // 盘上还没有索引：只能整份写（追加出来的会是一份"只有增量"的文件，重启就空）
        IndexLedger.compact(true);
        if (tally.cleared > 0) {
            saveDeletedNow();
        }
        saveHistoryNow();
        Log.info("catalog adopt claimed=" + tally.adopted + " dropped=" + tally.dropped
            + " cleared=" + tally.cleared + " named=" + tally.named + " version=" + IndexLedger.version()
            + " tracks=" + IndexLedger.CATALOG.size() + " dir=" + store.getAbsolutePath());
        return new AdoptResult(true, false, tally.adopted, tally.dropped, tally.cleared,
            tally.named);
    }

    /**
     * 非阻塞入口（{@code /es server adopt} 用）：扫描 / 删改 / 解析时长全在
     * {@link #ADOPT_EXECUTOR} 上做，主线程在 {@link #applyAdoptions()} 里登记并把结果交给
     * {@code callback}（**回调总在主线程上**；参数会等下一/几拍 tick）。
     */
    public static synchronized void adoptStoreAsync(final Consumer<AdoptResult> callback) {
        bootstrap();
        final int epoch = storeAdoptEpoch;
        if (!IndexLedger.indexMissing) {
            STORE_ADOPT_DONE.add(new StoreDone(epoch, 0L, null,
                new AdoptResult(false, false, 0, 0, 0, 0), callback));
            return;
        }
        if (storeAdoptRunning) {
            // 忙是单独的结果（G.8 A4）：不能与 `adopt_not_needed` 混成同一句回话
            STORE_ADOPT_DONE.add(new StoreDone(epoch, 0L, null,
                new AdoptResult(false, false, true, 0, 0, 0, 0), callback));
            return;
        }
        final long jobId = ++storeAdoptJob;
        storeAdoptRunning = true;
        final File store = audioDir();
        try {
            dispatch(ADOPT_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    StoreScan scan;
                    try {
                        scan = scanStoreForAdopt(store, epoch);
                    } catch (Throwable t) {
                        Log.warn("catalog adopt scan failed dir=" + store.getAbsolutePath(), t);
                        scan = null;
                    }
                    STORE_ADOPT_DONE.add(new StoreDone(epoch, jobId, scan, null, callback));
                }
            });
        } catch (RuntimeException e) {
            storeAdoptRunning = false;
            Log.error("catalog adopt schedule failed", e);
            STORE_ADOPT_DONE.add(new StoreDone(epoch, jobId, null,
                new AdoptResult(false, true, 0, 0, 0, 0), callback));
        }
    }

    /**
     * 盘上那份索引要么不在、要么读不出来：**先把它挪到一边再写**。读不出来的文件可能是
     * 被截断（没什么可惜的），也可能只是"偶发读失败、里面还有东西"——认领要整份覆盖它，
     * 覆盖掉就没法再拿回来看了。改名几乎不花钱，留个证据给管理员。
     */
    private static void setOldIndexAside() {
        File current = CatalogIndex.file();
        if (!current.isFile()) {
            return;
        }
        File backup = new File(current.getParentFile(), current.getName() + ".rejected");
        if (backup.isFile() && !backup.delete()) {
            Log.warn("catalog adopt cannot replace old backup file=" + backup.getName());
        }
        if (current.renameTo(backup)) {
            Log.info("catalog adopt kept old index file=" + backup.getName()
                + " bytes=" + backup.length());
        } else {
            Log.warn("catalog adopt cannot move old index aside file=" + current.getName());
        }
    }

    /**
     * 认领完建立基线：索引缺口就此关闭，以后读写都算"有凭据"。
     *
     * <p>**版本要保证"比客户端手上那份大"**：认领把版本从 0 一路数上来（每首 +1），
     * 但它可能正好等于客户端在闸之前拿到的旧值（11 首 → 11，客户端也是 11）——
     * 那样 sendCatalog 会回 UNCHANGED，客户端守着旧目录永不更新。用"闸前版本 + 1"
     * 收尾：客户端持有的版本不可能超过它，于是必然换来一次全量。
     */
    private static void adoptBaseline(AdoptTally tally) {
        IndexLedger.indexMissing = false;
        indexMissingLogged = false;
        IndexLedger.trusted = true;
        IndexLedger.loaded = true;
        nextLoadAttempt = 0L;
        blockedLogged = false;
        IndexLedger.set(Math.max(IndexLedger.version(), versionBeforeReset) + 1);
        dirty = tally.adopted > 0 || tally.cleared > 0;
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
     *   <li>名字优先取内容历史里最后一次用过的那个（{@link #historyNameOf}），没有就退回
     *       `<sha1>.ogg`——与 {@code /es server adopt} 同一条规则（{@link #adoptedName}）。
     *       从别的服取回来的内容，本地历史里通常没有名字，所以大多数条目会是哈希名；</li>
     *   <li>登记走 {@link #register}：它顺手把实体复制进 `store/`（已存在就跳过），并写索引、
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
    public static synchronized CacheAdoptResult adoptCache() {
        bootstrap();
        if (!IndexLedger.trusted) {
            return new CacheAdoptResult(false, IndexLedger.indexMissing, 0, 0, 0, 0, 0, 0, 0);
        }
        File cache = new File(new File(Explainstone.configDir, Explainstone.MODID),
            Explainstone.CACHE_DIR);
        CacheScan scan = scanCacheForAdopt(cache, cacheAdoptEpoch);
        if (!scan.listed) {
            // 目录不在 / 读不出名单：与"空缓存"分开报，但动作本身没有可做的
            Log.debug("catalog adoptcache no dir=" + cache.getAbsolutePath());
            return new CacheAdoptResult(true, false, 0, 0, 0, 0, 0, 0, 0);
        }
        CacheAdoptJob job = new CacheAdoptJob(cacheAdoptEpoch, 0L, cache, audioDir(),
            scan.items, scan.invalidSkipped, null);
        advanceCacheJob(job, false);
        return finishCacheJob(job);
    }

    /** 后台扫描 `cache/` 得到的一条候选（已读页头 / 页尾并判过合规）。 */
    private static final class CacheItem {
        final String fileName;
        final TrackId id;
        final long bytes;
        final Codec codec;
        final boolean claim;
        final long durationMs;

        CacheItem(String fileName, TrackId id, long bytes, Codec codec, boolean claim,
                  long durationMs) {
            this.fileName = fileName;
            this.id = id;
            this.bytes = bytes;
            this.codec = codec;
            this.claim = claim;
            this.durationMs = durationMs;
        }
    }

    private static final class CacheScan {
        final int epoch;
        final File cache;
        final boolean listed;
        final boolean aborted;
        final List<CacheItem> items;
        final int invalidSkipped;

        CacheScan(int epoch, File cache, boolean listed, boolean aborted,
                  List<CacheItem> items, int invalidSkipped) {
            this.epoch = epoch;
            this.cache = cache;
            this.listed = listed;
            this.aborted = aborted;
            this.items = items;
            this.invalidSkipped = invalidSkipped;
        }
    }

    private static final class CacheScanDone {
        final int epoch;
        final CacheScan scan;
        final CacheAdoptResult immediate;
        final Consumer<CacheAdoptResult> callback;

        CacheScanDone(int epoch, CacheScan scan, CacheAdoptResult immediate,
                      Consumer<CacheAdoptResult> callback) {
            this.epoch = epoch;
            this.scan = scan;
            this.immediate = immediate;
            this.callback = callback;
        }
    }

    private static final class CacheCopyDone {
        final int epoch;
        final long jobId;
        final boolean ok;

        CacheCopyDone(int epoch, long jobId, boolean ok) {
            this.epoch = epoch;
            this.jobId = jobId;
            this.ok = ok;
        }
    }

    private static final class CacheAdoptJob {
        final int epoch;
        final long jobId;
        final File cache;
        final File store;
        final List<CacheItem> items;
        final CacheTally tally = new CacheTally();
        final Consumer<CacheAdoptResult> callback;
        int next;
        boolean copyPending;
        CacheItem pendingItem;
        String pendingName;
        File pendingSource;

        CacheAdoptJob(int epoch, long jobId, File cache, File store, List<CacheItem> items,
                      int invalidSkipped, Consumer<CacheAdoptResult> callback) {
            this.epoch = epoch;
            this.jobId = jobId;
            this.cache = cache;
            this.store = store;
            this.items = items;
            this.tally.skipped = invalidSkipped;
            this.callback = callback;
        }
    }

    /** 后台：按名字排序列 `cache/`，对名字像实体的普通文件读页头 / 页尾（不碰索引）。 */
    private static CacheScan scanCacheForAdopt(File cache, int epoch) {
        String[] names = cache.isDirectory() ? cache.list() : null;
        if (names == null) {
            return new CacheScan(epoch, cache, false, false,
                Collections.<CacheItem>emptyList(), 0);
        }
        // 顺序不能由目录列举决定：同一批内容的登记次序会跟着进列表，进而决定顺序播放的先后
        Arrays.sort(names);
        List<CacheItem> items = new ArrayList<CacheItem>();
        int invalidSkipped = 0;
        for (int i = 0; i < names.length; i++) {
            if (epoch != cacheAdoptEpoch) {
                return new CacheScan(epoch, cache, true, true,
                    Collections.<CacheItem>emptyList(), 0);
            }
            String fileName = names[i];
            File file = new File(cache, fileName);
            TrackId id = AdoptRules.idOf(fileName);
            if (id == null || !file.isFile()) {
                invalidSkipped++;
                continue;
            }
            long bytes = file.length();
            // 同一判据（logic/AdmissionRules）；读不到 = 判不了 → 不认领，但也不删（cache/ 不是我们的目录）
            OggCodec.Head head = bytes > 0L ? OggCodec.probe(file) : null;
            AdmissionRules.Decision decision = AdmissionRules.decide(head);
            Codec codec = head == null ? Codec.UNKNOWN : head.codec;
            boolean claim = AdoptRules.check(fileName, bytes, decision) == AdoptRules.Verdict.CLAIM;
            long durationMs = claim ? OggDuration.durationMsOf(file) : 0L;
            items.add(new CacheItem(fileName, id, bytes, codec, claim, durationMs));
        }
        return new CacheScan(epoch, cache, true, false, items, invalidSkipped);
    }

    /**
     * 推进一步收缓存作业（主线程，持有类锁）。
     *
     * @param async {@code true} = 需要复制实体时把它交给 {@link #ADOPT_EXECUTOR} 后立刻返回
     *              {@code false}（结果由 {@link #CACHE_COPY_DONE} 带回）；{@code false} = 当前线程直接复制
     * @return 作业是否已经走到头
     */
    private static boolean advanceCacheJob(CacheAdoptJob job, boolean async) {
        while (job.next < job.items.size()) {
            if (job.epoch != cacheAdoptEpoch) {
                return true;
            }
            CacheItem item = job.items.get(job.next++);
            job.tally.scanned++;
            if (IndexLedger.CATALOG.entry(item.id) != null) {
                job.tally.already++;
                continue;
            }
            if (!item.claim) {
                job.tally.skipped++;
                continue;
            }
            String preferred = historyNameOf(item.id);
            String name = adoptedName(item.id, preferred);
            if (name == null) {
                job.tally.failed++;
                continue;
            }
            if (name.equals(item.id.hex() + ".ogg")) {
                job.tally.hashNamed++;
            }
            File source = new File(job.cache, item.fileName);
            File target = new File(job.store, item.id.hex() + ".ogg");
            if (!target.isFile()) {
                if (async) {
                    if (!submitCacheCopy(job, item, name, source, target)) {
                        job.tally.failed++;
                        continue;
                    }
                    job.copyPending = true;
                    job.pendingItem = item;
                    job.pendingName = name;
                    job.pendingSource = source;
                    return false;
                }
                if (!copyCacheSource(name, source, target)) {
                    job.tally.failed++;
                    continue;
                }
            }
            finishCacheItem(job, item, name, source);
        }
        return true;
    }

    /**
     * 实体已经落进 `store/`：按预解析的编码 / 时长登记（与 {@code register} 同一套顺序），
     * 成功后记历史并删 `cache/` 那份；复制失败 / 登记不成功则留着缓存。
     */
    private static void finishCacheItem(CacheAdoptJob job, CacheItem item, String name, File source) {
        TrackId id = item.id;
        if (!source.isFile()) {
            // 排队到实体后源文件没了：与 register 的源检查同口径，不登记
            IndexLedger.MTIME.remove(name);
            job.tally.failed++;
            return;
        }
        long sourceMtimeMs = source.lastModified();
        if (sameContentOtherName(name, id, sourceMtimeMs)) {
            // 复制期间同一内容已被别的名字登记（极小竞态）：缓存留着，别删
            job.tally.failed++;
            return;
        }
        evictSameName(name, id);
        SERVER_DURATIONS.put(id, Long.valueOf(item.durationMs));
        TrackEntry entry = new TrackEntry(id, name, item.bytes,
            item.durationMs > 0L ? item.durationMs : durationOf(id), item.codec);
        TrackCatalog.AddResult result = IndexLedger.CATALOG.add(entry);
        switch (result) {
            case ADDED:
            case RENAMED:
                settleAdded(entry, name, id, sourceMtimeMs);
                break;
            case ALREADY_PRESENT:
                settleAlreadyPresent(name, id, sourceMtimeMs);
                correctDuration(id, name, item.durationMs, false);
                break;
            case NAME_TAKEN:
                Log.warn("catalog reject name=" + name
                    + " id=" + id.shortHex() + " (name taken)");
                break;
            default:
                break;
        }
        if (IndexLedger.CATALOG.entry(id) == null) {
            job.tally.failed++;
            return;
        }
        job.tally.adopted++;
        HistoryLog.record(id, History.Kind.ADOPTED, name, "cache");
        File entity = new File(job.store, id.hex() + ".ogg");
        if (!entity.isFile() || entity.length() != item.bytes) {
            // 实体没落地 / 落地的字节对不上：**不删缓存**，让这份内容至少还有一份
            Log.warn("catalog adoptcache entity mismatch name=" + name
                + " id=" + id.shortHex());
            return;
        }
        if (source.delete()) {
            job.tally.moved++;
        } else {
            Log.warn("catalog adoptcache delete failed file=" + source.getAbsolutePath());
        }
    }

    /** 当前线程（同步单测路径）把 `cache/` 那份复制到 `store/<id>.ogg`；失败记一行并返回 false。 */
    private static boolean copyCacheSource(String name, File source, File target) {
        try {
            File dir = target.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                throw new IOException("cannot create dir: " + dir);
            }
            StoreFiles.copy(source, target);
            return true;
        } catch (IOException e) {
            Log.error("copy to store failed name=" + name, e);
            return false;
        }
    }

    /** 把一条复制任务交给 `ADOPT_EXECUTOR`（后台只复制字节，不碰索引）。 */
    private static boolean submitCacheCopy(final CacheAdoptJob job, final CacheItem item,
                                           final String name, final File source,
                                           final File target) {
        final int epoch = job.epoch;
        final long jobId = job.jobId;
        try {
            dispatch(ADOPT_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    boolean ok;
                    try {
                        ok = epoch == cacheAdoptEpoch
                            && (target.isFile() || copyCacheSource(name, source, target));
                    } catch (Throwable t) {
                        Log.error("copy to store failed name=" + name, t);
                        ok = false;
                    }
                    CACHE_COPY_DONE.add(new CacheCopyDone(epoch, jobId, ok));
                }
            });
            return true;
        } catch (RuntimeException e) {
            Log.error("copy to store schedule failed name=" + name, e);
            return false;
        }
    }

    /** 收尾：记一行汇总、需要时排历史落盘、组装结果（同步与异步共用）。 */
    private static CacheAdoptResult finishCacheJob(CacheAdoptJob job) {
        if (job.tally.adopted > 0) {
            saveHistoryDeferred();
        }
        Log.info("catalog adoptcache scanned=" + job.tally.scanned + " adopted=" + job.tally.adopted
            + " already=" + job.tally.already + " skipped=" + job.tally.skipped
            + " failed=" + job.tally.failed + " moved=" + job.tally.moved
            + " hashNamed=" + job.tally.hashNamed
            + " version=" + IndexLedger.version() + " tracks=" + IndexLedger.CATALOG.size()
            + " dir=" + job.cache.getAbsolutePath());
        return new CacheAdoptResult(true, false, job.tally.scanned, job.tally.adopted,
            job.tally.already, job.tally.skipped, job.tally.failed, job.tally.moved,
            job.tally.hashNamed);
    }

    /**
     * 非阻塞入口（`/es adoptcache` 用）：扫描 / 复制都在 {@link #ADOPT_EXECUTOR} 上做，
     * 主线程只做内存登记与删缓存；结果经 {@link #applyAdoptions()} 交 {@code callback}。
     */
    public static synchronized void adoptCacheAsync(final Consumer<CacheAdoptResult> callback) {
        bootstrap();
        final int epoch = cacheAdoptEpoch;
        if (!IndexLedger.trusted) {
            CACHE_SCAN_DONE.add(new CacheScanDone(epoch, null,
                new CacheAdoptResult(false, IndexLedger.indexMissing, 0, 0, 0, 0, 0, 0, 0),
                callback));
            return;
        }
        if (cacheAdoptRunning) {
            // 忙是单独的结果（G.8 A4）：不能再带着 indexMissing 让客户端回 "索引不可信"
            CACHE_SCAN_DONE.add(new CacheScanDone(epoch, null,
                new CacheAdoptResult(false, false, true, 0, 0, 0, 0, 0, 0, 0),
                callback));
            return;
        }
        cacheAdoptRunning = true;
        final File cache = new File(new File(Explainstone.configDir, Explainstone.MODID),
            Explainstone.CACHE_DIR);
        try {
            dispatch(ADOPT_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    CacheScan scan;
                    try {
                        scan = scanCacheForAdopt(cache, epoch);
                    } catch (Throwable t) {
                        Log.warn("catalog adoptcache scan failed dir=" + cache.getAbsolutePath(), t);
                        scan = null;
                    }
                    CACHE_SCAN_DONE.add(new CacheScanDone(epoch, scan, null, callback));
                }
            });
        } catch (RuntimeException e) {
            cacheAdoptRunning = false;
            Log.error("catalog adoptcache schedule failed", e);
            CACHE_SCAN_DONE.add(new CacheScanDone(epoch, null,
                new CacheAdoptResult(false, true, 0, 0, 0, 0, 0, 0, 0), callback));
        }
    }

    /**
     * 主线程每 tick 取回认领作业的后台结果（{@link CatalogTicker} 调）。
     *
     * <p>类锁只包住内存状态的推进；真正的回调（回聊天框 / 审计）在锁外执行，
     * 免得回调里再碰 {@code CatalogStore} 的其他同步入口时把锁嵌套出意外。
     */
    static void applyAdoptions() {
        List<Runnable> callbacks = new ArrayList<Runnable>();
        synchronized (CatalogStore.class) {
            try {
                drainAdoptions(callbacks);
            } catch (RuntimeException e) {
                Log.warn("catalog adopt apply failed", e);
            }
        }
        for (int i = 0; i < callbacks.size(); i++) {
            try {
                callbacks.get(i).run();
            } catch (RuntimeException e) {
                Log.warn("catalog adopt callback failed", e);
            }
        }
    }

    /** 调用方持有类锁。 */
    private static void drainAdoptions(List<Runnable> callbacks) {
        StoreDone storeDone;
        while ((storeDone = STORE_ADOPT_DONE.poll()) != null) {
            if (storeDone.epoch != storeAdoptEpoch) {
                // 换世界前的任务：结果作废（reset 已把 running / job 清掉）
                continue;
            }
            if (storeDone.immediate != null) {
                queueAdoptCallback(callbacks, storeDone.callback, storeDone.immediate);
                continue;
            }
            if (storeDone.jobId != storeAdoptJob) {
                continue;
            }
            storeAdoptRunning = false;
            storeAdoptJob = 0L;
            AdoptResult result;
            try {
                if (storeDone.scan == null) {
                    result = new AdoptResult(false, true, 0, 0, 0, 0);
                } else {
                    result = applyStoreScan(storeDone.scan);
                }
            } catch (RuntimeException e) {
                Log.warn("catalog adopt apply failed", e);
                result = new AdoptResult(false, true, 0, 0, 0, 0);
            }
            queueAdoptCallback(callbacks, storeDone.callback, result);
        }

        CacheScanDone scanDone;
        while ((scanDone = CACHE_SCAN_DONE.poll()) != null) {
            if (scanDone.epoch != cacheAdoptEpoch) {
                continue;
            }
            if (scanDone.immediate != null) {
                queueCacheCallback(callbacks, scanDone.callback, scanDone.immediate);
                continue;
            }
            if (!cacheAdoptRunning || activeCacheJob != null) {
                continue;
            }
            CacheScan scan = scanDone.scan;
            if (scan == null) {
                cacheAdoptRunning = false;
                queueCacheCallback(callbacks, scanDone.callback,
                    new CacheAdoptResult(false, true, 0, 0, 0, 0, 0, 0, 0));
                continue;
            }
            if (!scan.listed) {
                cacheAdoptRunning = false;
                Log.debug("catalog adoptcache no dir=" + scan.cache.getAbsolutePath());
                queueCacheCallback(callbacks, scanDone.callback,
                    new CacheAdoptResult(true, false, 0, 0, 0, 0, 0, 0, 0));
                continue;
            }
            if (scan.aborted) {
                cacheAdoptRunning = false;
                queueCacheCallback(callbacks, scanDone.callback,
                    new CacheAdoptResult(false, false, 0, 0, 0, 0, 0, 0, 0));
                continue;
            }
            CacheAdoptJob job = new CacheAdoptJob(scan.epoch, ++cacheAdoptJobSeq, scan.cache,
                audioDir(), scan.items, scan.invalidSkipped, scanDone.callback);
            activeCacheJob = job;
            try {
                if (advanceCacheJob(job, true)) {
                    completeActiveCacheJob(callbacks);
                }
            } catch (RuntimeException e) {
                Log.warn("catalog adoptcache apply failed", e);
                activeCacheJob = null;
                cacheAdoptRunning = false;
                queueCacheCallback(callbacks, scanDone.callback,
                    new CacheAdoptResult(false, true, 0, 0, 0, 0, 0, 0, 0));
            }
        }

        CacheCopyDone copyDone;
        while ((copyDone = CACHE_COPY_DONE.poll()) != null) {
            CacheAdoptJob job = activeCacheJob;
            if (job == null || copyDone.jobId != job.jobId || copyDone.epoch != cacheAdoptEpoch) {
                continue;
            }
            if (job.epoch != cacheAdoptEpoch) {
                activeCacheJob = null;
                cacheAdoptRunning = false;
                continue;
            }
            job.copyPending = false;
            CacheItem item = job.pendingItem;
            String name = job.pendingName;
            File source = job.pendingSource;
            job.pendingItem = null;
            job.pendingName = null;
            job.pendingSource = null;
            try {
                if (!copyDone.ok) {
                    job.tally.failed++;
                } else if (IndexLedger.CATALOG.entry(item.id) != null) {
                    // 复制期间这份内容已经以别的途径登记：按"已存在"计，缓存不删
                    job.tally.already++;
                    if (name != null && name.equals(item.id.hex() + ".ogg")
                        && job.tally.hashNamed > 0) {
                        job.tally.hashNamed--;
                    }
                } else {
                    finishCacheItem(job, item, name, source);
                }
                if (advanceCacheJob(job, true)) {
                    completeActiveCacheJob(callbacks);
                }
            } catch (RuntimeException e) {
                Log.warn("catalog adoptcache apply failed", e);
                activeCacheJob = null;
                cacheAdoptRunning = false;
                queueCacheCallback(callbacks, job.callback,
                    new CacheAdoptResult(false, true, 0, 0, 0, 0, 0, 0, 0));
            }
        }
    }

    private static void completeActiveCacheJob(List<Runnable> callbacks) {
        CacheAdoptJob job = activeCacheJob;
        activeCacheJob = null;
        cacheAdoptRunning = false;
        if (job == null) {
            return;
        }
        CacheAdoptResult result = finishCacheJob(job);
        queueCacheCallback(callbacks, job.callback, result);
    }

    private static void queueAdoptCallback(List<Runnable> callbacks,
                                           final Consumer<AdoptResult> callback,
                                           final AdoptResult result) {
        if (callback == null) {
            return;
        }
        callbacks.add(new Runnable() {
            @Override
            public void run() {
                callback.accept(result);
            }
        });
    }

    private static void queueCacheCallback(List<Runnable> callbacks,
                                           final Consumer<CacheAdoptResult> callback,
                                           final CacheAdoptResult result) {
        if (callback == null) {
            return;
        }
        callbacks.add(new Runnable() {
            @Override
            public void run() {
                callback.accept(result);
            }
        });
    }

    /** 删一个判为不合规的 `store/` 文件。**只删普通文件**：目录、正在被占用的都留着并记一行。 */
    private static boolean deleteAdopted(File file, AdoptRules.Verdict verdict) {
        if (file == null || !file.isFile()) {
            return false;
        }
        long bytes = file.length();
        if (file.delete()) {
            Log.info("catalog adopt drop file=" + file.getName() + " bytes=" + bytes
                + " why=" + AdoptRules.reason(verdict));
            return true;
        }
        Log.warn("catalog adopt drop failed file=" + file.getName() + " bytes=" + bytes
            + " why=" + AdoptRules.reason(verdict));
        return false;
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
    public static synchronized DeleteResult deleteTrack(TrackId id, String actor) {
        bootstrap();
        if (writesBlocked()) {
            // 基线没读出来：删内存里的条目既落不了盘，重启又会回来——不如直接说"现在不能删"
            return new DeleteResult(false, null, 0L, false, false);
        }
        if (id == null) {
            return new DeleteResult(false, null, 0L, false, false);
        }
        String name = IndexLedger.CATALOG.nameOf(id);
        if (name == null) {
            return new DeleteResult(false, null, 0L, false, false);
        }
        Removal removal = removeFiles(name, id);
        if (!removal.clean) {
            Log.warn("catalog delete failed name=" + name + " id=" + id.shortHex()
                + " by=" + actor
                + " drop=" + (removal.dropExisted ? String.valueOf(removal.dropRemoved) : "absent")
                + " entity=" + (removal.entityExisted ? String.valueOf(removal.entityRemoved) : "absent"));
            return new DeleteResult(false, name, removal.bytes, removal.dropRemoved,
                removal.entityRemoved);
        }
        // 两处都清干净了才摘条目：顺序反了的话，中途失败会留下"文件在、索引没了"的空档
        dropEntry(name, id, actor);
        Log.info("catalog delete name=" + name + " id=" + id.shortHex()
            + " by=" + actor
            + " drop=" + (removal.dropExisted ? "removed" : "absent")
            + " entity=" + (removal.entityExisted ? "removed" : "absent")
            + " bytes=" + removal.bytes + " version=" + IndexLedger.version()
            + " tracks=" + IndexLedger.CATALOG.size());
        return new DeleteResult(true, name, removal.bytes, removal.dropRemoved,
            removal.entityRemoved);
    }

    /**
     * 删两处文件：投放口原件与 `store/<id>.ogg`。
     *
     * <p>**两条路径各自判"原本在不在、删没删掉"**：只有"原本就不在"和"删掉了"算干净——
     * 把"没删掉"当成"已经不在"会让 {@link #dropEntry} 摘掉一个其实还能播的条目。
     */
    private static Removal removeFiles(String name, TrackId id) {
        Removal removal = new Removal();
        File drop = new File(musicDir(), name);
        removal.dropExisted = drop.isFile();
        if (removal.dropExisted) {
            removal.bytes += drop.length();
            removal.dropRemoved = drop.delete();
        }
        File entity = new File(audioDir(), id.hex() + ".ogg");
        removal.entityExisted = entity.isFile();
        if (removal.entityExisted) {
            removal.bytes += entity.length();
            removal.entityRemoved = entity.delete();
        }
        // **同一内容的别名副本一起删**：{@code sameContentOtherName} 会把"同一份内容以别的
        // 名字出现"登记进 IDS，但不改盘上的文件。只删主名的话，下一轮扫描会以别名把同一个 id
        // 重新登记回来——玩家看到的是"删了又回来"。别名与主名是同一份内容，删这首就等于
        // "它不该在本服"。
        boolean aliasesClean = true;
        for (String alias : IndexLedger.namesOf(id)) {
            if (alias.equals(name)) {
                continue;
            }
            File copy = new File(musicDir(), alias);
            if (!copy.isFile()) {
                continue;
            }
            removal.bytes += copy.length();
            if (copy.delete()) {
                Log.info("catalog delete alias name=" + alias + " id=" + id.shortHex());
            } else {
                aliasesClean = false;
                Log.warn("catalog delete alias failed file=" + copy.getAbsolutePath());
            }
        }
        removal.clean = aliasesClean
            && (!removal.dropExisted || removal.dropRemoved)
            && (!removal.entityExisted || removal.entityRemoved);
        return removal;
    }

    /**
     * 两处文件都清干净之后才走这一步：摘条目、涨版本、记删除账本与历史、三本账各落一次盘。
     *
     * <p>**账本要记**：同名内容再传回来时，客户端会问一句"这首服务端删过"（决策 AR）。
     * <p>**顺序是先摘条目、再记账**：反过来的话，中途失败会留下"客户端被问过一句删除、列表里
     * 却还在"——那个更难解释。现在这个顺序崩了，最多丢一次"这首删过"的提示，事实本身不受影响
     * （条目确实没了，重传也不会被静默吞掉）。
     */
    private static void dropEntry(String name, TrackId id, String actor) {
        IndexLedger.CATALOG.remove(id);
        SERVER_DURATIONS.remove(id);
        // 名字反查表里这个 id 可能有多个名字（别名副本）：一次摘干净，别留"指向不存在 id"的键
        java.util.List<String> knownNames = IndexLedger.namesOf(id);
        if (knownNames.isEmpty()) {
            knownNames = Collections.singletonList(name);
        }
        for (String known : knownNames) {
            IndexLedger.IDS.remove(known);
            IndexLedger.MTIME.remove(known);
        }
        IndexLedger.OWNERS.remove(id);
        IndexLedger.bump();
        dirty = true;
        IndexLedger.mark(id);
        saveIndexNow();
        // 账本要记：同名内容再传回来时，客户端会问一句"这首服务端删过"（决策 AR）
        DeletedLedger.record(id, name);
        markDeleted(id);
        bumpDeletedVersion();
        saveDeletedNow();
        HistoryLog.record(id, History.Kind.DELETED, name, actor);
        saveHistoryNow();
    }

    /**
     * 从 `store/&lt;id&gt;.ogg` 同步权威时长到索引（{@code REPORT_DURATION} 到达时调用）。
     *
     * <p><b>不在 tick 线程读盘</b>：页头解析由登记 / 补拷贝在后台做好并存进
     * {@link #SERVER_DURATIONS}；本方法只查缓存。缓存未命中（典型是重启后第一次碰到某 id）时
     * 交给 {@link #PROBE_EXECUTOR} 解析并**立刻返回 false**，下一拍 {@link #applyDurationSyncs()}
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
    public static synchronized boolean syncDurationFromFile(String name) {
        bootstrap();
        if (name == null) {
            return false;
        }
        TrackId id = IndexLedger.CATALOG.resolveName(name);
        TrackEntry existing = id == null ? null : IndexLedger.CATALOG.entry(id);
        if (existing == null) {
            // 列表外的名字：不是错误，只是没有可持久化的位置（见方法注释）
            return false;
        }
        // **先查缓存，不在 tick 线程碰盘**：登记（扫描 / 上传 / 认领）与补拷贝都在后台解析过页头并把
        // 结果放进 SERVER_DURATIONS；只有重启后第一次碰到某个 id（或缓存被清除）时才会未命中——
        // 那一次交给后台 PROBE_EXECUTOR 解析，下一拍回填并改正索引（TimelineTicker 随后对齐方块）。
        Long cached = SERVER_DURATIONS.get(id);
        if (cached == null) {
            requestDurationParse(id, new File(audioDir(), id.hex() + ".ogg"));
            return false;
        }
        long authoritative = cached.longValue();
        if (authoritative <= 0L) {
            return false;
        }
        // 服务端能从文件页头算出时长：客户端报什么都不作数；若与索引里的旧值不同
        // （旧版本只增不减写坏的 / 客户端首报的估计值），以文件为准改正并落盘。
        if (existing.durationMs() != authoritative) {
            correctDuration(id, name, authoritative, true);
        }
        return true;
    }

    /**
     * 缓存未命中时把 `store/<id>.ogg` 的时长解析排给后台 {@link #PROBE_EXECUTOR}；
     * 结果由 {@link #applyDurationSyncs()} 在主线程回填缓存并改正索引。
     *
     * <p>调用方持有类锁（来自 {@link #syncDurationFromFile}）。同一 id 在途时不重复排。
     */
    private static void requestDurationParse(final TrackId id, final File entity) {
        final String key = id.hex();
        if (!DURATION_PENDING.add(key)) {
            return;
        }
        final int epoch = durationEpoch;
        try {
            dispatch(PROBE_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    long ms = 0L;
                    try {
                        ms = OggDuration.durationMsOf(entity);
                    } catch (Throwable t) {
                        // 任务异常必须自己吞掉：漏一条结果，这个 id 会永远留在 pending 里
                        Log.warn("duration probe failed id=" + id.shortHex(), t);
                    }
                    DURATION_DONE.add(new DurationDone(epoch, id, ms));
                }
            });
        } catch (RuntimeException e) {
            DURATION_PENDING.remove(key);
            Log.warn("duration probe schedule failed id=" + id.shortHex(), e);
        }
    }

    /**
     * 主线程每 tick 取回后台时长解析结果（{@link CatalogTicker} 调）：
     * 回填 {@link #SERVER_DURATIONS}，索引条目还在且时长不同就按文件权威值改正并落盘。
     */
    static synchronized void applyDurationSyncs() {
        DurationDone done;
        while ((done = DURATION_DONE.poll()) != null) {
            if (done.epoch != durationEpoch) {
                // 换世界前的任务：结果属于旧世界，丢弃（reset 已清 pending）
                continue;
            }
            DURATION_PENDING.remove(done.id.hex());
            SERVER_DURATIONS.put(done.id, Long.valueOf(done.durationMs));
            if (done.durationMs <= 0L) {
                continue;
            }
            TrackEntry existing = IndexLedger.CATALOG.entry(done.id);
            if (existing != null && existing.durationMs() != done.durationMs) {
                correctDuration(done.id, existing.name(), done.durationMs, true);
            }
        }
    }

    /**
     * 旧索引缺 codec 字段的条目：读盘阶段先按 Vorbis 兜底，这里把 8KB 页头探测排给后台
     * `explainstone-probe`，结果由主线程 {@link #applyCodecProbes()} 改正编码并记脏回写。
     *
     * <p>调用方持有类锁（{@link #bootstrap()}）。同一 id 在途时不重复排。
     */
    private static void scheduleCodecProbes(List<TrackId> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        final CodecProbe probe = codecProbe;
        final int epoch = codecEpoch;
        for (final TrackId id : ids) {
            if (id == null) {
                continue;
            }
            final String key = id.hex();
            if (!CODEC_PENDING.add(key)) {
                continue;
            }
            final File entity = new File(audioDir(), key + ".ogg");
            try {
                dispatch(PROBE_EXECUTOR, new Runnable() {
                    @Override
                    public void run() {
                        Codec detected = Codec.UNKNOWN;
                        try {
                            detected = probe.detect(entity);
                        } catch (Throwable t) {
                            Log.warn("codec probe failed id=" + id.shortHex(), t);
                        }
                        CODEC_DONE.add(new CodecDone(epoch, id,
                            detected == null ? Codec.UNKNOWN : detected));
                    }
                });
            } catch (RuntimeException e) {
                CODEC_PENDING.remove(key);
                Log.warn("codec probe schedule failed id=" + id.shortHex(), e);
            }
        }
    }

    /**
     * 主线程每 tick 取回后台 codec 探测结果（{@link CatalogTicker} 调）：条目还在且编码不同就
     * 改正编码并记脏回写；探测结果 {@link Codec#UNKNOWN} 时保持 Vorbis 兜底不动。
     */
    static synchronized void applyCodecProbes() {
        CodecDone done;
        while ((done = CODEC_DONE.poll()) != null) {
            if (done.epoch != codecEpoch) {
                continue;
            }
            CODEC_PENDING.remove(done.id.hex());
            if (done.codec == null || done.codec == Codec.UNKNOWN) {
                continue;
            }
            TrackEntry existing = IndexLedger.CATALOG.entry(done.id);
            if (existing == null || existing.codec() == done.codec) {
                continue;
            }
            IndexLedger.CATALOG.updateCodec(done.id, done.codec);
            IndexLedger.bump();
            dirty = true;
            IndexLedger.mark(done.id);
            saveIndexDeferred();
            Log.info("catalog codec backfilled id=" + done.id.shortHex()
                + " codec=" + done.codec.name());
        }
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
     * 把任务交给 {@link #RESTORE_EXECUTOR}，立刻返回；同一 id 在途时不重复排，队列满额时拒绝。
     *
     * @return 实体当前已经可用，或补拷贝已受理（排队 / 正在拷）。**此刻能不能发文件仍要自己看
     *         `store/<id>.ogg` 是否存在且非空**（{@code AudioStore} 会继续回落投放口原件）
     */
    public static synchronized boolean ensureEntity(TrackId id, String name) {
        bootstrap();
        if (id == null) {
            return false;
        }
        File target = new File(audioDir(), id.hex() + ".ogg");
        if (target.isFile() && target.length() > 0L) {
            return true;
        }
        String key = id.hex();
        if (RESTORES.contains(key)) {
            // 已经排过了：本次不重复排，也不在这里等拷贝结束
            return true;
        }
        File source = name == null ? null : new File(musicDir(), name);
        if (source == null || !source.isFile() || source.length() <= 0L) {
            // 0 字节当"还在拷贝"：复制过去也是个空文件，等于把"缺失"变成"损坏"
            return false;
        }
        if (!audioDir().isDirectory() && !audioDir().mkdirs()) {
            return false;
        }
        if (RESTORES.size() >= MAX_PENDING_RESTORES) {
            Log.warn("catalog entity restore queue full id=" + id.shortHex()
                + " pending=" + RESTORES.size());
            return false;
        }
        RESTORES.add(key);
        try {
            dispatch(RESTORE_EXECUTOR, restoreTask(id, name, source, target));
        } catch (RuntimeException e) {
            // 线程池拒收（理论上不会发生）也不能把在途登记留在集合里挡住后续重试
            RESTORES.remove(key);
            Log.warn("entity restore schedule failed id=" + id.shortHex(), e);
            return false;
        }
        Log.debug("catalog entity restore queued id=" + id.shortHex() + " name=" + name
            + " pending=" + RESTORES.size());
        return true;
    }

    /**
     * 后台补拷贝：只写实体文件、解析页头并把结果放进 {@link #RESTORED}，不碰索引 / 账本；
     * 成败都清掉在途登记。
     *
     * <p>与 {@link HashPipeline} 的后台任务同一条纪律：异常必须自己吞掉并记日志，
     * 否则线程池会静默吞掉（Worker 重开），日志里什么都看不到。
     */
    private static Runnable restoreTask(final TrackId id, final String name,
                                        final File source, final File target) {
        final String key = id.hex();
        final int epoch = restoreEpoch;
        return new Runnable() {
            @Override
            public void run() {
                try {
                    StoreFiles.copy(source, target);
                    // 实体补回来以后重新解析页头（时长解析放后台，结果交回主线程统一改索引）
                    SERVER_DURATIONS.remove(id);
                    long durationMs = OggDuration.durationMsOf(target);
                    RESTORED.add(new Restored(epoch, id, name, target, durationMs));
                    Log.debug("catalog entity restored id=" + id.shortHex()
                        + " name=" + name + " durationMs=" + durationMs);
                } catch (IOException e) {
                    Log.warn("entity restore failed id=" + id.shortHex()
                        + " name=" + name, e);
                } catch (Throwable e) {
                    Log.warn("entity restore failed id=" + id.shortHex()
                        + " name=" + name, e);
                } finally {
                    // 只移除本代次登记的在途标记：旧世界任务结束不能删掉新世界同 id 的标记（G9-S7）
                    synchronized (CatalogStore.class) {
                        if (epoch == restoreEpoch) {
                            RESTORES.remove(key);
                        }
                    }
                }
            }
        };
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
    static synchronized void applyRestoredEntities() {
        Restored restored;
        while ((restored = RESTORED.poll()) != null) {
            if (restored.epoch != restoreEpoch) {
                continue;
            }
            TrackEntry existing = IndexLedger.CATALOG.entry(restored.id);
            if (existing == null) {
                if (restored.target.isFile()) {
                    boolean gone = restored.target.delete();
                    Log.warn("entity restore orphan " + (gone ? "removed" : "delete failed")
                        + " id=" + restored.id.shortHex() + " name=" + restored.name);
                }
                continue;
            }
            SERVER_DURATIONS.remove(restored.id);
            if (restored.durationMs > 0L) {
                SERVER_DURATIONS.put(restored.id, Long.valueOf(restored.durationMs));
                correctDuration(restored.id, existing.name(), restored.durationMs, false);
            }
        }
    }

    /** 账本变过了（记了一条 `deleted` 或抹掉一条）。 */
    private static void markDeleted(TrackId id) {
        DeletedLedger.mark(id);
    }

    /**
     * 记一条内容历史 + 排进"待追加"。
     *
     * <p>**所有历史写入都必须走这里**（U12 硬限制 1）：直接调 {@code history.record} 的话，
     * 事件只进了内存，落盘时不会被编进行里——重启后时间线就少一段，而且完全静默。
     */

    /**
     * 这份内容重新登记了：把"被删过"那条抹掉（**按内容抹，名字无关**）。
     *
     * <p>不抹的话，玩家删了又传回来，以后每次提交都会再问他一遍"这首服务端删过，还提交吗"——
     * 明明已经重新登记了。换名字传回来同样要抹：账本记的是"这首歌"。
     *
     * @param who       让这份内容回来的人（上传者名）；扫描路径没有提交者，传 {@code server}
     * @param immediate 立即落盘（上传这类显式动作）还是跟扫描节拍合并（扫描路径：一次补 50 首
     *                  回来时不该写 50 遍账本）
     */
    private static void forgetDeleted(TrackId id, String name, String who, boolean immediate) {
        if (DeletedLedger.forget(id)) {
            markDeleted(id);
            if (immediate) {
                saveDeletedNow();
            } else {
                deletedSaveDeferred = true;
            }
            // 抹掉也是一次变化：客户端要停止对这首弹"删过"的确认
            bumpDeletedVersion();
            // 账本上看不出"删过又回来"，历史里才有这条时间线（U12）。只有真的抹掉了才记：
            // 首次上传时账本里本来就没有这一条，不该凭空写一个 reregistered
            HistoryLog.record(id, History.Kind.REREGISTERED, name, who);
            if (immediate) {
                saveHistoryNow();
            } else {
                saveHistoryDeferred();
            }
            Log.debug("deleted forget id=" + id.shortHex() + " name=" + name);
        }
    }

    /**
     * 记住"这份内容第一次进列表的时刻"（投放口淘汰的判据，U3）。
     *
     * <p>**只在没有记录时写**：已有 {@code addedAt} 的（上传登记写下的、升级后第一次扫描记下的）
     * 一律不刷新——每次扫描都刷新等于把它永久变成"最新"，淘汰永远轮不到它。
     *
     * <p>写的是 {@link TrackOwner}，但名字与 UUID 都留空：投放口扫描来的内容不属于任何玩家，
     * 配额统计按 UUID 过滤（空 UUID 不匹配任何人），所以这里只借用它的 {@code addedAt} 字段。
     */
    private static void rememberFirstSeen(TrackId id) {
        if (IndexLedger.OWNERS.containsKey(id)) {
            return;
        }
        IndexLedger.OWNERS.put(id, new TrackOwner(TrackOwner.NONE, TrackOwner.NO_UUID,
            System.currentTimeMillis()));
    }

    /**
     * 摘掉一条"两处都没有"的条目（审计路径）。**只改内存**，落盘由调用方合并做一次。
     *
     * <p>动手前再对一次名字：审计是一趟目录遍历 + 一趟条目遍历，中间夹着别的线程登记是可能的
     * （比如后台哈希刚登记了一首同名歌）。名字对不上就什么都不做——宁可下一轮再判，也不能摘错。
     *
     * @return 是否真的摘掉了
     */
    private static boolean dropEntity(TrackId id, String name) {
        String known = IndexLedger.CATALOG.nameOf(id);
        if (known == null || !known.equals(name)) {
            return false;
        }
        IndexLedger.CATALOG.remove(id);
        SERVER_DURATIONS.remove(id);
        IndexLedger.IDS.remove(name);
        IndexLedger.MTIME.remove(name);
        IndexLedger.OWNERS.remove(id);
        // **对外的版本号也要涨**：IndexLedger.CATALOG.remove 只涨它自己那份（索引语义），
        // 而协议与日志用的是这里的 version。漏了这一行，客户端永远不会知道列表少了东西
        // （条目没了而版本没变，客户端列表里就会挂着死条目）。
        IndexLedger.bump();
        dirty = true;
        IndexLedger.mark(id);
        droppedLog(id, name);
        return true;
    }

    /**
     * 下载路径发现"实体发不出去、又没有原件"时登记一下，下一轮审计处理
     * （见 {@link EntityAuditor#suspect(TrackId)}）。
     */
    public static synchronized void suspectBrokenEntity(TrackId id) {
        EntityAuditor.suspect(id);
    }

    /**
     * 跑一轮实体审计。
     *
     * <p>判据、名额、可疑份的处理全在 {@link EntityAuditor}（那边只认账接口与 {@link #AUDIT_OPS}）；
     * 这里只剩"把本类的四个动作递过去"。调用点：启动（{@link #bootstrap}）、
     * 同步重扫（{@link #scanOnce} / {@link #rescanNow}）、周期后台扫描结果应用（{@link #applyScanned} → {@link #applyAsyncScan}）。
     */
    private static void auditEntities() {
        auditEntities(null, inspectStore(audioDir()));
    }

    /**
     * 用已经列好的 `music/` 与 `store/` 结果做审计（周期路径用：两样都由后台扫描带来，主线程
     * 不再列目录、也不再为每个缺失条目 `exists()`）。
     *
     * <p>{@code listing == null} 时回落到 {@link #AUDIT_OPS} 自己的 exists 判据（启动 / 手动重扫）；
     * 否则"原件在不在"直接查扫描列出的普通文件名集合，目录读不出时一律返回"不知道"（不下架）。
     */
    private static void auditEntities(CatalogScan.Listing listing, StoreView store) {
        if (listing == null) {
            EntityAuditor.audit(AUDIT_OPS, store.names, AUDIT_OPS);
            return;
        }
        final Set<String> musicNames = new HashSet<String>();
        for (CatalogScan.FileInfo info : listing.files()) {
            musicNames.add(info.name);
        }
        // 同名**目录**也算原件还在（G.8 A5）：只收普通文件会把 `music/<曲名>` 是目录的条目误判成"两处都没有"
        musicNames.addAll(listing.directories());
        final boolean readable = listing.readable();
        EntityAudit.Sources scannedSources = new EntityAudit.Sources() {
            @Override
            public Boolean has(String name) {
                if (!readable) {
                    // 投放口目录没挂上 / 读不出来：与旧的 exists 路径在"目录不在"时回 null 同一底线
                    return null;
                }
                return Boolean.valueOf(name != null && musicNames.contains(name));
            }
        };
        EntityAuditor.audit(AUDIT_OPS, store == null ? null : store.names, scannedSources);
    }

    // ── ⑧ 落盘、版本与脏标记 ─────────────────────────────────────────────────────

    /** 取走"有没有变化"的标记：{@link CatalogTicker} 在看家节拍用它决定要不要广播。 */
    public static synchronized boolean takeDirty() {
        boolean was = dirty;
        dirty = false;
        return was;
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
    /** 重置周期扫描状态机：推进代次，清结果队列与在途标志。 */
    private static void resetScanState() {
        scanEpoch++;
        scanSeq++;
        scanInFlight = false;
        SCAN_RESULTS.clear();
        PENDING_RESCANS.clear();
    }

    /** 重置 codec 探测状态机：推进代次，清 pending 与结果队列。 */
    private static void resetCodecProbeState() {
        codecEpoch++;
        CODEC_PENDING.clear();
        CODEC_DONE.clear();
    }

    /** 重置孤儿清扫状态机：推进代次并清在途标志（与后台清扫的代次复核同锁）。 */
    private static synchronized void resetSweepState() {
        sweepEpoch++;
        orphanSweepRunning = false;
    }

    /** 重置时长探测状态机：推进自己的代次，清 pending 与结果队列。 */
    private static void resetDurationProbeState() {
        durationEpoch++;
        DURATION_PENDING.clear();
        DURATION_DONE.clear();
    }

    /** 重置实体补拷贝状态机：推进代次，清在途集合与结果队列。 */
    private static void resetRestoreState() {
        restoreEpoch++;
        RESTORES.clear();
        RESTORED.clear();
    }

    /** 重置 store 认领状态机：推进代次，清在途标志 / 作业序号与结果队列。 */
    private static void resetStoreAdoptState() {
        storeAdoptEpoch++;
        storeAdoptRunning = false;
        storeAdoptJob = 0L;
        STORE_ADOPT_DONE.clear();
    }

    /** 重置 cache 认领状态机：推进代次，清在途标志 / 作业序号 / 当前作业与结果队列。 */
    private static void resetCacheAdoptState() {
        cacheAdoptEpoch++;
        cacheAdoptRunning = false;
        cacheAdoptJobSeq = 0L;
        activeCacheJob = null;
        CACHE_SCAN_DONE.clear();
        CACHE_COPY_DONE.clear();
    }

    public static synchronized void reset() {
        boolean was = IndexLedger.loaded;
        // 停服/换存档前把攒着的写盘交出去，并**等它落完**：扫描路径的登记只在这一点上落盘，
        // 直接清表等于把这一轮扫出来的条目全丢了（文件还在，下次启动会重扫，但版本号会退）
        flushDeferred();
        WriteQueue.flushAndWait(FLUSH_TIMEOUT_MS);
        // 等不到 / 已超时也要隔离：槽里残留的追加 / 全量属于旧世界，推进代次后清空，
        // 写线程上还没落盘的任务在提交前发现代次不符会放弃，不会盖住新世界的索引
        WriteQueue.resetEpoch();
        IndexLedger.CATALOG.clear();
        SERVER_DURATIONS.clear();
        // 各套后台状态机自己的重置入口（决策 CR）：推进自己的代次并清结果队列 / pending / 在途标志 / 作业序号
        resetDurationProbeState();
        resetCodecProbeState();
        resetSweepState();
        resetStoreAdoptState();
        resetCacheAdoptState();
        resetRestoreState();
        IndexLedger.IDS.clear();
        IndexLedger.MTIME.clear();
        IndexLedger.OWNERS.clear();
        HASH.reset();
        resetScanState();
        DeletedLedger.clear();
        HistoryLog.clear();
        IndexLedger.set(0);
        versionBeforeReset = 0;
        lastFingerprint = Long.MIN_VALUE;
        IndexLedger.loaded = false;
        dirty = false;
        scanCount = 0;
        lastSkippedLog = null;
        lastStrayLog = null;
        indexSaveDeferred = false;
        historySaveDeferred = false;
        deletedSaveDeferred = false;
        // 脏集合必须清：不清的话，下一个世界第一次 flush 会把"上一个世界改过的 id"
        // 当成"这个世界改过的"编成 put 行，追加到新存档的 ndjson 里——凭空多出条目
        IndexLedger.clearDirty();
        IndexLedger.reset();
        // 基线可信位也要清：下一个世界还没读盘，这期间任何落盘都不该发生
        IndexLedger.trusted = false;
        // "索引丢了"是**这个世界**的事：换存档 / 重启后由下一次 bootstrap 重新判
        IndexLedger.indexMissing = false;
        indexMissingLogged = false;
        nextLoadAttempt = 0L;
        blockedLogged = false;
        EntityAuditor.reset();
        if (was) {
            Log.info("catalog reset (server stopping)");
        }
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
     *   <li>这一轮脏的 id 超过全表一半（或超过 {@link #MAX_DELTA_ROWS}）：编 500 行 put 不比
     *       写一份全量省，而且留下更多历史行等下一轮压缩来吃；</li>
     *   <li>历史待追加事件攒到 {@link #MAX_HISTORY_PENDING}：压缩天然包含它们；</li>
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
    public static synchronized void flushDeferred() {
        if (!IndexLedger.loaded) {
            // 还没读过盘：此时的 IndexLedger.CATALOG 是空的，写出去等于把 index.ndjson 清空
            return;
        }
        boolean indexCompacted = false;
        if (baselineLost(WriteQueue.Kind.INDEX)) {
            IndexLedger.compact(false);
            indexCompacted = true;
            indexSaveDeferred = false;
        } else if (indexSaveDeferred) {
            indexSaveDeferred = false;
            indexCompacted = IndexLedger.put(false);
        }
        boolean deletedCompacted = false;
        if (baselineLost(WriteQueue.Kind.DELETED)) {
            DeletedLedger.compact(false);
            deletedCompacted = true;
            deletedSaveDeferred = false;
        } else if (deletedSaveDeferred) {
            deletedSaveDeferred = false;
            deletedCompacted = DeletedLedger.put(false);
        }
        boolean historyCompacted = false;
        if (baselineLost(WriteQueue.Kind.HISTORY)) {
            HistoryLog.compact(false);
            historyCompacted = true;
            historySaveDeferred = false;
        } else if (historySaveDeferred) {
            historySaveDeferred = false;
            historyCompacted = HistoryLog.put(false);
        }
        // 没有新变更、但文件已经被追加得够长了：这时也要压一次，否则它只会越来越长
        if (!indexCompacted && WriteQueue.shouldCompact(WriteQueue.Kind.INDEX)) {
            IndexLedger.compact(false);
        }
        if (!deletedCompacted && WriteQueue.shouldCompact(WriteQueue.Kind.DELETED)) {
            DeletedLedger.compact(false);
        }
        if (!historyCompacted && WriteQueue.shouldCompact(WriteQueue.Kind.HISTORY)) {
            HistoryLog.compact(false);
        }
    }

    /** 扫描路径的索引写盘：先攒着，由 {@link #flushDeferred()} 合并提交。 */
    private static void saveIndexDeferred() {
        indexSaveDeferred = true;
    }

    /** 扫描路径的历史写盘：同上。 */
    private static void saveHistoryDeferred() {
        historySaveDeferred = true;
    }

    /**
     * 立即提交索引（玩家显式动作：上传、下架、时长修正）。
     *
     * <p>"立即"= 不等静默，**不是**在主线程上写：写盘永远在 {@code explainstone-writer} 上。
     * 顺手取消掉攒着的那次，免得稍后再写一遍同样的内容。
     */
    private static void saveIndexNow() {
        indexSaveDeferred = false;
        IndexLedger.put(true);
    }

    /** 立即提交历史（玩家显式动作）。 */
    private static void saveHistoryNow() {
        historySaveDeferred = false;
        HistoryLog.put(true);
    }

    /** 立即提交账本。 */
    private static void saveDeletedNow() {
        deletedSaveDeferred = false;
        DeletedLedger.put(true);
    }

    // ------------------------------------------------------------------ 打标

    /** 曲目变过了（新增 / 改名 / 补时长 / 换内容 / 被摘掉）。 */

    /** 账本变了：服务端 10 秒一次的推送据此发现变化。 */
    private static void bumpDeletedVersion() {
        DeletedLedger.bump();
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

    /** 一次认领的四个计数（聚在一处，免得循环体往外递四个 `int[]`）。 */
    private static final class AdoptTally {
        int adopted;
        int dropped;
        int cleared;
        int named;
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

    /** 一次「收 `cache/`」的七个计数。 */
    private static final class CacheTally {
        int scanned;
        int adopted;
        int already;
        int skipped;
        int failed;
        int moved;
        int hashNamed;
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

    /** 一次删除在两处文件上的结果（{@link #removeFiles} 的返回值）。 */
    private static final class Removal {
        long bytes;
        boolean dropExisted;
        boolean dropRemoved;
        boolean entityExisted;
        boolean entityRemoved;
        /** 两处都"原本不在"或"删掉了"才算干净；任一失败就不许摘条目。 */
        boolean clean;
    }

}
