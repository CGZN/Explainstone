package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.ginka.explainstone.logic.LocalAudioIndex;
import com.ginka.explainstone.logic.LocalFile;
import com.ginka.explainstone.logic.LocalIndexHashQueue;
import com.ginka.explainstone.logic.LocalServerKey;
import com.ginka.explainstone.logic.UploadReplyTable;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.PacketUploadReply;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

/**
 * 本机 {@code music/}（以及并排的 {@code rejected/}）的**后台目录索引**。
 *
 * <p>为什么要有它：上传界面与自动上传都要回答"本机现在有哪些文件、各是什么编码"。若各自在主线程
 * 上做——上传界面每 0.5 秒 {@code listFiles} + 逐个读 8KB 页头，自动上传每 2 秒 {@code listFiles}
 * ——一页几十首就是几十次开文件，主线程一停就轮到音频缓冲饿死。
 *
 * <p>只有这里碰磁盘：一条常驻 daemon 线程按需重扫，结果是一份不可变快照
 * （{@link #entries()}）。界面与自动上传都只读快照——**读快照不落盘**，所以开界面不再有 I/O。
 *
 * <p>编码判定按「名字 + 体积 + 修改时间」缓存：同名文件被替换时这三项一定变，判定跟着更新；
 * 内容没变的文件不必每个扫描周期重开一次。
 *
 * <p><b>发现即算（决策 DO 第 3 批）</b>：{@link #setIndexFile} 异步装入 {@code local-index.ndjson}
 * 后，这里把扫描结果与 {@code LocalAudioIndex} 对账；同名同三元组复用已存 sha1，不重算。新文件或
 * 变化的文件由单线程 {@code explainstone-local-index-hash} 按名字序预哈希，哈希前后各复核一次
 * {@code (size, mtimeMs)}；不一致 / 读失败 / 文件消失就留空并在至少 1000ms 后重排。主线程只读
 * {@link #knownId} / {@link #relationOf} 的不可变内存快照，不在查询里读文件。目录不可读或不存在
 * 时不动索引表；只有成功列目录才剪掉消失的文件身份及其关系，防止挂盘误删。
 *
 * <p><b>{@code rejected/} 也在这里扫</b>：那一格是被投放口挪出来的失败品（格式不对、超单文件上限）
 * 与下架后剩下的实体。它们**不在** {@link #entries()} 里——自动上传与「全部上传」只看投放口那份
 * 快照；上传页多画一段，是为了让"我拖进去的歌不见了"有个看得见的下落。
 */
public final class LocalMusicIndex {

    /** 两次重扫的最小间隔：界面 0.5 秒刷新一次，这里再收一道，避免连点重扫打出密集 I/O。 */
    private static final long MIN_INTERVAL_MS = 200L;

    /** 预哈希线程名（决策 DO 固定）。 */
    private static final String HASH_THREAD_NAME = "explainstone-local-index-hash";

    private static final ExecutorService SCANNER = Threads.single("explainstone-local-index");
    /** 预哈希与延迟唤醒都在这条单线程上串行执行（线程名固定）。 */
    private static final ScheduledExecutorService HASHER =
        Executors.newSingleThreadScheduledExecutor(Threads.named(HASH_THREAD_NAME));

    private static final LocalIndexStore.Clock SYSTEM_CLOCK = new LocalIndexStore.Clock() {
        @Override
        public long nowMs() {
            return System.currentTimeMillis();
        }
    };

    /** 可注入的哈希读取口：生产走 {@link Hasher#sha1Of(File)}，单测可模拟算到一半文件变了。 */
    interface HashReader {
        TrackId sha1Of(File file) throws IOException;
    }

    private static final HashReader DEFAULT_HASH_READER = new HashReader() {
        @Override
        public TrackId sha1Of(File file) throws IOException {
            return Hasher.sha1Of(file);
        }
    };

    /** 可注入的延迟唤醒口（单测用手动调度器，不靠真实线程与 sleep）。 */
    interface WakeScheduler {
        void schedule(Runnable task, long delayMs);
    }

    /**
     * 扫描快照、活动账本、索引存储与预哈希注入点：同一份索引生命周期，随换索引文件 /
     * {@link #resetForTest()} 一起作废（活动作用域随进世界 / 换服切换）。
     */
    private static final class State {
        /** 保护工作索引、作用域表与哈希队列；主线程查询只读 volatile 快照，不拿这把锁。 */
        final Object lock = new Object();

