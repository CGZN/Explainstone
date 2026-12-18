package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.AdoptRules;
import com.ginka.explainstone.logic.DropCapacity;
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
 * 后台线程有两类：{@link HashPipeline} 的哈希任务（不碰静态状态，结果经结果队列交回），
 * 以及 {@link #RESTORE_EXECUTOR} 的实体补拷贝（只写 `store/` 文件、清时长缓存、解析页头并把结果
 * 放进 {@link #RESTORED} 交回主线程，自身不改索引 / 账本）。复制实体（{@link StoreFiles#copy}）
 * 可能同时来自这几条线，锁在 {@code StoreFiles} 里。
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
     * 实体补拷贝的后台线程：单线程 daemon、优先级低一档。
     *
     * <p>为什么不能在调用线程上拷：{@link #ensureEntity} 的调用方都在服务端 tick 线程
     * （实体审计每 5–10 秒最多补一份、下载路径按分片请求触发），一次整文件复制最长 32 MiB；
     * 机械盘上足以把 tick 卡住数秒。复制只写 `store/<id>.ogg.ogg.copy`（实体名 + `.ogg.copy`）再原子改名成实体，
     * 不碰索引与任何账本；单线程也让机械盘上不会多路复制互相打散寻道。
     */
    private static final ExecutorService RESTORE_EXECUTOR = Executors.newSingleThreadExecutor(
        new ThreadFactory() {
            private int index;

            @Override
            public synchronized Thread newThread(Runnable task) {
                Thread thread = new Thread(task, "explainstone-restore-" + (++index));
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            }
        });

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
     * 这里不考虑 0.x 的目录布局，放错地方的文件由 {@link #warnStrayFiles()} 指名报出来。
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
        warnStrayFiles();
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
     * 扫一次投放口，把"新出现或内容变了"的名字排进哈希队列。
     *
     * <p>这里**不做哈希**——哈希在 {@link #pumpHashQueue} 里按 tick 摊开。
     *
     * @return true = 有新的待处理项
     */
    public static synchronized boolean refreshIfChanged() {
        return scanOnce(true);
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
        // **投放口容量与格式治理放在扫描之前**（U3/U4）：格式不在 `settings.json` 的
        // `dropFormats` 里的、超单文件上限的都先挪进 rejected/，超总量的按加入时间挤掉最老的。
        // 放在扫描之后的话，"这一轮看到的目录"已经包含了马上要被挪走的文件，指纹与入队都得重算一遍。
        long singleFileLimit = DropCapacity.singleFileLimit(ServerSettings.bytes());
        DropStore.rejectInvalid(singleFileLimit, ServerSettings.formats());
        DropStore.enforceLimit();
        CatalogScan.Snapshot snapshot = CatalogScan.scan(musicDir(), singleFileLimit);
        lastScanFiles = snapshot.entries().size();
        // **先记"被忽略的文件"，再判指纹**：不合格的文件不进指纹，若放在 early return 之后，
        // 往目录里丢一个 .mp3 会完全静默（"补歌不生效"最常见的一类）。
        logSkipped(snapshot.skipped());
        warnStrayFiles();
        // 实体审计也要能周期性跑：管理员在服务端运行中删掉 store/ 里的文件时，
        // 只靠启动那次审计就得等到重启才摘掉死条目。
        if (++scanCount % AUDIT_EVERY_SCANS == 0 && periodicAudit) {
            auditEntities();
        }
        // 拒收区（rejected/）也要有上限：它只会在"有文件被拒收"时变大，所以平时不用扫；
        // 这里按自己的节拍（5 分钟）看一次，顺带兜住"管理员自己往里面塞东西"
        DropStore.maybeEnforceRejectLimit();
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
     * 指出"放错地方"的文件：`store/` 里出现了不是本模组命名的 `.ogg`。
     *
     * <p>这类文件永远不会被扫描，症状与"根本没扫到"一模一样，所以必须留一行指名道姓的日志。
     * 只在集合变化时打，避免每个扫描节拍刷。
     */
    private static void warnStrayFiles() {
        StringBuilder found = new StringBuilder();
        int count = 0;
        File[] files = audioDir().isDirectory() ? audioDir().listFiles() : null;
        if (files != null) {
            for (File file : files) {
                if (file == null || !file.isFile()
                    || !file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".ogg")
                    || isEntityName(file.getName())) {
                    continue;
                }
                if (count++ < 5) {
                    if (found.length() > 0) {
                        found.append(" | ");
                    }
                    found.append(file.getAbsolutePath());
                }
            }
        }
        String text = count + ":" + found;
        if (text.equals(lastStrayLog)) {
            return;
        }
        lastStrayLog = text;
        if (count == 0) {
            return;
        }
        Log.warn("catalog warn stray-ogg count=" + count + " files=" + found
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
        if (done.error != null) {
            // 记下这次看到的时间：文件没再被改动就不再反复重试（否则每个扫描节拍刷一行日志）。
            // 正在被拷贝的文件大小/mtime 还在变，下一轮自然会重试。
            IndexLedger.MTIME.put(done.name, Long.valueOf(done.mtimeMs));
            Log.error("hash failed name=" + done.name, done.error);
            return;
        }
        if (done.id == null) {
            // 文件在排队与读取之间消失了：当它没出现过，等下一轮扫描重新发现
            IndexLedger.MTIME.remove(done.name);
            return;
        }
        register(done.name, new File(musicDir(), done.name), done.id);
    }

    /**
     * 后台任务：算 sha1 + 落实体。**不碰任何静态可变状态**，结果只往 HashPipeline 的结果队列 里放一条。
     *
     * <p>异常必须自己吞掉并交一条"失败结果"回去：漏一条，它的名字就永远留在 {@link HashPipeline}
     * 里，后面的结果全被它堵住、整个队列从此停摆（而且日志里什么都看不到）。
     */

    // ── ⑥ 登记与认领 ─────────────────────────────────────────────────────────

    private static void register(String name, File source, TrackId id) {
        if (!source.isFile()) {
            // 排队时在、轮到它时没了（管理员刚删掉）：不登记——否则会写进一条 size=0、
            // codec=UNKNOWN 的坏条目，客户端每次点它都白等一次超时。留给下一轮扫描按目录实际情况处理
            IndexLedger.MTIME.remove(name);
            return;
        }
        if (!copyIntoStore(name, source, id)) {
            return;
        }
        // **同一份内容换个名字出现：扫描不替玩家改名**（实测踩到过：把一首歌拷成副本，
        // 目录里原本那首会被"改名"成副本名，引用旧名字的方块全变"缺失"）。
        // 改名只由上传触发（那是玩家的显式声明）；扫描只负责"发现新文件"。
        if (sameContentOtherName(name, source, id)) {
            return;
        }
        evictSameName(name, id);
        // 编码在登记时认一次：投放口那份就在手上，读 8KB 页头，比之后再去 store/ 读一遍更省。
        // 时长同理：从同一份文件的 Ogg 页头/granule 算出来，不依赖客户端上报。
        long parsedDuration = serverDurationOf(id, source);
        TrackEntry entry = new TrackEntry(id, name, source.length(),
            parsedDuration > 0L ? parsedDuration : durationOf(id), OggCodec.detect(source));
        TrackCatalog.AddResult result = IndexLedger.CATALOG.add(entry);
        switch (result) {
            case ADDED:
            case RENAMED:
                settleAdded(entry, name, source, id);
                break;
            case ALREADY_PRESENT:
                settleAlreadyPresent(name, source, id);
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
        long parsedDuration = serverDurationOf(id, new File(audioDir(), id.hex() + ".ogg"));
        TrackCatalog.AddResult result = IndexLedger.CATALOG.add(new TrackEntry(id, name, sizeBytes,
            parsedDuration, codecOf(id)));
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
     * 把投放口那份字节复制进 `store/`（已经有一份就不再复制）。{@code false} = 复制失败、别登记。
     *
     * <p>先建目录再写：`store/` 可能整个不在（新装、被删）。建不出来就报错返回——
     * 不登记比登记了一条"实体找不到"的条目好。
     */
    private static boolean copyIntoStore(String name, File source, TrackId id) {
        File target = new File(audioDir(), id.hex() + ".ogg");
        if (target.isFile()) {
            return true;
        }
        if (!audioDir().isDirectory() && !audioDir().mkdirs()) {
            Log.error("cannot create audio dir: " + audioDir());
            return false;
        }
        try {
            StoreFiles.copy(source, target);
            return true;
        } catch (IOException e) {
            Log.error("copy to store failed name=" + name, e);
            return false;
        }
    }

    /**
     * 同一份内容已经以**别的名字**登记过：{@code true} = 已处理，调用方直接返回。
     *
     * <p>只补一条"名字 → id"的反查与 mtime，**不改目录里的名字**（理由见调用点的注释）。
     * 这样引用新名字的方块也能解析到同一个 id；列表里显示的仍是第一次登记的那个名字。
     */
    private static boolean sameContentOtherName(String name, File source, TrackId id) {
        TrackEntry sameContent = IndexLedger.CATALOG.entry(id);
        if (sameContent == null || sameContent.name().equals(name)) {
            return false;
        }
        IndexLedger.IDS.put(name, id);
        IndexLedger.MTIME.put(name, Long.valueOf(source.lastModified()));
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
    private static void settleAdded(TrackEntry entry, String name, File source, TrackId id) {
        IndexLedger.IDS.put(name, id);
        forgetDeleted(id, name, "server", false);
        IndexLedger.bump();
        dirty = true;
        IndexLedger.mark(id);
        IndexLedger.MTIME.put(name, Long.valueOf(source.lastModified()));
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
    private static void settleAlreadyPresent(String name, File source, TrackId id) {
        IndexLedger.IDS.put(name, id);
        forgetDeleted(id, name, "server", false);
        Long knownMtime = IndexLedger.MTIME.get(name);
        long currentMtime = source.lastModified();
        if (knownMtime == null || knownMtime.longValue() != currentMtime) {
            IndexLedger.MTIME.put(name, Long.valueOf(currentMtime));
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
        String[] names = store.isDirectory() ? store.list() : null;
        if (names == null) {
            // 目录不在 / 读不出名单：**什么都不动**。认领一半再放弃，比不认领更难收拾
            Log.error("catalog adopt cannot list dir=" + store.getAbsolutePath());
            return new AdoptResult(false, true, 0, 0, 0, 0);
        }
        // 名字有冲突时的先后顺序不能由目录顺序决定：同一个 `store/` 每次读出来的顺序可能不同，
        // 认领结果就会跟着变。按文件名排，至少是同一条命令永远给同一个结果
        Arrays.sort(names);
        AdoptTally tally = new AdoptTally();
        for (String fileName : names) {
            adoptOne(store, fileName, tally);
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
        return new AdoptResult(true, false, tally.adopted, tally.dropped, tally.cleared, tally.named);
    }

    /**
     * 认领 `store/` 里的一条文件（{@link #adoptStore()} 的循环体）。
     *
     * <p>四种出路：临时文件跳过（不动）、不合规删掉、名字腾不出来就留着下次、合规才登记。
     * **顺序就是行为**：先判合不合规（不合规的连名字都不用取）、再规范文件名、再取名字、
     * 最后才动账——调换任何两步，都会出现"删了本该认领的"或"登记了一个找不到的文件"。
     */
    private static void adoptOne(File store, String fileName, AdoptTally tally) {
        File file = new File(store, fileName);
        TrackId id = AdoptRules.idOf(fileName);
        long bytes = file.isFile() ? file.length() : -1L;
        Codec codec = bytes > 0L ? OggCodec.detect(file) : Codec.UNKNOWN;
        AdoptRules.Verdict verdict = AdoptRules.check(fileName, bytes, codec);
        if (verdict == AdoptRules.Verdict.SKIP_TEMP) {
            return;
        }
        if (verdict != AdoptRules.Verdict.CLAIM || id == null) {
            if (deleteAdopted(file, verdict)) {
                tally.dropped++;
            }
            return;
        }
        // **认领之前先把文件名规范成 `<小写 id>.ogg`**。`AdoptRules.idOf` 大小写
        // 不敏感（Windows 上十六进制段可能被改成大写），而发送路径一律按 `store/<小写>.ogg`
        // 拼（{@link AudioStore#resolveById}）：在**大小写敏感**的文件系统上，认领了
        // `ABC….OGG` 之后那次查找永远落空——条目在列表里、每次下载都失败。
        // 改不成就跳过：文件本身是合规的，改名失败不等于该删
        File canonical = StoreFiles.canonical(store, file, id);
        if (canonical == null) {
            return;
        }
        file = canonical;
        String preferred = historyNameOf(id);
        String name = adoptedName(id, preferred);
        if (name == null) {
            // 连 `<sha1>.ogg` 都腾不出来（名字被别的条目占着）：留着文件、下次再说。
            // 这种情况只可能出现在"索引丢了、但内存里已经扫进了一份投放口"的混合状态
            Log.warn("catalog adopt skip name taken id=" + id.shortHex());
            return;
        }
        long parsedDuration = serverDurationOf(id, file);
        TrackEntry entry = new TrackEntry(id, name, bytes,
            parsedDuration > 0L ? parsedDuration : durationOf(id), codec);
        if (IndexLedger.CATALOG.add(entry) != TrackCatalog.AddResult.ADDED) {
            Log.warn("catalog adopt skip add refused id=" + id.shortHex()
                + " name=" + name);
            return;
        }
        tally.adopted++;
        if (preferred != null && preferred.equals(name)) {
            tally.named++;
        }
        IndexLedger.IDS.put(name, id);
        IndexLedger.MTIME.put(name, Long.valueOf(file.lastModified()));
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
        String[] names = cache.isDirectory() ? cache.list() : null;
        if (names == null) {
            // 目录不在 / 读不出名单：与"空缓存"分开报，但动作本身没有可做的
            Log.debug("catalog adoptcache no dir=" + cache.getAbsolutePath());
            return new CacheAdoptResult(true, false, 0, 0, 0, 0, 0, 0, 0);
        }
        // 顺序不能由目录列举决定：同一批内容的登记次序会跟着进列表，进而决定顺序播放的先后
        Arrays.sort(names);
        CacheTally tally = new CacheTally();
        for (String fileName : names) {
            adoptCachedOne(cache, fileName, tally);
        }
        if (tally.adopted > 0) {
            saveHistoryDeferred();
        }
        Log.info("catalog adoptcache scanned=" + tally.scanned + " adopted=" + tally.adopted
            + " already=" + tally.already + " skipped=" + tally.skipped + " failed=" + tally.failed
            + " moved=" + tally.moved + " hashNamed=" + tally.hashNamed
            + " version=" + IndexLedger.version() + " tracks=" + IndexLedger.CATALOG.size()
            + " dir=" + cache.getAbsolutePath());
        return new CacheAdoptResult(true, false, tally.scanned, tally.adopted, tally.already,
            tally.skipped, tally.failed, tally.moved, tally.hashNamed);
    }

    /**
     * 收 `cache/` 里的一条（{@link #adoptCache()} 的循环体）。
     *
     * <p>**先登记、再删缓存**：`register` 会顺手把实体复制进 `store/` 并写索引，有了索引条目
     * 它才不会被 {@link #sweepOrphans} 当孤儿清走；反过来先删缓存，复制一失败这份内容就没了。
     * 删之前还要核字节数——对不上就留着缓存那份（两份内容相同，多占的是缓存，不是数据）。
     */
    private static void adoptCachedOne(File cache, String fileName, CacheTally tally) {
        File file = new File(cache, fileName);
        TrackId id = AdoptRules.idOf(fileName);
        if (id == null || !file.isFile()) {
            // 不是内容寻址的名字 / 子目录：不是这条路上该处理的东西，也不删
            tally.skipped++;
            return;
        }
        tally.scanned++;
        if (IndexLedger.CATALOG.entry(id) != null) {
            tally.already++;
            return;
        }
        long bytes = file.length();
        Codec codec = bytes > 0L ? OggCodec.detect(file) : Codec.UNKNOWN;
        if (AdoptRules.check(fileName, bytes, codec) != AdoptRules.Verdict.CLAIM) {
            tally.skipped++;
            return;
        }
        String preferred = historyNameOf(id);
        String name = adoptedName(id, preferred);
        if (name == null) {
            // 连 `<sha1>.ogg` 都腾不出来：留着文件，等下一次
            tally.failed++;
            return;
        }
        if (name.equals(id.hex() + ".ogg")) {
            tally.hashNamed++;
        }
        // 先登记（它会按需把实体复制进 store/ 并写索引），再谈"移动"
        register(name, file, id);
        if (IndexLedger.CATALOG.entry(id) == null) {
            tally.failed++;
            return;
        }
        tally.adopted++;
        HistoryLog.record(id, History.Kind.ADOPTED, name, "cache");
        File entity = new File(audioDir(), id.hex() + ".ogg");
        if (!entity.isFile() || entity.length() != bytes) {
            // 实体没落地 / 落地的字节对不上：**不删缓存**，让这份内容至少还有一份
            Log.warn("catalog adoptcache entity mismatch name=" + name
                + " id=" + id.shortHex());
            return;
        }
        if (file.delete()) {
            tally.moved++;
        } else {
            Log.warn("catalog adoptcache delete failed file=" + file.getAbsolutePath());
        }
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
        long authoritative = serverDurationOf(id, new File(audioDir(), id.hex() + ".ogg"));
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
            RESTORE_EXECUTOR.execute(restoreTask(id, name, source, target));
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
                    RESTORES.remove(key);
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
     * 这里只剩"把本类的四个动作递过去"。调用点有三处：启动（{@link #bootstrap}）、
     * 每 N 次重扫（{@link #scanOnce}）、手动重扫（{@link #rescanNow}）。
     */
    private static void auditEntities() {
        EntityAuditor.audit(AUDIT_OPS);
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
    public static synchronized void reset() {
        boolean was = IndexLedger.loaded;
        // 停服/换存档前把攒着的写盘交出去，并**等它落完**：扫描路径的登记只在这一点上落盘，
        // 直接清表等于把这一轮扫出来的条目全丢了（文件还在，下次启动会重扫，但版本号会退）
        flushDeferred();
        WriteQueue.flushAndWait(FLUSH_TIMEOUT_MS);
        IndexLedger.CATALOG.clear();
        SERVER_DURATIONS.clear();
        // 换存档：旧世界的补拷贝结果一律作废（后台任务还可能在跑，靠代次区分）
        restoreEpoch++;
        RESTORED.clear();
        IndexLedger.IDS.clear();
        IndexLedger.MTIME.clear();
        IndexLedger.OWNERS.clear();
        HASH.reset();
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
        /** 没执行，而且是"`store/` 读不出名单"（另一个没执行的原因见 {@link #ok}）。 */
        public final boolean unreadable;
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
            this.ok = ok;
            this.unreadable = unreadable;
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
        /** {@code false} = 索引不可信，一个文件都没动（见 {@link IndexLedger#indexMissing}）。 */
        public final boolean ok;
        public final boolean indexMissing;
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
            this.ok = ok;
            this.indexMissing = indexMissing;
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
