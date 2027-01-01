package com.ginka.explainstone.server;

import java.io.File;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import com.ginka.explainstone.media.CatalogScan;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

/**
 * U50 批次 2：**周期扫描与手动重扫的状态机**（决策 DK，住在 {@code server/}）。
 *
 * <p>从 {@link CatalogStore} 拆出（§4.14.7）：投放口指纹比对、后台扫描提交与结果代次校验、
 * 手动重扫回调排队、投放口治理重排、同步重扫、store/ 名单列举与放错目录提示。
 *
 * <p>扫描状态字段（线程池 / 在途标志 / 代次 / 结果队列 / 待重扫回调 / 指纹 / 日志去重与文件数计数）
 * 自批次 6 起住在本类（包级可见，同包测试可直接断言）；锁仍是 {@code CatalogStore.class}，但按决策 DN
 * 只包内存小块，读盘与长 IO 在锁外；对外入口在 {@code CatalogStore} 保留原签名（门面不整体加锁），
 * 这里只做转发后的实现。
 *
 * <p>拆分只改结构不改行为：日志关键字、代次作废、回调只交付一次与审计口径不变。
 */
final class CatalogScanner {

    private CatalogScanner() {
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
    static final ExecutorService SCAN_EXECUTOR = Threads.singleLow("explainstone-scan");

    /** 是否有一次后台扫描在途（同一时间最多一个，避免扫描节拍比扫描本身还密时堆积）。 */
    static boolean scanInFlight;

    /**
     * 扫描请求代次：每次提交后台扫描 / 每次同步扫描 / reset 都递增。后台结果回来时代次对不上
     * 直接丢弃——同步 `refreshIfChanged` / `rescanNow` 刚跑完一轮时，更早提交的后台结果已过时；
     * {@link CatalogPersistence#reset()} 换存档时旧存档在途的任务也必须作废。
     */
    static int scanSeq;

    /** 后台扫描交回的结果队列（后台只放，主线程取）。 */
    static final Queue<ScanResult> SCAN_RESULTS = new ConcurrentLinkedQueue<ScanResult>();

    /** 等待轮到手动重扫的回调（B5：/es rescan 与全局同步不再在 tick 线程做全目录扫描）。 */
    static final ArrayDeque<Consumer<CatalogStore.RescanResult>> PENDING_RESCANS =
        new ArrayDeque<Consumer<CatalogStore.RescanResult>>();

    /** 上一次扫描的指纹；{@link Long#MIN_VALUE} = 还没扫过。 */
    static long lastFingerprint = Long.MIN_VALUE;

    /**
     * 上一次打过的"被忽略文件"清单。只在**发生变化**时打日志：目录里有几个常驻的 `.txt`
     * 不该每个扫描节拍刷一行，但"刚丢了首 `.mp3` 进来"必须立刻看得见。
     */
    static String lastSkippedLog;

    /** 上一次报过的"放错目录"的文件集合（变了才打）。 */
    static String lastStrayLog;

    /** 重扫次数，用来决定多久跑一次"实体审计"（启动时另有一次）。 */
    static int scanCount;

    /**
     * 实体审计的间隔（次重扫）。默认专用服 5 × 2 秒 = 10 秒、单人 5 × 1 秒 = 5 秒（随扫描间隔按比例变长）：`store/` 里少了一份，
     * 一两轮扫描内就下架，又不至于每 tick 都去遍历目录。判"在不在"只看一次 `list()` 的名字集合，不逐条 stat。
     */
    static final int AUDIT_EVERY_SCANS = 5;

    /**
     * 最近一次扫描看到的文件数，只给 {@link CatalogStore#rescanNow()} 回话用。
     *
     * <p>审计那四个计数已经跟着 {@link EntityAuditor} 走了（`lastMissing()` 一族）：
     * 审计是每 10 秒自动跑的，手动重扫只是"现在立刻再跑一次"；两个入口读同一组字段，
     * 日志里的 `catalog audit …` 与命令回话才不会出现两套口径。
     */
    static int lastScanFiles;
    /** 一次后台扫描的结果：扫描快照 + `store/` 名字集合与放错文件的信息。 */
    static final class ScanResult {
        final int epoch;
        final int seq;
        /** 提交这次扫描时的 `store/` 名册版本：应用时变了就不拿旧名字集合下审计结论（G.8 A1）。 */
        final int storeRoster;
        /** {@code null} = 后台扫描本身失败（已经记过日志），主线程只负责清在途标记。 */
        final CatalogScan.Listing listing;
        final StoreView store;
        /** 手动重扫的回调（非空 = 这一次扫描是 /es rescan 或全局同步发起的）。 */
        final Consumer<CatalogStore.RescanResult> rescanCallback;

        ScanResult(int epoch, int seq, int storeRoster, CatalogScan.Listing listing, StoreView store,
                   Consumer<CatalogStore.RescanResult> rescanCallback) {
            this.epoch = epoch;
            this.seq = seq;
            this.storeRoster = storeRoster;
            this.listing = listing;
            this.store = store;
            this.rescanCallback = rescanCallback;
        }
    }

    /** `store/` 一次名字列举的结果（同时给实体审计与"放错目录"日志用）。 */
    static final class StoreView {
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
     * 扫一次投放口，把"新出现或内容变了"的名字排进哈希队列（**同步**，在当前线程做完 IO）。
     *
     * <p>只给首次登录的 {@link #ensureScanned()}、手动 {@link #rescanNow()} 与单测用；周期节拍
     * 走 {@link #requestRefreshAsync()}（在后台线程扫、{@link #applyScanned()} 回主线程应用），
     * 不在 tick 线程上列目录。同步扫描会作废更早提交的后台结果。
     *
     * <p>这里**不做哈希**——哈希在 {@link CatalogStore#pumpHashQueue(boolean)} 里按 tick 摊开。
     *
     * @return true = 有新的待处理项
     */
    static boolean refreshIfChanged() {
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
    static boolean requestRefreshAsync() {
        synchronized (CatalogStore.class) {
            if (scanInFlight) {
                return false;
            }
        }
        CatalogStore.bootstrap();
        if (!CatalogPersistence.isTrustedForScan()) {
            return false;
        }
        synchronized (CatalogStore.class) {
            if (scanInFlight) {
                return false;
            }
            return submitScanLocked(null);
        }
    }

    /**
     * 异步手动重扫（B5）：{@code /es server rescan} 与集成服的「全局同步」都改走这里。
     * 重 IO（列目录 / 读属性 / 查 store/）在后台线程，主线程只在 {@link #applyScanned()} 里
     * 应用结果并回调；回调在主线程执行，结果口径与同步 {@link #rescanNow()} 相同。
     */
    static void rescanAsync(final Consumer<CatalogStore.RescanResult> callback) {
        if (callback == null) {
            return;
        }
        CatalogStore.RescanResult immediate = null;
        // bootstrap 读盘不持类锁（决策 DN）：先读完再进锁内改内存状态
        CatalogStore.bootstrap();
        synchronized (CatalogStore.class) {
            if (!CatalogPersistence.isTrustedForScan()) {
                immediate = new CatalogStore.RescanResult(false, CatalogPersistence.isIndexMissingRead(), 0, 0, 0, 0, 0, 0);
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
        Consumer<CatalogStore.RescanResult> callback = PENDING_RESCANS.removeFirst();
        lastFingerprint = Long.MIN_VALUE;
        if (!submitScanLocked(callback)) {
            PENDING_RESCANS.addFirst(callback);
        }
    }

    /** 提交一次后台扫描（调用方持有类锁且已确认可信 / 不在途）。 */
    private static boolean submitScanLocked(final Consumer<CatalogStore.RescanResult> rescanCallback) {
        final int epoch = ServerSessionEpoch.current();
        final int seq = ++scanSeq;
        final int roster = StoreFiles.rosterVersion();
        final File music = CatalogStore.musicDir();
        final File store = CatalogStore.audioDir();
        final long singleFileLimit = CatalogAdmission.singleFileLimit();
        scanInFlight = true;
        try {
            CatalogStore.dispatch(SCAN_EXECUTOR, new Runnable() {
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
            boolean trusted = CatalogPersistence.isTrustedForScan();
            if (result.listing == null || !trusted) {
                deliverRescan(result, new CatalogStore.RescanResult(false,
                    CatalogPersistence.isIndexMissingRead(), 0, 0, 0, 0, 0, 0));
                continue;
            }
            CatalogStore.RescanResult outcome = null;
            boolean requeued = false;
            boolean applied = false;
            boolean refresh = false;
            boolean stale = false;
            boolean manual = result.rescanCallback != null;
            try {
                if (runDropGovernance(result.listing)) {
                    synchronized (CatalogStore.class) {
                        if (result.rescanCallback != null) {
                            PENDING_RESCANS.addFirst(result.rescanCallback);
                            submitPendingRescanLocked();
                            requeued = true;
                        } else {
                            // 治理动过文件：当前调用里立刻重排下一轮扫描，不等下一个最长 300 秒的节拍（G.8 A3）
                            refresh = true;
                        }
                    }
                    if (refresh) {
                        requestRefreshAsync();
                    }
                    continue;
                }
                synchronized (CatalogStore.class) {
                    if (!ServerSessionEpoch.isCurrent(result.epoch) || result.seq != scanSeq) {
                        stale = true;
                    } else if (!CatalogPersistence.isTrustedForScan()) {
                        if (result.rescanCallback != null) {
                            outcome = new CatalogStore.RescanResult(false,
                                CatalogPersistence.isIndexMissingRead(), 0, 0, 0, 0, 0, 0);
                        }
                    } else if (manual && result.storeRoster != StoreFiles.rosterVersion()) {
                        // store/ 名册在扫描期间变了：旧名字集合不下审计结论，重扫一轮再回话
                        PENDING_RESCANS.addFirst(result.rescanCallback);
                        submitPendingRescanLocked();
                        requeued = true;
                    } else {
                        applied = true;
                    }
                }
                if (stale) {
                    continue;
                }
                if (applied) {
                    applyAsyncScanLocked(result, manual);
                    if (manual) {
                        synchronized (CatalogStore.class) {
                            outcome = buildRescanResultLocked();
                        }
                    }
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
                    outcome = new CatalogStore.RescanResult(false, false, 0, 0, 0, 0, 0, 0);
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
    private static void deliverRescan(ScanResult result, CatalogStore.RescanResult value) {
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
    private static ScanResult takeValidScan() {
        synchronized (CatalogStore.class) {
            ScanResult result;
            while ((result = SCAN_RESULTS.poll()) != null) {
                if (!ServerSessionEpoch.isCurrent(result.epoch) || result.seq != scanSeq) {
                    // reset / 同步扫描已经让这次结果过时
                    continue;
                }
                scanInFlight = false;
                return result;
            }
            return null;
        }
    }

    /** 投放口治理（锁外，文件操作）：命中返回 true，调用方按原规则重排一轮扫描。 */
    private static boolean runDropGovernance(CatalogScan.Listing listing) {
        long singleFileLimit = CatalogAdmission.singleFileLimit();
        if (DropStore.rejectInvalid(listing.files(), singleFileLimit, ServerSettings.formats()) > 0) {
            return true;
        }
        return DropStore.enforceLimit(listing.files(), ServerSettings.bytes()).files > 0;
    }

    /**
     * 应用一次后台扫描结果（已确认代次与可信状态）：内存更新、实体审计、排队三段分开。
     *
     * <p>类锁只包住内存读写的小段；实体审计（stat / 删孤儿 / 补拷贝受理）与磁盘 IO
     * 放在锁外执行（决策 DN）。
     */
    private static void applyAsyncScanLocked(ScanResult result, boolean manual) {
        CatalogScan.Listing listing = result.listing;
        CatalogScan.Snapshot snapshot = listing.snapshot();
        boolean audit = false;
        synchronized (CatalogStore.class) {
            lastScanFiles = snapshot.entries().size();
            logSkipped(snapshot.skipped());
            applyStoreView(result.store);
            scanCount++;
            if (manual) {
                audit = true;
            } else if (scanCount % AUDIT_EVERY_SCANS == 0) {
                if (result.storeRoster == StoreFiles.rosterVersion()) {
                    audit = true;
                } else {
                    // 提交扫描之后 store/ 名册又变了（刚认领 / 刚收完上传）：这份旧名字集合会漏掉新实体，
                    // 拿它下审计结论会把刚收进来的歌误下架；这一轮不下结论，等下一次审计
                    Log.debug("catalog audit skipped: store roster changed since scan");
                }
            }
        }
        if (audit) {
            CatalogRegistry.auditEntities(listing, result.store);
        }
        synchronized (CatalogStore.class) {
            enqueueChanges(snapshot);
        }
    }

    /** 手动重扫完成后的回话数字（与同步 {@link #rescanNow()} 同一组字段）。 */
    private static CatalogStore.RescanResult buildRescanResultLocked() {
        Log.info("catalog rescan files=" + lastScanFiles + " queued=" + CatalogStore.HASH.pendingSize()
            + " missing=" + EntityAuditor.lastMissing() + " restored=" + EntityAuditor.lastRestored()
            + " dropped=" + EntityAuditor.lastDropped() + " deferred=" + EntityAuditor.lastDeferred());
        return new CatalogStore.RescanResult(true, false, lastScanFiles, CatalogStore.HASH.pendingSize(),
            EntityAuditor.lastMissing(), EntityAuditor.lastRestored(),
            EntityAuditor.lastDropped(), EntityAuditor.lastDeferred());
    }

    /**
     * 保证"索引读过 + 目录至少扫过一次"。
     *
     * <p>用途：第一次有人要列表/要文件时，不必等 {@link CatalogTicker} 的扫描节拍（默认 1–2 秒，间隔见 `settings.json`）。
     * **注意它不负责算哈希**——哈希要按 tick 摊（决策 AG），所以刚扫描完的那一瞬间列表可能还短，
     * 几秒后才补齐；这是有意的，不要为了"立刻完整"把哈希塞进这条路。
     */
    static void ensureScanned() {
        CatalogStore.bootstrap();
        boolean need;
        synchronized (CatalogStore.class) {
            need = lastFingerprint == Long.MIN_VALUE;
        }
        if (need) {
            refreshIfChanged();
        }
    }

    /**
     * 首次登录时保证"索引读过 + 扫描已提交"（B5）：只提交后台扫描，不在 tick 线程列目录。
     * 同步 {@link #ensureScanned()} 保留给单测与需要立即可见结果的路径。
     *
     * @return true = 真的提交了一轮后台扫描
     */
    static boolean requestEnsureScannedAsync() {
        CatalogStore.bootstrap();
        synchronized (CatalogStore.class) {
            if (lastFingerprint != Long.MIN_VALUE) {
                return false;
            }
        }
        return requestRefreshAsync();
    }

    /**
     * 读线程（{@code explainstone-audio-read}）专用：同 {@link #requestEnsureScannedAsync()}，
     * 但**不触发 {@code bootstrap()} / 读盘**（AUD-S1-5）。基线尚未可信时直接返回 false，
     * 由主线程的启动 / 扫描节拍负责读盘与首扫。
     */
    static boolean requestEnsureScannedAsyncForReader() {
        if (!CatalogPersistence.isBaselineTrusted()) {
            return false;
        }
        synchronized (CatalogStore.class) {
            if (lastFingerprint != Long.MIN_VALUE) {
                return false;
            }
            if (scanInFlight || !CatalogPersistence.isTrustedForScan()) {
                return false;
            }
            return submitScanLocked(null);
        }
    }

    /**
     * 扫描本体。
     *
     * @param periodicAudit 到点要不要顺手做实体审计（自动节拍为 true；手动重扫为 false——
     *                      那边紧接着会自己做一次，避免一次命令跑两轮审计、把"补/摘"算两遍）
     */
    private static boolean scanOnce(boolean periodicAudit) {
        CatalogStore.bootstrap();
        if (!CatalogStore.isTrustedForScan()) {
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
        long singleFileLimit = CatalogAdmission.singleFileLimit();
        // **一次列目录 + 每文件一次属性读取**：扫描与治理共用这份结果，不再各 list 一遍
        CatalogScan.Listing listing = CatalogScan.inspect(CatalogStore.musicDir(), singleFileLimit);
        // 投放口容量与格式治理放在扫描之前（U3/U4）：格式不在 `settings.json` 的 `dropFormats`
        // 里的、超单文件上限的都先挪进 rejected/，超总量的按加入时间挤掉最老的。
        // 治理真动了文件就重列一次，让快照看到挪完 / 删完的目录。
        if (listing.readable()) {
            if (DropStore.rejectInvalid(listing.files(), singleFileLimit, ServerSettings.formats()) > 0) {
                listing = CatalogScan.inspect(CatalogStore.musicDir(), singleFileLimit);
            }
            if (DropStore.enforceLimit(listing.files(), ServerSettings.bytes()).files > 0) {
                listing = CatalogScan.inspect(CatalogStore.musicDir(), singleFileLimit);
            }
        }
        CatalogScan.Snapshot snapshot = listing.snapshot();
        lastScanFiles = snapshot.entries().size();
        // **先记"被忽略的文件"，再判指纹**：不合格的文件不进指纹，若放在 early return 之后，
        // 往目录里丢一个 .mp3 会完全静默（"补歌不生效"最常见的一类）。
        logSkipped(snapshot.skipped());
        StoreView store = inspectStore(CatalogStore.audioDir());
        applyStoreView(store);
        // 实体审计也要能周期性跑：管理员在服务端运行中删掉 store/ 里的文件时，
        // 只靠启动那次审计就得等到重启才摘掉死条目。
        if (++scanCount % AUDIT_EVERY_SCANS == 0 && periodicAudit) {
            CatalogRegistry.auditEntities(listing, store);
        }
        // 拒收区（rejected/）也要有上限：它只会在"有文件被拒收"时变大，所以平时不用扫；
        // 这里按自己的节拍（5 分钟）看一次，顺带兜住"管理员自己往里面塞东西"
        DropStore.maybeEnforceRejectLimit();
        return enqueueChanges(snapshot);
    }

    /** 同步 / 异步两条扫描路径共用的后半段：指纹变了才把新名字 / 变过的名字排进哈希队列。 */
    private static boolean enqueueChanges(CatalogScan.Snapshot snapshot) {
        synchronized (CatalogStore.class) {
            if (snapshot.fingerprint == lastFingerprint) {
                return false;
            }
            lastFingerprint = snapshot.fingerprint;
            boolean queued = false;
            for (CatalogScan.Entry entry : snapshot.entries()) {
                if (CatalogStore.HASH.isQueuedOrRunning(entry.name)) {
                    continue;
                }
                TrackId known = IndexLedger.IDS.get(entry.name);
                if (known != null && isUnchanged(entry.name, known, entry)) {
                    continue;
                }
                // 新名字，或同名文件被换过（大小/mtime 变了）-> 需要（重新）算 id
                CatalogStore.HASH.enqueue(entry.name);
                queued = true;
            }
            if (queued) {
                Log.debug("catalog scan files=" + snapshot.entries().size()
                    + " queued=" + CatalogStore.HASH.pendingSize() + " dir=" + CatalogStore.musicDir().getAbsolutePath());
            }
            return queued;
        }
    }

    /** 让在途的后台扫描结果作废：同步扫描开始，或换存档 / 停服。 */
    private static void invalidateBackgroundScan() {
        synchronized (CatalogStore.class) {
            scanSeq++;
            scanInFlight = false;
        }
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
    static CatalogStore.RescanResult rescanNow() {
        CatalogStore.bootstrap();
        if (!CatalogStore.isTrustedForScan()) {
            // 基线读不出来时"重扫"是危险的：内存里是空表，扫完再落盘就把真实索引盖掉了。
            // 索引文件丢了（indexMissing）与读盘失败分开报：前者要管理员拍板，后者等 5 秒重试
            return new CatalogStore.RescanResult(false, CatalogStore.isIndexMissingRead(), 0, 0, 0, 0, 0, 0);
        }
        // 指纹作废：否则目录没变时 refreshIfChanged 会在"指纹相同"那里直接返回，
        // 而"目录没变"正是自动扫描早就知道的事——手动命令的意义是**现在再确认一次**
        lastFingerprint = Long.MIN_VALUE;
        scanOnce(false);
        // 审计不必等 10 秒那一拍：命令的语义就是"store/ 也现在看"
        CatalogRegistry.auditEntities();
        Log.info("catalog rescan files=" + lastScanFiles + " queued=" + CatalogStore.HASH.pendingSize()
            + " missing=" + EntityAuditor.lastMissing() + " restored=" + EntityAuditor.lastRestored()
            + " dropped=" + EntityAuditor.lastDropped() + " deferred=" + EntityAuditor.lastDeferred());
        return new CatalogStore.RescanResult(true, false, lastScanFiles, CatalogStore.HASH.pendingSize(), EntityAuditor.lastMissing(),
            EntityAuditor.lastRestored(), EntityAuditor.lastDropped(), EntityAuditor.lastDeferred());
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
    static StoreView inspectStore(File store) {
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
                || CatalogAdmission.isEntityName(name)) {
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
    static void applyStoreView(StoreView view) {
        String text = view.strayCount + ":" + view.strayFound;
        if (text.equals(lastStrayLog)) {
            return;
        }
        lastStrayLog = text;
        if (view.strayCount == 0) {
            return;
        }
        Log.warn("catalog warn stray-ogg count=" + view.strayCount + " files=" + view.strayFound
            + " hint=move them into " + CatalogStore.musicDir().getAbsolutePath()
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
            + " names=" + joined + " dir=" + CatalogStore.musicDir().getAbsolutePath());
    }

    /** 重置周期扫描状态机：代次由会话重置入口统一推进，这里清结果队列与在途标志。 */
    static void resetScanState() {
        synchronized (CatalogStore.class) {
            scanSeq++;
            scanInFlight = false;
            SCAN_RESULTS.clear();
            PENDING_RESCANS.clear();
        }
    }
}