        /** 投放口目录快照；{@code null} = 尚未设置。 */
        volatile File dir;
        volatile List<LocalFile> entries = Collections.emptyList();
        /**
         * 拒收区（{@code config/explainstone/rejected/}）的快照，**按被拒时间从新到旧**。
         *
         * <p>为什么不按名字排：这一格里的名字是"玩家原来那个名字"或"内容哈希"，按名字排对他没有意义；
         * 而他多半是来找"刚才拖错的那份"，最近被拒的排在最上面最省事。
         */
        volatile List<LocalFile> rejected = Collections.emptyList();
        /** 拒收区目录；{@code null} = 没有（多人服上本机不会有这一格）。 */
        volatile File rejectDir;

        /** 扫目录任务在途标记与上次请求时刻（节流）。 */
        final AtomicBoolean queued = new AtomicBoolean(false);
        long lastRequestMs;

        /** 名字 → 上次判定的（体积 + 修改时间 + 编码）。只在扫描线程读写。 */
        final Map<String, CodecInfo> codecs = new ConcurrentHashMap<String, CodecInfo>();

        /** 可修改的工作索引：只在 lock 内读写。 */
        LocalAudioIndex workingIndex = new LocalAudioIndex();
        /** 主线程 / 界面读取的独立不可变快照：每次工作索引变化后整体替换。 */
        volatile LocalAudioIndex indexSnapshot = new LocalAudioIndex();
        /** 索引文件加载并完成首次对账后为 true；之前 knownId / relationOf 返回 null。 */
        volatile boolean indexReady;
        /** 当前服务器作用域（local 或 mp/<host>/<port>）；null = 不归属任何服 / 非法键。 */
        volatile String activeScope;
        /** 存储层；生产只由 setIndexFile 创建，读写都由它的固定线程执行。 */
        volatile LocalIndexStore indexStore;
        /** 每次设置索引文件 / 单测重置递增；旧加载回调与旧哈希任务据此作废。 */
        long indexGeneration;
        /** 最近一次扫描是否成功列目录；只有成功列目录才允许剪掉消失文件。 */
        boolean lastScanOk;

        /** 预哈希排队逻辑；所有调用都在 lock 内。 */
        final LocalIndexHashQueue hashQueue = new LocalIndexHashQueue();
        final AtomicBoolean hashRunning = new AtomicBoolean(false);
        final AtomicBoolean hashWake = new AtomicBoolean(false);

        /** 可注入时钟、哈希读取口与延迟唤醒口（生产默认值 / 单测替换）。 */
        volatile LocalIndexStore.Clock clock = SYSTEM_CLOCK;
        volatile HashReader hashReader = DEFAULT_HASH_READER;
        volatile WakeScheduler wakeScheduler;
    }

    private static final State STATE = new State();

    private LocalMusicIndex() {
    }

    /** 客户端初始化时设一次（{@code ClientSetup#init}）。 */
    public static void setDir(File musicDir) {
        STATE.dir = musicDir;
        STATE.entries = Collections.emptyList();
        STATE.codecs.clear();
        synchronized (STATE.lock) {
            // 目录换了：上一次成功列目录的 seen 不再代表这个目录，等新一次成功扫描再剪枝
            STATE.lastScanOk = false;
        }
        requestRefresh();
    }

    /**
     * 拒收区的位置：与 {@code music/} 并排（{@code ClientSetup#init} 里跟着一起设）。
     *
     * <p>**不建目录**：这一格只由服务端在真的挪文件时创建。多人服上本机没有它，这里就是一份空快照，
     * 上传页一行也不会多出来。
     */
    public static void setRejectDir(File directory) {
        STATE.rejectDir = directory;
        STATE.rejected = Collections.emptyList();
        requestRefresh();
    }

    /**
     * 设置本地音频索引文件并异步读盘（{@code ClientSetup#init} 调用）。
     *
     * <p>只把路径交给 {@link LocalIndexStore}，不在这里读文件；首次加载完成回调里接管快照并对账。
     * 全局身份与哈希队列只在换索引文件 / 单测重置时清空，不随客户端会话代次重置。
     */
    public static void setIndexFile(File indexFile) {
        attachIndexFile(indexFile, null, null, null);
    }

    /**
     * 当前服务器作用域（由 {@code ClientSetup.Ticker} 进世界 / 换服时切）；非法键按 null 处理。
     * 只切活动账本：全局身份、别服关系与哈希队列都不清。
     */
    public static void setActiveScope(String serverKey) {
        String normalized = LocalAudioIndex.isValidServerKey(serverKey) ? serverKey : null;
        synchronized (STATE.lock) {
            if (normalized == null ? STATE.activeScope == null : normalized.equals(STATE.activeScope)) {
                return;
            }
            STATE.activeScope = normalized;
            if (STATE.indexReady && normalized != null && STATE.workingIndex.touchScope(normalized)) {
                publishAndPersistLocked();
            }
        }
    }

    /** 索引是否已加载并完成首次对账；完成之前查询接口一律返回 null。 */
    public static boolean isReady() {
        return STATE.indexReady;
    }

    /** 当前生效的服务器作用域（归一化后的键）；未进世界 / 键非法时为 null。 */
    public static String activeScope() {
        return STATE.activeScope;
    }

    /**
     * 查当前内存索引里与 {@code (name, size, mtimeMs)} 匹配的缓存 sha1；没有 / 未加载 / 已变化返回 null。
     * 只读不可变快照，不做任何文件 IO 或重新算哈希。
     */
    public static TrackId knownId(String name, long sizeBytes, long modifiedMs) {
        return STATE.indexSnapshot.knownId(name, sizeBytes, modifiedMs);
    }

    /** 当前活动作用域下某个名字的关系结论；未加载 / 无作用域 / 无关系返回 null。 */
    public static LocalAudioIndex.Relation relationOf(String name) {
        String scope = STATE.activeScope;
        if (scope == null || name == null) {
            return null;
        }
        return STATE.indexSnapshot.relation(scope, name);
    }

    /**
     * 回写一份上传期间算出的 sha1（决策 DO 第 4 批）。
     *
     * <p>只有索引已加载、身份当前三元组与传入完全一致（或身份尚未登记）才接受：上传开始时读到的
     * 三元组若已经过时，这份摘要属于旧内容，绝不能盖掉扫描刚登记的新身份。成功回写后顺手清掉该名字
     * 尚未开始的预哈希排队与冷却（在途任务由它自己收尾）。
     */
    public static boolean rememberHash(String name, long sizeBytes, long modifiedMs, TrackId sha1) {
        if (sha1 == null || !LocalAudioIndex.isValidName(name) || sizeBytes < 0L) {
            return false;
        }
        long mtime = modifiedMs < 0L ? 0L : modifiedMs;
        synchronized (STATE.lock) {
            if (!STATE.indexReady) {
                return false;
            }
            LocalAudioIndex.Identity existing = STATE.workingIndex.identity(name);
            if (existing != null
                && (existing.sizeBytes() != sizeBytes || existing.modifiedMs() != mtime)) {
                // 索引身份已经换了：旧内容的摘要不覆盖新身份
                return false;
            }
            if (existing == null) {
                STATE.workingIndex.observeFile(name, sizeBytes, mtime);
            }
            boolean changed = STATE.workingIndex.applyHash(name, sizeBytes, mtime, sha1);
            // 已有 sha1：把该名字尚未开始的预哈希排队 / 冷却清掉（传入非空 sha1 时 offer 只清队列）
            STATE.hashQueue.offer(name, sizeBytes, mtime, sha1, nowMs());
            if (changed) {
                publishAndPersistLocked();
            }
            return changed;
        }
    }

    /** 上传成功 DONE（未确认）：当前作用域记 pending，等目录刷新认下。 */
    public static boolean markUploadPending(String name) {
        synchronized (STATE.lock) {
            if (!STATE.indexReady || STATE.activeScope == null) {
                return false;
            }
            if (!STATE.workingIndex.markPending(STATE.activeScope, name)) {
                return false;
            }
            publishAndPersistLocked();
            return true;
        }
    }

    /** 已登记（手动确认上传成功 DONE / DUPLICATE）：删掉当前作用域的关系。 */
    public static boolean markUploadRegistered(String name) {
        synchronized (STATE.lock) {
            if (!STATE.indexReady || STATE.activeScope == null) {
                return false;
            }
            if (!STATE.workingIndex.markRegistered(STATE.activeScope, name)) {
                return false;
            }
            publishAndPersistLocked();
            return true;
        }
    }

    /** 本端上传失败（读盘 / 超时）：按原因码把当前作用域结论记成 unsent（可重试由原因码决定）。 */
    public static boolean markUploadFailure(String name, String reason) {
        synchronized (STATE.lock) {
            if (!STATE.indexReady || STATE.activeScope == null) {
                return false;
            }
            if (!STATE.workingIndex.markUploadFailure(STATE.activeScope, name, reason)) {
                return false;
            }
            publishAndPersistLocked();
            return true;
        }
    }

    /**
     * 把服务端上传回执记入当前作用域账本（决策 DO ④）。
     *
     * <p>映射：DONE→pending；DUPLICATE→已登记删关系；DUPLICATE_OTHER_NAME / NAME_TAKEN→need_rename；
     * NEED_CONFIRM→deleted；其余拒绝码→unsent 对应原因（retryable 由原因码决定）；HASH_MISMATCH 额外
     * 作废现有 sha1 并重新排预哈希；ACCEPT 只是进入发片，不改结论。作用域为空 / 索引未就绪时不写任何关系。
     */
    public static boolean markUploadResult(String name, int replyCode, String text) {
        boolean needHashDrain = false;
        boolean changed = false;
        synchronized (STATE.lock) {
            if (!STATE.indexReady || STATE.activeScope == null || name == null) {
                return false;
            }
            String scope = STATE.activeScope;
            UploadReplyTable.Reply rule = UploadReplyTable.of(replyCode);
            switch (rule.indexOutcome) {
                case NONE:
                    return false;
                case PENDING:
                    changed = STATE.workingIndex.markPending(scope, name);
                    break;
                case REGISTERED:
                    changed = STATE.workingIndex.markRegistered(scope, name);
                    break;
                case NEED_RENAME_OTHER:
                    changed = STATE.workingIndex.markNeedRename(scope, name, rule.reason, text);
                    break;
                case NEED_RENAME_TAKEN:
                    changed = STATE.workingIndex.markNeedRename(scope, name, rule.reason, "");
                    break;
                case DELETED:
                    changed = STATE.workingIndex.markDeleted(scope, name);
                    break;
                case FAILURE:
                    changed = STATE.workingIndex.markUploadFailure(scope, name, rule.reason);
                    break;
                case FAILURE_REHASH:
                    // 先作废旧哈希（旧关系一并清掉），再记可重试失败，最后按当前身份重新排预哈希
                    boolean invalidated = STATE.workingIndex.invalidateHash(name);
                    boolean failed = STATE.workingIndex.markUploadFailure(scope, name, rule.reason);
                    changed = invalidated || failed;
                    LocalAudioIndex.Identity identity = STATE.workingIndex.identity(name);
                    if (identity != null) {
                        needHashDrain = STATE.hashQueue.offer(name, identity.sizeBytes(),
                            identity.modifiedMs(), identity.sha1(), nowMs());
                    }
                    break;
                default:
                    changed = STATE.workingIndex.markUploadFailure(scope, name,
                        LocalAudioIndex.REASON_ABORTED);
                    break;
            }
            if (changed) {
                publishAndPersistLocked();
            }
        }
        if (needHashDrain) {
            requestHashDrain();
        }
        return changed;
    }

    /** 上传回执包重载：直接取 {@code code()} 与 {@code text()}。 */
    public static boolean markUploadResult(String name, PacketUploadReply reply) {
        if (reply == null) {
            return false;
        }
        return markUploadResult(name, reply.code(), reply.text());
    }

    /**
     * 用一份服务端目录（名字 → 内容 id）对账当前作用域：同名同 sha1 删关系、同名异 sha1 记
     * name_taken、同 sha1 异名记 duplicate_other_name；pending 只在 {@code freshAnswer=true} 的
     * 完整目录答复后仍不存在时回落 unsent。作用域为空 / 索引未就绪时不动。
     */
    public static boolean onCatalog(Map<String, TrackId> catalog, boolean freshAnswer) {
        synchronized (STATE.lock) {
            if (!STATE.indexReady || STATE.activeScope == null) {
                return false;
            }
            if (!STATE.workingIndex.reconcileCatalog(STATE.activeScope, catalog, freshAnswer)) {
                return false;
            }
            publishAndPersistLocked();
            return true;
        }
    }

    /** 目录列表重载（客户端 {@code ClientCatalog} 用）。 */
    public static boolean onCatalog(List<TrackEntry> entries, boolean freshAnswer) {
        if (entries == null) {
            return false;
        }
        Map<String, TrackId> catalog = new HashMap<String, TrackId>();
        for (TrackEntry entry : entries) {
            if (entry != null) {
                catalog.put(entry.name(), entry.id());
            }
        }
        return onCatalog(catalog, freshAnswer);
    }

    /**
     * 用远端删除镜像校准当前作用域：命中 sha1 记 deleted，镜像不再含该 sha1 时 deleted 回 unsent；
     * 只作用于远端（local 忽略 deleted），{@code ids == null} 表示镜像不可用、不动。
     */
    public static boolean onDeletedMirror(Collection<TrackId> ids) {
        if (ids == null) {
            return false;
        }
        Set<TrackId> set = new HashSet<TrackId>(ids);
        synchronized (STATE.lock) {
            if (!STATE.indexReady || STATE.activeScope == null || LocalServerKey.isLocal(STATE.activeScope)) {
                return false;
            }
            if (!STATE.workingIndex.applyDeletedMirror(STATE.activeScope, set)) {
                return false;
            }
            publishAndPersistLocked();
            return true;
        }
    }

    /** 当前快照（不可变；可能比磁盘旧最多一个扫描周期）。 */
    public static List<LocalFile> entries() {
        return STATE.entries;
    }

    /** 拒收区的快照（不可变，按被拒时间从新到旧；可能为空）。 */
    public static List<LocalFile> rejected() {
        return STATE.rejected;
    }

    /** 最近一次扫描完成的时间（毫秒）；{@code 0} = 还没扫过。 */
    /** 排一次后台重扫（节流 + 合并：同一时刻最多一个任务在跑）。 */
    public static void requestRefresh() {
        long now = nowMs();
        if (now - STATE.lastRequestMs < MIN_INTERVAL_MS) {
            return;
        }
        STATE.lastRequestMs = now;
        if (!STATE.queued.compareAndSet(false, true)) {
            return;
        }
        ClientThreads.execute(SCANNER, new Runnable() {
            @Override
            public void run() {
                try {
                    scanNow();
                } finally {
                    STATE.queued.set(false);
                }
            }
        });
    }

    /** 只在扫描线程调用：整表替换，主线程看到的永远是一份完整的不可变列表。 */
    private static void scanNow() {
        scanMusic();
        scanReject();
    }

    /** 投放口：逐份判编码（一次 8KB 页头读），按名字排序。 */
    private static void scanMusic() {
        File directory = STATE.dir;
        if (directory == null || !directory.isDirectory()) {
            STATE.entries = Collections.emptyList();
            markScanFailed();
            return;
        }
        File[] files = directory.listFiles();
        if (files == null) {
            STATE.entries = Collections.emptyList();
            markScanFailed();
            return;
        }
        List<LocalFile> list = new ArrayList<LocalFile>(files.length);
        Set<String> seen = new HashSet<String>();
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            String name = file.getName();
            long size = file.length();
            long modified = file.lastModified();
            // 只认 .ogg：判编码要读文件头，没必要为 .mp3 这类（注定被判 BLOCKED）也读一遍
            Codec codec = name.toLowerCase(Locale.ROOT).endsWith(".ogg")
                ? codecOf(file, name, size, modified) : Codec.UNKNOWN;
            list.add(new LocalFile(file, name, size, modified, codec));
            seen.add(name);
        }
        // 名字排序：多首同时拷进来时按字典序处理，行为可预期（不是"随文件系统高兴"）
        Collections.sort(list, new Comparator<LocalFile>() {
            @Override
            public int compare(LocalFile left, LocalFile right) {
                return left.name().compareTo(right.name());
            }
        });
        // 已经不在目录里的名字别一直占着缓存（玩家删歌 / 改名会把条目留下来）
        STATE.codecs.keySet().retainAll(seen);
        STATE.entries = Collections.unmodifiableList(list);

        boolean needHashDrain = false;
        synchronized (STATE.lock) {
            STATE.lastScanOk = true;
            if (STATE.indexReady) {
                boolean changed = reconcileFilesLocked(list, seen);
                needHashDrain = offerHashesLocked(list);
                if (changed) {
                    publishAndPersistLocked();
                }
            }
        }
        if (needHashDrain) {
            requestHashDrain();
        }
    }

    /** 目录不可读 / 不存在：保持索引表与哈希队列原样（只记本次扫描失败）。 */
    private static void markScanFailed() {
        synchronized (STATE.lock) {
            STATE.lastScanOk = false;
        }
    }

    /**
     * 成功列目录后的对账：登记 / 更新全部文件身份；剪掉已消失文件及其所有服务器关系。
     * 只在 STATE.lock 内、且索引已就绪时调用。
     */
    private static boolean reconcileFilesLocked(List<LocalFile> list, Set<String> seen) {
        boolean changed = false;
        for (LocalFile file : list) {
            String name = file.name();
            if (!LocalAudioIndex.isValidName(name)) {
                continue;
            }
            if (STATE.workingIndex.observeFile(name, file.sizeBytes(), file.modifiedMs())) {
                changed = true;
            }
        }
        // 只有成功列目录才剪枝：不在这次 seen 里的身份与关系一起摘掉
        List<String> existing = new ArrayList<String>(STATE.workingIndex.files().keySet());
        for (String name : existing) {
            if (!seen.contains(name)) {
                if (STATE.workingIndex.removeFile(name)) {
                    changed = true;
                }
                STATE.hashQueue.remove(name);
            }
        }
        return changed;
    }

    /** 为当前所有合格文件登记预哈希（已有 sha1 / 不合条件 / 冷却未到的由队列判定跳过）。 */
    private static boolean offerHashesLocked(List<LocalFile> list) {
        boolean needDrain = false;
        long now = nowMs();
        for (LocalFile file : list) {
            String name = file.name();
            LocalAudioIndex.Identity identity = STATE.workingIndex.identity(name);
            if (identity == null) {
                continue;
            }
            if (STATE.hashQueue.offer(name, identity.sizeBytes(), identity.modifiedMs(),
                identity.sha1(), now)) {
                needDrain = true;
            }
        }
        return needDrain;
    }

    private static void publishAndPersistLocked() {
        STATE.indexSnapshot = STATE.workingIndex.copy();
        LocalIndexStore store = STATE.indexStore;
        if (store != null) {
            store.requestWrite(STATE.workingIndex);
        }
    }

    // ------------------------------------------------------------------ 索引加载与预哈希

    private static void attachIndexFile(File indexFile, LocalIndexStore.Clock storeClock,
                                        LocalIndexStore.WriteEntry writer,
                                        LocalIndexStore.Scheduler scheduler) {
        synchronized (STATE.lock) {
            LocalIndexStore old = STATE.indexStore;
            if (old != null) {
                old.shutdown();
            }
            STATE.indexStore = null;
            STATE.indexReady = false;
            final long generation = ++STATE.indexGeneration;
            STATE.workingIndex = new LocalAudioIndex();
            STATE.indexSnapshot = new LocalAudioIndex();
            STATE.hashQueue.clear();
            if (indexFile == null) {
                return;
            }
            LocalIndexStore.LoadListener listener = new LocalIndexStore.LoadListener() {
                @Override
                public void onLoaded(LocalIndexStore loadedStore) {
                    onIndexLoaded(loadedStore, generation);
                }
            };
            LocalIndexStore created;
            if (storeClock != null) {
                LocalIndexStore.WriteEntry entry = writer != null ? writer
                    : LocalIndexStore.ATOMIC_WRITE;
                created = new LocalIndexStore(indexFile, storeClock, entry, scheduler, listener);
            } else {
                created = new LocalIndexStore(indexFile, listener);
            }
            // 保持持锁到构造返回：若读盘线程立刻完成并回调，回调会等本锁并按 generation 匹配
            STATE.indexStore = created;
        }
    }

    /** 存储层首次读盘完成：接管 loaded 快照，按当前目录结果对账并开始预哈希。 */
    private static void onIndexLoaded(LocalIndexStore loadedStore, long generation) {
        boolean needHashDrain = false;
        synchronized (STATE.lock) {
            if (generation != STATE.indexGeneration) {
                return;
            }
            STATE.indexStore = loadedStore;
            STATE.workingIndex = loadedStore.snapshot();
            boolean changed = false;
            if (STATE.activeScope != null && STATE.workingIndex.touchScope(STATE.activeScope)) {
                changed = true;
            }
            // 若读盘期间已经成功扫过目录：用那份结果对账（复用同三元组 sha1、剪掉消失文件）
            if (STATE.lastScanOk) {
                List<LocalFile> list = STATE.entries;
                Set<String> seen = new HashSet<String>();
                for (LocalFile file : list) {
                    seen.add(file.name());
                }
                if (reconcileFilesLocked(list, seen)) {
                    changed = true;
                }
                needHashDrain = offerHashesLocked(list);
            }
            STATE.indexReady = true;
            // 无论有没有变化都要把加载好的快照发布给主线程查询
            STATE.indexSnapshot = STATE.workingIndex.copy();
            if (changed) {
                LocalIndexStore store = STATE.indexStore;
                if (store != null) {
                    store.requestWrite(STATE.workingIndex);
                }
            }
        }
        if (needHashDrain) {
            requestHashDrain();
        }
    }

    private static void requestHashDrain() {
        if (!STATE.hashRunning.compareAndSet(false, true)) {
            return;
        }
        final long generation;
        synchronized (STATE.lock) {
            generation = STATE.indexGeneration;
        }
        try {
            ClientThreads.execute(HASHER, new Runnable() {
                @Override
                public void run() {
                    try {
                        drainHashes(generation);
                    } finally {
                        afterHashDrain();
                    }
                }
            });
        } catch (RuntimeException e) {
            STATE.hashRunning.set(false);
            Log.warn("local index hash schedule failed", e);
        }
    }

    /** 按名字序逐个预哈希，直到当前可跑队列为空或索引文件换代。只在哈希线程执行。 */
    private static void drainHashes(long generation) {
        while (true) {
            String name;
            synchronized (STATE.lock) {
                if (generation != STATE.indexGeneration) {
                    return;
                }
                name = STATE.hashQueue.poll(nowMs());
            }
            if (name == null) {
                return;
            }
            hashOne(name, generation);
        }
    }

    /**
     * 算一份文件的 sha1：哈希前后各复核一次 (size, mtimeMs)，与索引身份一致且稳定才回写；
     * 不一致 / 读失败 / 文件消失都留空并冷却至少 1000ms。
     */
    private static void hashOne(String name, long generation) {
        File directory;
        long expectedSize;
        long expectedMtime;
        synchronized (STATE.lock) {
            if (generation != STATE.indexGeneration || !STATE.indexReady) {
                if (generation == STATE.indexGeneration) {
                    STATE.hashQueue.complete(name);
                }
                return;
            }
            LocalAudioIndex.Identity identity = STATE.workingIndex.identity(name);
            if (identity == null || identity.sha1() != null
                || !LocalIndexHashQueue.shouldPrehash(name, identity.sizeBytes())) {
                STATE.hashQueue.complete(name);
                return;
            }
            expectedSize = identity.sizeBytes();
            expectedMtime = identity.modifiedMs();
            directory = STATE.dir;
        }
        if (directory == null || !directory.isDirectory()) {
            failHash(name, expectedSize, expectedMtime, generation);
            return;
        }
        File file = new File(directory, name);
        if (!file.isFile()) {
            failHash(name, expectedSize, expectedMtime, generation);
            return;
        }
        long beforeSize = file.length();
        long beforeMtime = normalizeMtime(file.lastModified());
        if (beforeSize != expectedSize || beforeMtime != expectedMtime
            || !LocalIndexHashQueue.shouldPrehash(name, beforeSize)) {
            failHash(name, expectedSize, expectedMtime, generation);
            return;
        }
        TrackId sha1;
        try {
            HashReader reader = STATE.hashReader;
            sha1 = reader.sha1Of(file);
        } catch (IOException e) {
            Log.debug("local index hash read failed name=" + name + " error=" + e.getMessage());
            failHash(name, beforeSize, beforeMtime, generation);
            return;
        } catch (RuntimeException e) {
            Log.debug("local index hash read failed name=" + name + " error=" + e.getMessage());
            failHash(name, beforeSize, beforeMtime, generation);
            return;
        }
        if (sha1 == null || !file.isFile()) {
            failHash(name, beforeSize, beforeMtime, generation);
            return;
        }
        long afterSize = file.length();
        long afterMtime = normalizeMtime(file.lastModified());
        if (afterSize != beforeSize || afterMtime != beforeMtime) {
            failHash(name, beforeSize, beforeMtime, generation);
            return;
        }
        synchronized (STATE.lock) {
            if (generation != STATE.indexGeneration) {
                return;
            }
            LocalAudioIndex.Identity current = STATE.workingIndex.identity(name);
            if (current == null || current.sha1() != null
                || !LocalIndexHashQueue.shouldPrehash(name, current.sizeBytes())) {
                STATE.hashQueue.complete(name);
                return;
            }
            if (current.sizeBytes() != beforeSize || current.modifiedMs() != beforeMtime) {
                // 哈希期间目录扫描把身份换了：结果属于旧内容，留空并冷却重排
                STATE.hashQueue.defer(name, nowMs());
                return;
            }
            boolean changed = STATE.workingIndex.applyHash(name, beforeSize, beforeMtime, sha1);
            STATE.hashQueue.complete(name);
            if (changed) {
                publishAndPersistLocked();
            }
        }
    }

    private static void failHash(String name, long sizeBytes, long modifiedMs, long generation) {
        synchronized (STATE.lock) {
            if (generation != STATE.indexGeneration) {
                return;
            }
            LocalAudioIndex.Identity current = STATE.workingIndex.identity(name);
            if (current == null) {
                // 身份已被成功扫描剪掉：不再为已经消失的文件留重试
                STATE.hashQueue.complete(name);
                return;
            }
            if (current.sha1() != null
                || !LocalIndexHashQueue.shouldPrehash(name, current.sizeBytes())) {
                STATE.hashQueue.complete(name);
                return;
            }
            STATE.hashQueue.defer(name, nowMs());
        }
    }

    /** 一轮哈希任务收尾：若期间又进队 / 仍有冷却，补排下一次（不在锁内提交任务）。 */
    private static void afterHashDrain() {
        boolean more = false;
        long wakeDelay = -1L;
        synchronized (STATE.lock) {
            STATE.hashRunning.set(false);
            long now = nowMs();
            STATE.hashQueue.releaseDue(now);
            if (STATE.hashQueue.hasPending()) {
                more = true;
            } else {
                long next = STATE.hashQueue.nextDeferredAtMs();
                if (next != Long.MAX_VALUE) {
                    wakeDelay = Math.max(0L, next - now);
                }
            }
        }
        if (more) {
            requestHashDrain();
        } else if (wakeDelay >= 0L) {
            scheduleHashWake(wakeDelay);
        }
    }

    private static void scheduleHashWake(long delayMs) {
        if (!STATE.hashWake.compareAndSet(false, true)) {
            return;
        }
        Runnable wake = new Runnable() {
            @Override
            public void run() {
                STATE.hashWake.set(false);
                requestHashDrain();
            }
        };
        try {
            WakeScheduler scheduler = STATE.wakeScheduler;
            if (scheduler != null) {
                scheduler.schedule(wake, Math.max(0L, delayMs));
            } else {
                HASHER.schedule(wake, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
            }
        } catch (RuntimeException e) {
            STATE.hashWake.set(false);
            Log.warn("local index hash wake schedule failed", e);
        }
    }

    private static long normalizeMtime(long modifiedMs) {
        return modifiedMs < 0L ? 0L : modifiedMs;
    }

    private static long nowMs() {
        return STATE.clock.nowMs();
    }

    /**
     * 拒收区：**不读页头**（这一页只画名字与体积，不播也不传），按被拒时间从新到旧。
     *
     * <p>不判编码还有一个原因：{@code rejected/} 里的名字可能和投放口里某一首同名（原件被挪走、
     * 玩家又放了一份改好的），按名字缓存编码就会把这一格染上错的「· Opus」。所以这里一律
     * {@link Codec#UNKNOWN}。
     */
    private static void scanReject() {
        File directory = STATE.rejectDir;
        if (directory == null || !directory.isDirectory()) {
            STATE.rejected = Collections.emptyList();
            return;
        }
        File[] files = directory.listFiles();
        if (files == null) {
            STATE.rejected = Collections.emptyList();
            return;
        }
        List<LocalFile> list = new ArrayList<LocalFile>(files.length);
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            list.add(new LocalFile(file, file.getName(), file.length(), file.lastModified(),
                Codec.UNKNOWN));
        }
        Collections.sort(list, new Comparator<LocalFile>() {
            @Override
            public int compare(LocalFile left, LocalFile right) {
                // 新的在上；同一毫秒（一次挪进来好几个）按名字，免得顺序每次扫都不一样
                int byTime = Long.compare(right.modifiedMs(), left.modifiedMs());
                return byTime != 0 ? byTime : left.name().compareTo(right.name());
            }
        });
        STATE.rejected = Collections.unmodifiableList(list);
    }

    private static Codec codecOf(File file, String name, long size, long modified) {
        CodecInfo cached = STATE.codecs.get(name);
        if (cached != null && cached.size == size && cached.modified == modified) {
            return cached.codec;
        }
        // 这里只是**查编码**（本地索引给界面分类用），不是准入判定；准入走 logic/AdmissionRules
        Codec detected = OggCodec.detect(file);
        STATE.codecs.put(name, new CodecInfo(size, modified, detected));
        return detected;
    }

    /** 页头判定的一条缓存记录。 */
    private static final class CodecInfo {
        final long size;
        final long modified;
        final Codec codec;

        CodecInfo(long size, long modified, Codec codec) {
            this.size = size;
            this.modified = modified;
            this.codec = codec;
        }
    }

    // ------------------------------------------------------------------ 单测钩子（包内可见）

    static void setIndexFileForTest(File indexFile, LocalIndexStore.Clock storeClock,
                                    LocalIndexStore.WriteEntry writer,
                                    LocalIndexStore.Scheduler scheduler) {
        attachIndexFile(indexFile, storeClock, writer, scheduler);
    }

    static void setClockForTest(LocalIndexStore.Clock testClock) {
        STATE.clock = testClock == null ? SYSTEM_CLOCK : testClock;
    }

    static void setHashReaderForTest(HashReader reader) {
        STATE.hashReader = reader == null ? DEFAULT_HASH_READER : reader;
    }

    static void setWakeSchedulerForTest(WakeScheduler scheduler) {
        STATE.wakeScheduler = scheduler;
    }

    static void resetForTest() {
        synchronized (STATE.lock) {
            LocalIndexStore old = STATE.indexStore;
            if (old != null) {
                old.shutdown();
            }
            STATE.indexStore = null;
            STATE.indexGeneration++;
            STATE.workingIndex = new LocalAudioIndex();
            STATE.indexSnapshot = new LocalAudioIndex();
            STATE.indexReady = false;
            STATE.activeScope = null;
            STATE.lastScanOk = false;
            STATE.hashQueue.clear();
        }
        STATE.dir = null;
        STATE.rejectDir = null;
        STATE.entries = Collections.emptyList();
        STATE.rejected = Collections.emptyList();
        STATE.codecs.clear();
        STATE.lastRequestMs = -MIN_INTERVAL_MS - 1L;
        STATE.queued.set(false);
        STATE.hashRunning.set(false);
        STATE.hashWake.set(false);
        STATE.clock = SYSTEM_CLOCK;
        STATE.hashReader = DEFAULT_HASH_READER;
        STATE.wakeScheduler = null;
    }
}
