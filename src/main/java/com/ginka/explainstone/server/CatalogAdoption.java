package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.AdoptRules;
import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.OggDuration;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.TrackOwner;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

/**
 * 服务端目录的认领状态机（U50 批次 4，决策 DK）：把 `store/` 实体认领回曲库
 * （{@code /es server adopt}）与把本机 `cache/` 收进曲库（{@code /es adoptcache}）。
 *
 * <p>后台 IO（列目录、判合规、读页头 / 页尾时长、删不合规实体、复制实体）走
 * {@code explainstone-adopt} 单线程；主线程只在 {@link #applyAdoptions()} 里登记内存与删缓存，
 * 回调在类锁外执行。对外入口与公共结果类型仍在 {@code CatalogStore} 上（原签名转发，类锁不变）。
 */
final class CatalogAdoption {

    private CatalogAdoption() {
    }

    /** 认领的后台线程（列目录、判合规、读页头、删不合规、改名、解析时长、复制实体）。 */
    static final ExecutorService ADOPT_EXECUTOR = Threads.singleLow("explainstone-adopt");

    static boolean storeAdoptRunning;
    static boolean cacheAdoptRunning;
    static long storeAdoptJob;
    static long cacheAdoptJobSeq;
    static CacheAdoptJob activeCacheJob;
    static final Queue<StoreDone> STORE_ADOPT_DONE =
        new ConcurrentLinkedQueue<StoreDone>();
    static final Queue<CacheScanDone> CACHE_SCAN_DONE =
        new ConcurrentLinkedQueue<CacheScanDone>();
    static final Queue<CacheCopyDone> CACHE_COPY_DONE =
        new ConcurrentLinkedQueue<CacheCopyDone>();

    /** 认领时的页头探测默认实现；注入口的类型与门面在 {@link CatalogStore}。 */
    private static final CatalogStore.AdmissionProbe REAL_ADMISSION_PROBE = new CatalogStore.AdmissionProbe() {
        @Override
        public OggCodec.Head probe(File file) {
            return OggCodec.probe(file);
        }
    };

    static volatile CatalogStore.AdmissionProbe admissionProbe = REAL_ADMISSION_PROBE;

    static void setAdmissionProbeForTest(CatalogStore.AdmissionProbe probe) {
        admissionProbe = probe == null ? REAL_ADMISSION_PROBE : probe;
    }

    // ── 认领流水线的公共骨架（store 认领与收缓存共用；差异分支留在各自路径） ──

    /**
     * 列出目录里的名字并按文件名排序；目录不在 / 读不出名单返回 {@code null}。
     *
     * <p>顺序不能由目录列举决定：同一个目录每次读出来的顺序可能不同，认领 / 登记的先后
     * 就会跟着变。按文件名排，同一条命令永远给同一个结果（名字冲突时的先后也确定）。
     */
    private static String[] listSortedNames(File dir) {
        String[] names = dir.isDirectory() ? dir.list() : null;
        if (names != null) {
            Arrays.sort(names);
        }
        return names;
    }

    /** 一条目录项的公共准入探测结果：编码与统一判据的结论（差异策略由调用方按 verdict 分支）。 */
    private static final class EntryProbe {
        final Codec codec;
        final AdoptRules.Verdict verdict;

        EntryProbe(Codec codec, AdoptRules.Verdict verdict) {
            this.codec = codec;
            this.verdict = verdict;
        }
    }

    /**
     * 认领的逐项探针与判定（两条路径同一顺序）：体积大于 0 才读页头，编码与三态判据
     * 交给 {@link CatalogAdmission#adoptVerdict}；读不到按认领入口策略得到 SKIP_UNREADABLE。
     */
    private static EntryProbe probeAdmission(String fileName, File file, long bytes) {
        OggCodec.Head head = bytes > 0L ? admissionProbe.probe(file) : null;
        Codec codec = head == null ? Codec.UNKNOWN : head.codec;
        AdoptRules.Verdict verdict = CatalogAdmission.adoptVerdict(fileName, bytes, head);
        return new EntryProbe(codec, verdict);
    }

    /** 认领取名的结果：历史里最后一次的名字与最终采用的名字（冲突时后者退回哈希名或 null）。 */
    private static final class AdoptName {
        final String preferred;
        final String name;

        AdoptName(String preferred, String name) {
            this.preferred = preferred;
            this.name = name;
        }
    }

    /** 两条认领同一套命名规则：优先历史最后一次用名，再交给 {@link CatalogAdmission#adoptedName} 避让。 */
    private static AdoptName chooseAdoptName(TrackId id) {
        String preferred = CatalogAdmission.historyNameOf(id);
        return new AdoptName(preferred, CatalogAdmission.adoptedName(id, preferred));
    }

    /** 两条认领同一套登记条目组装：记住服务端时长，时长未知时回退目录里的已有值。 */
    private static TrackEntry buildAdoptedEntry(TrackId id, String name, long bytes,
                                                long durationMs, Codec codec) {
        CatalogMediaProbe.SERVER_DURATIONS.put(id, Long.valueOf(durationMs));
        return new TrackEntry(id, name, bytes,
            durationMs > 0L ? durationMs : CatalogRegistry.durationOf(id), codec);
    }

    /** 认领完成记录共有的会话代次戳（三类完成记录共用，排空时先按它丢弃旧代次）。 */
    private interface EpochStamped {
        int epoch();
    }

    /** 认领完成队列的公共排空骨架：取出下一条属于当前会话的记录，旧代次记录直接作废。 */
    private static <D extends EpochStamped> D pollCurrentDone(Queue<D> queue) {
        D done;
        while ((done = queue.poll()) != null) {
            if (ServerSessionEpoch.isCurrent(done.epoch())) {
                return done;
            }
        }
        return null;
    }

    /** 后台扫描调用体（仅给 {@link #scanSafely} 统一包异常用）。 */
    private interface ScanCall<S> {
        S scan();
    }

    /** 两条认领共用的后台扫描异常骨架：扫描抛任何 Throwable 都记一行（带 dir）并交回 null。 */
    private static <S> S scanSafely(String scope, File dir, ScanCall<S> call) {
        try {
            return call.scan();
        } catch (Throwable t) {
            Log.warn(scope + " scan failed dir=" + dir.getAbsolutePath(), t);
            return null;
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
    static CatalogStore.AdoptResult adoptStore() {
        CatalogStore.bootstrap();
        if (!CatalogPersistence.isIndexMissingRead()) {
            return new CatalogStore.AdoptResult(false, false, 0, 0, 0, 0);
        }
        File store = CatalogStore.audioDir();
        return applyStoreScan(scanStoreForAdopt(store, ServerSessionEpoch.current()));
    }

    /**
     * 后台线程做 `store/` 的认领 IO：列目录、判合规（读 8 KB 页头）、删不合规文件、规范改名、
     * 解析时长（最多再读 256 KB 尾）；**不碰任何索引 / 账本 / 内存条目**。结果交回主线程
     * {@link #applyStoreScan} 登记。
     */
    static final class StoreClaim {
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

    static final class StoreScan {
        final int epoch;
        final File store;
        final boolean unreadable;
        final boolean aborted;
        final List<StoreClaim> claims;
        final int dropped;
        /** 扫描阶段被跳过的合规实体 / 无法规范命名的实体数（AUD-S1-3：存在跳过时不关闭索引缺口）。 */
        final int skipped;

        StoreScan(int epoch, File store, boolean unreadable, boolean aborted,
                  List<StoreClaim> claims, int dropped) {
            this(epoch, store, unreadable, aborted, claims, dropped, 0);
        }

        StoreScan(int epoch, File store, boolean unreadable, boolean aborted,
                  List<StoreClaim> claims, int dropped, int skipped) {
            this.epoch = epoch;
            this.store = store;
            this.unreadable = unreadable;
            this.aborted = aborted;
            this.claims = claims;
            this.dropped = dropped;
            this.skipped = skipped;
        }
    }

    static final class StoreDone implements EpochStamped {
        final int epoch;
        final long jobId;
        final StoreScan scan;
        final CatalogStore.AdoptResult immediate;
        final Consumer<CatalogStore.AdoptResult> callback;

        StoreDone(int epoch, long jobId, StoreScan scan, CatalogStore.AdoptResult immediate,
                  Consumer<CatalogStore.AdoptResult> callback) {
            this.epoch = epoch;
            this.jobId = jobId;
            this.scan = scan;
            this.immediate = immediate;
            this.callback = callback;
        }

        @Override
        public int epoch() {
            return epoch;
        }
    }

    /** 后台：按文件名排序逐条判 `store/`；不合规的当场删、合规的规范改名并解析页头。 */
    private static StoreScan scanStoreForAdopt(File store, int epoch) {
        String[] names = listSortedNames(store);
        if (names == null) {
            return new StoreScan(epoch, store, true, false,
                Collections.<StoreClaim>emptyList(), 0);
        }
        List<StoreClaim> claims = new ArrayList<StoreClaim>();
        int dropped = 0;
        int skipped = 0;
        for (int i = 0; i < names.length; i++) {
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                return new StoreScan(epoch, store, false, true,
                    Collections.<StoreClaim>emptyList(), 0);
            }
            String fileName = names[i];
            File file = new File(store, fileName);
            TrackId id = AdoptRules.idOf(fileName);
            long bytes = file.isFile() ? file.length() : -1L;
            // 准入与认领策略收在 CatalogAdmission（决策 DK）：认得出 / 确定认不出 / 读不到判不了，
            // 读不到按认领入口策略跳过不删
            EntryProbe probe = probeAdmission(fileName, file, bytes);
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                // 读页头期间换了会话：不再删 / 改任何盘上文件
                return new StoreScan(epoch, store, false, true,
                    Collections.<StoreClaim>emptyList(), 0);
            }
            Codec codec = probe.codec;
            AdoptRules.Verdict verdict = probe.verdict;
            if (verdict == AdoptRules.Verdict.SKIP_TEMP) {
                continue;
            }
            if (verdict == AdoptRules.Verdict.SKIP_UNREADABLE) {
                // **读不到 = 判不了，不是判不合格**：这一轮别动它（删掉就是删用户自己的一份好歌）
                Log.info("catalog adopt skip file=" + fileName + " why=" + AdoptRules.reason(verdict));
                skipped++;
                continue;
            }
            if (verdict != AdoptRules.Verdict.CLAIM || id == null) {
                if (!ServerSessionEpoch.isCurrent(epoch)) {
                    return new StoreScan(epoch, store, false, true,
                        Collections.<StoreClaim>emptyList(), 0);
                }
                if (deleteAdopted(file, verdict)) {
                    dropped++;
                }
                continue;
            }
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                // 改名（磁盘副作用）前复核代次
                return new StoreScan(epoch, store, false, true,
                    Collections.<StoreClaim>emptyList(), 0);
            }
            // **认领之前先把文件名规范成 `<小写 id>.ogg`**（理由见 StoreFiles#canonical）
            File canonical = StoreFiles.canonical(store, file, id);
            if (canonical == null) {
                skipped++;
                continue;
            }
            file = canonical;
            long durationMs = OggDuration.durationMsOf(file);
            long mtimeMs = file.lastModified();
            claims.add(new StoreClaim(id, file, bytes, codec, durationMs, mtimeMs));
        }
        return new StoreScan(epoch, store, false, false, claims, dropped, skipped);
    }

    /** 主线程：把后台扫描结果登记进索引、建基线并整份落盘（方法自身进入 CatalogStore 类锁）。 */
    private static CatalogStore.AdoptResult applyStoreScan(StoreScan scan) {
        synchronized (CatalogStore.class) {
        File store = scan.store;
        if (scan.unreadable) {
            // 目录不在 / 读不出名单：**什么都不动**。认领一半再放弃，比不认领更难收拾
            Log.error("catalog adopt cannot list dir=" + store.getAbsolutePath());
            return new CatalogStore.AdoptResult(false, true, 0, 0, 0, 0);
        }
        if (scan.aborted) {
            return new CatalogStore.AdoptResult(false, false, 0, 0, 0, 0);
        }
        AdoptTally tally = new AdoptTally();
        tally.dropped = scan.dropped;
        tally.skipped = scan.skipped;
        for (int i = 0; i < scan.claims.size(); i++) {
            StoreClaim claim = scan.claims.get(i);
            TrackId id = claim.id;
            AdoptName choice = chooseAdoptName(id);
            String preferred = choice.preferred;
            String name = choice.name;
            if (name == null) {
                // 连 `<sha1>.ogg` 都腾不出来（名字被别的条目占着）：留着文件、下次再说
                Log.warn("catalog adopt skip name taken id=" + id.shortHex());
                tally.skipped++;
                continue;
            }
            if (CatalogWrites.decide(id, name) != CatalogWrites.State.NEW) {
                // 同 id 已在目录里，或名字被别的内容占着：与 add 拒收同一句日志，跳过这条
                Log.warn("catalog adopt skip add refused id=" + id.shortHex()
                    + " name=" + name);
                tally.skipped++;
                continue;
            }
            TrackEntry entry = buildAdoptedEntry(id, name, claim.bytes, claim.durationMs,
                claim.codec);
            if (IndexLedger.CATALOG.add(entry) != TrackCatalog.AddResult.ADDED) {
                Log.warn("catalog adopt skip add refused id=" + id.shortHex()
                    + " name=" + name);
                tally.skipped++;
                continue;
            }
            tally.adopted++;
            if (preferred != null && preferred.equals(name)) {
                tally.named++;
            }
            // 来源不明：既不写玩家名也不写 UUID（配额统计按 UUID 过滤，空 UUID 不匹配任何人）
            CatalogWrites.commitAdded(name, id, claim.mtimeMs, true, TrackOwner.untracked(), false);
            HistoryLog.record(id, History.Kind.ADOPTED, name, "unknown");
            if (DeletedLedger.forget(id)) {
                // 账本里记着"删过"：现在它在列表里，那条提示必须跟着消失（与重新登记同一口径）
                CatalogRegistry.markDeleted(id);
                CatalogPersistence.deletedSaveDeferred = true;
                CatalogRegistry.bumpDeletedVersion();
                tally.cleared++;
            }
        }
        if (tally.skipped == 0) {
            setOldIndexAside();
            CatalogPersistence.adoptBaseline(tally.adopted > 0 || tally.cleared > 0);
            // 盘上还没有索引：只能整份写（追加出来的会是一份"只有增量"的文件，重启就空）
            IndexLedger.compact(true);
        } else {
            // 有被跳过的合法实体（读不到页头 / 规范名失败 / 认领冲突）：不关闭缺口、不压缩索引，
            // 否则被跳过的实体变成无引用，下一次孤儿清扫会把它挪进 rejected/ 再也找不回（AUD-S1-3）
            Log.warn("catalog adopt incomplete adopted=" + tally.adopted + " skipped=" + tally.skipped
                + " (index gap kept for next adopt)");
        }
        if (tally.cleared > 0) {
            CatalogStore.saveDeletedNow();
        }
        CatalogStore.saveHistoryNow();
        Log.info("catalog adopt claimed=" + tally.adopted + " dropped=" + tally.dropped
            + " skipped=" + tally.skipped
            + " cleared=" + tally.cleared + " named=" + tally.named + " version=" + IndexLedger.version()
            + " tracks=" + IndexLedger.CATALOG.size() + " dir=" + store.getAbsolutePath());
        return new CatalogStore.AdoptResult(true, false, tally.adopted, tally.dropped, tally.cleared,
            tally.named);
        }
    }

    /**
     * 非阻塞入口（{@code /es server adopt} 用）：扫描 / 删改 / 解析时长全在
     * {@link CatalogStore#ADOPT_EXECUTOR} 上做，主线程在 {@link #applyAdoptions()} 里登记并把结果交给
     * {@code callback}（**回调总在主线程上**；参数会等下一/几拍 tick）。
     */
    static void adoptStoreAsync(final Consumer<CatalogStore.AdoptResult> callback) {
        CatalogStore.bootstrap();
        final int epoch;
        final long jobId;
        final File store;
        synchronized (CatalogStore.class) {
            epoch = ServerSessionEpoch.current();
            if (!CatalogPersistence.isIndexMissingRead()) {
                STORE_ADOPT_DONE.add(new StoreDone(epoch, 0L, null,
                    new CatalogStore.AdoptResult(false, false, 0, 0, 0, 0), callback));
                return;
            }
            if (storeAdoptRunning) {
                // 忙是单独的结果（G.8 A4）：不能与 `adopt_not_needed` 混成同一句回话
                STORE_ADOPT_DONE.add(new StoreDone(epoch, 0L, null,
                    new CatalogStore.AdoptResult(false, false, true, 0, 0, 0, 0), callback));
                return;
            }
            jobId = ++storeAdoptJob;
            storeAdoptRunning = true;
            store = CatalogStore.audioDir();
        }
        try {
            CatalogStore.dispatch(ADOPT_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    StoreScan scan = scanSafely("catalog adopt", store,
                        new ScanCall<StoreScan>() {
                            @Override
                            public StoreScan scan() {
                                return scanStoreForAdopt(store, epoch);
                            }
                        });
                    STORE_ADOPT_DONE.add(new StoreDone(epoch, jobId, scan, null, callback));
                }
            });
        } catch (RuntimeException e) {
            synchronized (CatalogStore.class) {
                storeAdoptRunning = false;
            }
            Log.error("catalog adopt schedule failed", e);
            STORE_ADOPT_DONE.add(new StoreDone(epoch, jobId, null,
                new CatalogStore.AdoptResult(false, true, 0, 0, 0, 0), callback));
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
     *   <li>登记走 {@link CatalogStore#register}：它顺手把实体复制进 `store/`（已存在就跳过），并写索引、
     *       涨版本、标脏——于是 `store/` 里这份**立刻有了索引条目**，不会被
     *       {@link CatalogStore#sweepOrphans} 当孤儿清走（这是这步必须先登记的原因）；</li>
     *   <li>复制成功、且 `store/` 那份字节数对得上，才删 `cache/` 那份（"移动"）。删不掉就留着：
     *       两份内容相同，多占的是缓存，不是数据。</li>
     * </ol>
     *
     * <p>**只收合规的量**（名字 `<sha1>.ogg`、非 0 字节、页头认得出 Vorbis / Opus，
     * 判据就是 {@link AdoptRules#check}）：不合规的留在 `cache/` 原地——那不是我们的目录，
     * 替玩家决定"这份没用了"是越界。
     *
     * <p>**索引不可信时一个都不收**：与 {@link CatalogStore#rescanNow()} / {@link CatalogStore#sweepOrphans} 同一条底线，
     * 那时"曲库有没有"这个问题没有答案。
     */
    static CatalogStore.CacheAdoptResult adoptCache() {
        CatalogStore.bootstrap();
        if (!CatalogPersistence.isBaselineTrusted()) {
            return new CatalogStore.CacheAdoptResult(false, CatalogPersistence.isIndexMissingRead(), 0, 0, 0, 0, 0, 0, 0);
        }
        File cache = new File(new File(Explainstone.configDir, Explainstone.MODID),
            Explainstone.CACHE_DIR);
        int epoch = ServerSessionEpoch.current();
        CacheScan scan = scanCacheForAdopt(cache, epoch);
        if (!scan.listed) {
            // 目录不在 / 读不出名单：与"空缓存"分开报，但动作本身没有可做的
            Log.debug("catalog adoptcache no dir=" + cache.getAbsolutePath());
            return new CatalogStore.CacheAdoptResult(true, false, 0, 0, 0, 0, 0, 0, 0);
        }
        CacheAdoptJob job = new CacheAdoptJob(epoch, 0L, cache, CatalogStore.audioDir(),
            scan.items, scan.invalidSkipped, null);
        synchronized (CatalogStore.class) {
            advanceCacheJob(job, false);
        }
        return finishCacheJob(job);
    }

    /** 后台扫描 `cache/` 得到的一条候选（已读页头 / 页尾并判过合规）。 */
    static final class CacheItem {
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

    static final class CacheScan {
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

    static final class CacheScanDone implements EpochStamped {
        final int epoch;
        final CacheScan scan;
        final CatalogStore.CacheAdoptResult immediate;
        final Consumer<CatalogStore.CacheAdoptResult> callback;

        CacheScanDone(int epoch, CacheScan scan, CatalogStore.CacheAdoptResult immediate,
                      Consumer<CatalogStore.CacheAdoptResult> callback) {
            this.epoch = epoch;
            this.scan = scan;
            this.immediate = immediate;
            this.callback = callback;
        }

        @Override
        public int epoch() {
            return epoch;
        }
    }

    static final class CacheCopyDone implements EpochStamped {
        final int epoch;
        final long jobId;
        final boolean ok;
        /** 这份实体是否由本次后台复制真的落成（原本已存在的实体不能算本次拥有）。 */
        final boolean copied;

        CacheCopyDone(int epoch, long jobId, boolean ok, boolean copied) {
            this.epoch = epoch;
            this.jobId = jobId;
            this.ok = ok;
            this.copied = copied;
        }

        @Override
        public int epoch() {
            return epoch;
        }
    }

    static final class CacheAdoptJob {
        final int epoch;
        final long jobId;
        final File cache;
        final File store;
        final List<CacheItem> items;
        final CacheTally tally = new CacheTally();
        final Consumer<CatalogStore.CacheAdoptResult> callback;
        int next;
        CacheItem pendingItem;
        String pendingName;
        File pendingSource;

        CacheAdoptJob(int epoch, long jobId, File cache, File store, List<CacheItem> items,
                      int invalidSkipped, Consumer<CatalogStore.CacheAdoptResult> callback) {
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
        String[] names = listSortedNames(cache);
        if (names == null) {
            return new CacheScan(epoch, cache, false, false,
                Collections.<CacheItem>emptyList(), 0);
        }
        List<CacheItem> items = new ArrayList<CacheItem>();
        int invalidSkipped = 0;
        for (int i = 0; i < names.length; i++) {
            if (!ServerSessionEpoch.isCurrent(epoch)) {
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
            // 同一准入入口（CatalogAdmission）；读不到 = 判不了 → 不认领，但也不删（cache/ 不是我们的目录）
            EntryProbe probe = probeAdmission(fileName, file, bytes);
            boolean claim = probe.verdict == AdoptRules.Verdict.CLAIM;
            long durationMs = claim ? OggDuration.durationMsOf(file) : 0L;
            items.add(new CacheItem(fileName, id, bytes, probe.codec, claim, durationMs));
        }
        return new CacheScan(epoch, cache, true, false, items, invalidSkipped);
    }

    /**
     * 推进一步收缓存作业（主线程，持有类锁）。
     *
     * @param async {@code true} = 需要复制实体时把它交给 {@link CatalogStore#ADOPT_EXECUTOR} 后立刻返回
     *              {@code false}（结果由 {@link CatalogStore#CACHE_COPY_DONE} 带回）；{@code false} = 当前线程直接复制
     * @return 作业是否已经走到头
     */
    private static boolean advanceCacheJob(CacheAdoptJob job, boolean async) {
        while (job.next < job.items.size()) {
            if (!ServerSessionEpoch.isCurrent(job.epoch)) {
                return true;
            }
            CacheItem item = job.items.get(job.next++);
            job.tally.scanned++;
            if (CatalogWrites.known(item.id)) {
                job.tally.already++;
                continue;
            }
            if (!item.claim) {
                job.tally.skipped++;
                continue;
            }
            String name = chooseAdoptName(item.id).name;
            if (name == null) {
                job.tally.failed++;
                continue;
            }
            File source = new File(job.cache, item.fileName);
            File target = new File(job.store, item.id.hex() + ".ogg");
            boolean copied = false;
            if (!target.isFile()) {
                if (async) {
                    if (!submitCacheCopy(job, item, name, source, target)) {
                        job.tally.failed++;
                        continue;
                    }
                    job.pendingItem = item;
                    job.pendingName = name;
                    job.pendingSource = source;
                    return false;
                }
                if (!copyCacheSource(name, source, target, staleGuard(job.epoch))) {
                    job.tally.failed++;
                    continue;
                }
                copied = true;
            }
            finishCacheItem(job, item, name, source, copied);
        }
        return true;
    }

    /**
     * 实体已经落进 `store/`：按预解析的编码 / 时长登记（与 {@code register} 同一套顺序），
     * 成功后记历史并删 `cache/` 那份；复制失败 / 登记不成功则留着缓存。
     */
    private static void finishCacheItem(CacheAdoptJob job, CacheItem item, String name,
                                       File source, boolean copied) {
        if (!ServerSessionEpoch.isCurrent(job.epoch)) {
            // 复制期间换了会话：不登记、不删缓存、不写共享缓存
            return;
        }
        TrackId id = item.id;
        if (!source.isFile()) {
            // 排队到实体后源文件没了：与 register 的源检查同口径，不登记；实体不动（可能不是本次复制的）
            IndexLedger.MTIME.remove(name);
            job.tally.failed++;
            return;
        }
        long sourceMtimeMs = source.lastModified();
        CatalogWrites.State state = CatalogWrites.decide(id, name);
        if (state == CatalogWrites.State.SAME_CONTENT_OTHER_NAME) {
            // 复制期间同一内容已被别的名字登记（极小竞态）：只补名字反查，缓存留着，别删
            CatalogRegistry.sameContentOtherName(name, id, sourceMtimeMs);
            job.tally.failed++;
            return;
        }
        if (state == CatalogWrites.State.NAME_TAKEN) {
            // 复制期间主线程用同名登记了另一首（AUD-S1-2）：按本次认领失败处理，只回滚本次复制，
            // **不能** evictSameName 摘掉并删掉那首新条目（若它来自上传则不可恢复）
            Log.warn("catalog adoptcache name taken name=" + name
                + " id=" + id.shortHex() + " (claim skipped)");
            rollbackCacheEntity(name, id, copied);
            job.tally.failed++;
            return;
        }
        TrackEntry entry = buildAdoptedEntry(id, name, item.bytes, item.durationMs, item.codec);
        TrackCatalog.AddResult result = IndexLedger.CATALOG.add(entry);
        switch (result) {
            case ADDED:
            case RENAMED:
                CatalogRegistry.settleAdded(entry, name, id, sourceMtimeMs);
                break;
            case ALREADY_PRESENT:
                CatalogRegistry.settleAlreadyPresent(name, id, sourceMtimeMs);
                CatalogMediaProbe.correctDuration(id, name, item.durationMs, false);
                break;
            case NAME_TAKEN:
                Log.warn("catalog reject name=" + name
                    + " id=" + id.shortHex() + " (name taken)");
                break;
            default:
                break;
        }
        if (IndexLedger.CATALOG.entry(id) == null) {
            rollbackCacheEntity(name, id, copied);
            job.tally.failed++;
            return;
        }
        job.tally.adopted++;
        if (name != null && name.equals(id.hex() + ".ogg")) {
            // 只有成功登记的哈希名才计入 hashNamed（AUD-S1-7：复制 / 登记失败不算运营数字）
            job.tally.hashNamed++;
        }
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

    /**
     * 实体已经落进 store/ 却没登记成：只回滚本次复制出来的那份未引用实体。
     * 别处先落好的实体（{@code copied = false}）不归本次认领所有，不能删。
     */
    private static void rollbackCacheEntity(String name, TrackId id, boolean copied) {
        if (CatalogWrites.rollbackEntity(id, copied) == CatalogWrites.Rollback.FAILED) {
            Log.warn("catalog adoptcache rollback delete failed name=" + name
                + " id=" + id.shortHex());
        }
    }

    /** 当前线程（同步单测路径）把 `cache/` 那份复制到 `store/<id>.ogg`；失败记一行并返回 false。 */
    private static boolean copyCacheSource(String name, File source, File target,
                                            StoreFiles.Cancel cancel) {
        try {
            File dir = target.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                throw new IOException("cannot create dir: " + dir);
            }
            // 复制过程中逐块复核会话代次：旧代次不落成实体、不触发名册变化
            return StoreFiles.copyIfCurrent(source, target, cancel);
        } catch (IOException e) {
            Log.error("copy to store failed name=" + name, e);
            return false;
        }
    }

    /** 复制期间复核会话代次：代次变了就中止（决策 DN）。 */
    private static StoreFiles.Cancel staleGuard(final int epoch) {
        return new StoreFiles.Cancel() {
            @Override
            public boolean cancelled() {
                return !ServerSessionEpoch.isCurrent(epoch);
            }
        };
    }

    /** 把一条复制任务交给 `ADOPT_EXECUTOR`（后台只复制字节，不碰索引）。 */
    private static boolean submitCacheCopy(final CacheAdoptJob job, final CacheItem item,
                                           final String name, final File source,
                                           final File target) {
        final int epoch = job.epoch;
        final long jobId = job.jobId;
        try {
            CatalogStore.dispatch(ADOPT_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    boolean ok;
                    boolean copied = false;
                    try {
                        if (!ServerSessionEpoch.isCurrent(epoch)) {
                            ok = false;
                        } else if (target.isFile()) {
                            // 提交后别处先落好了同一份实体：本次没有复制，回滚时不能删
                            ok = true;
                        } else {
                            ok = copyCacheSource(name, source, target, staleGuard(epoch));
                            copied = ok;
                        }
                    } catch (Throwable t) {
                        Log.error("copy to store failed name=" + name, t);
                        ok = false;
                    }
                    CACHE_COPY_DONE.add(new CacheCopyDone(epoch, jobId, ok, copied));
                }
            });
            return true;
        } catch (RuntimeException e) {
            Log.error("copy to store schedule failed name=" + name, e);
            return false;
        }
    }

    /** 收尾：记一行汇总、需要时排历史落盘、组装结果（同步与异步共用）。 */
    private static CatalogStore.CacheAdoptResult finishCacheJob(CacheAdoptJob job) {
        if (job.tally.adopted > 0) {
            CatalogStore.saveHistoryDeferred();
        }
        Log.info("catalog adoptcache scanned=" + job.tally.scanned + " adopted=" + job.tally.adopted
            + " already=" + job.tally.already + " skipped=" + job.tally.skipped
            + " failed=" + job.tally.failed + " moved=" + job.tally.moved
            + " hashNamed=" + job.tally.hashNamed
            + " version=" + IndexLedger.version() + " tracks=" + IndexLedger.CATALOG.size()
            + " dir=" + job.cache.getAbsolutePath());
        return new CatalogStore.CacheAdoptResult(true, false, job.tally.scanned, job.tally.adopted,
            job.tally.already, job.tally.skipped, job.tally.failed, job.tally.moved,
            job.tally.hashNamed);
    }

    /**
     * 非阻塞入口（`/es adoptcache` 用）：扫描 / 复制都在 {@link CatalogStore#ADOPT_EXECUTOR} 上做，
     * 主线程只做内存登记与删缓存；结果经 {@link #applyAdoptions()} 交 {@code callback}。
     */
    static void adoptCacheAsync(final Consumer<CatalogStore.CacheAdoptResult> callback) {
        CatalogStore.bootstrap();
        final int epoch;
        final File cache;
        synchronized (CatalogStore.class) {
            epoch = ServerSessionEpoch.current();
            if (!CatalogPersistence.isBaselineTrusted()) {
                CACHE_SCAN_DONE.add(new CacheScanDone(epoch, null,
                    new CatalogStore.CacheAdoptResult(false, CatalogPersistence.isIndexMissingRead(), 0, 0, 0, 0, 0, 0, 0),
                    callback));
                return;
            }
            if (cacheAdoptRunning) {
                // 忙是单独的结果（G.8 A4）：不能再带着 indexMissing 让客户端回 "索引不可信"
                CACHE_SCAN_DONE.add(new CacheScanDone(epoch, null,
                    new CatalogStore.CacheAdoptResult(false, false, true, 0, 0, 0, 0, 0, 0, 0),
                    callback));
                return;
            }
            cacheAdoptRunning = true;
            cache = new File(new File(Explainstone.configDir, Explainstone.MODID),
                Explainstone.CACHE_DIR);
        }
        try {
            CatalogStore.dispatch(ADOPT_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    CacheScan scan = scanSafely("catalog adoptcache", cache,
                        new ScanCall<CacheScan>() {
                            @Override
                            public CacheScan scan() {
                                return scanCacheForAdopt(cache, epoch);
                            }
                        });
                    CACHE_SCAN_DONE.add(new CacheScanDone(epoch, scan, null, callback));
                }
            });
        } catch (RuntimeException e) {
            synchronized (CatalogStore.class) {
                cacheAdoptRunning = false;
            }
            Log.error("catalog adoptcache schedule failed", e);
            CACHE_SCAN_DONE.add(new CacheScanDone(epoch, null,
                new CatalogStore.CacheAdoptResult(false, true, 0, 0, 0, 0, 0, 0, 0), callback));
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
        // 认领的登记 / 清理统一在 CatalogStore 类锁内推进（drainAdoptions 注释的"调用方持有类锁"即此）；
        // 回调在锁外统一执行，免得回调里再碰 CatalogStore 的其他同步入口时把锁嵌套出意外
        try {
            synchronized (CatalogStore.class) {
                drainAdoptions(callbacks);
            }
        } catch (RuntimeException e) {
            Log.warn("catalog adopt apply failed", e);
        }
        runCallbacks(callbacks);
    }

    /** 调用方持有类锁。 */
    private static void drainAdoptions(List<Runnable> callbacks) {
        StoreDone storeDone;
        while ((storeDone = pollCurrentDone(STORE_ADOPT_DONE)) != null) {
            if (storeDone.immediate != null) {
                queueCallback(callbacks, storeDone.callback, storeDone.immediate);
                continue;
            }
            if (storeDone.jobId != storeAdoptJob) {
                continue;
            }
            storeAdoptRunning = false;
            storeAdoptJob = 0L;
            CatalogStore.AdoptResult result;
            try {
                if (storeDone.scan == null) {
                    result = new CatalogStore.AdoptResult(false, true, 0, 0, 0, 0);
                } else {
                    result = applyStoreScan(storeDone.scan);
                }
            } catch (RuntimeException e) {
                Log.warn("catalog adopt apply failed", e);
                result = new CatalogStore.AdoptResult(false, true, 0, 0, 0, 0);
            }
            queueCallback(callbacks, storeDone.callback, result);
        }

        CacheScanDone scanDone;
        while ((scanDone = pollCurrentDone(CACHE_SCAN_DONE)) != null) {
            if (scanDone.immediate != null) {
                queueCallback(callbacks, scanDone.callback, scanDone.immediate);
                continue;
            }
            if (!cacheAdoptRunning || activeCacheJob != null) {
                continue;
            }
            CacheScan scan = scanDone.scan;
            if (scan == null) {
                cacheAdoptRunning = false;
                queueCallback(callbacks, scanDone.callback,
                    new CatalogStore.CacheAdoptResult(false, true, 0, 0, 0, 0, 0, 0, 0));
                continue;
            }
            if (!scan.listed) {
                cacheAdoptRunning = false;
                Log.debug("catalog adoptcache no dir=" + scan.cache.getAbsolutePath());
                queueCallback(callbacks, scanDone.callback,
                    new CatalogStore.CacheAdoptResult(true, false, 0, 0, 0, 0, 0, 0, 0));
                continue;
            }
            if (scan.aborted) {
                cacheAdoptRunning = false;
                queueCallback(callbacks, scanDone.callback,
                    new CatalogStore.CacheAdoptResult(false, false, 0, 0, 0, 0, 0, 0, 0));
                continue;
            }
            CacheAdoptJob job = new CacheAdoptJob(scan.epoch, ++cacheAdoptJobSeq, scan.cache,
                CatalogStore.audioDir(), scan.items, scan.invalidSkipped, scanDone.callback);
            activeCacheJob = job;
            try {
                if (advanceCacheJob(job, true)) {
                    completeActiveCacheJob(callbacks);
                }
            } catch (RuntimeException e) {
                Log.warn("catalog adoptcache apply failed", e);
                activeCacheJob = null;
                cacheAdoptRunning = false;
                queueCallback(callbacks, scanDone.callback,
                    new CatalogStore.CacheAdoptResult(false, true, 0, 0, 0, 0, 0, 0, 0));
            }
        }

        CacheCopyDone copyDone;
        while ((copyDone = pollCurrentDone(CACHE_COPY_DONE)) != null) {
            CacheAdoptJob job = activeCacheJob;
            if (job == null || copyDone.jobId != job.jobId) {
                continue;
            }
            if (!ServerSessionEpoch.isCurrent(job.epoch)) {
                activeCacheJob = null;
                cacheAdoptRunning = false;
                continue;
            }
            CacheItem item = job.pendingItem;
            String name = job.pendingName;
            File source = job.pendingSource;
            job.pendingItem = null;
            job.pendingName = null;
            job.pendingSource = null;
            try {
                if (!copyDone.ok) {
                    job.tally.failed++;
                } else if (CatalogWrites.known(item.id)) {
                    // 复制期间这份内容已经以别的途径登记：按"已存在"计，缓存不删；
                    // 未走成功登记分支，不计 hashNamed（AUD-S1-7）
                    job.tally.already++;
                } else {
                    finishCacheItem(job, item, name, source, copyDone.copied);
                }
                if (advanceCacheJob(job, true)) {
                    completeActiveCacheJob(callbacks);
                }
            } catch (RuntimeException e) {
                Log.warn("catalog adoptcache apply failed", e);
                activeCacheJob = null;
                cacheAdoptRunning = false;
                queueCallback(callbacks, job.callback,
                    new CatalogStore.CacheAdoptResult(false, true, 0, 0, 0, 0, 0, 0, 0));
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
        CatalogStore.CacheAdoptResult result = finishCacheJob(job);
        queueCallback(callbacks, job.callback, result);
    }

    /** 回调排队（两条认领共用）：包装成 Runnable，等 applyAdoptions 在锁外统一执行。 */
    private static <T> void queueCallback(List<Runnable> callbacks,
                                          final Consumer<T> callback, final T result) {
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

    /** 执行本轮排队的回调（两条认领共用）：某条回调抛异常只记日志，不影响后续回调。 */
    private static void runCallbacks(List<Runnable> callbacks) {
        for (int i = 0; i < callbacks.size(); i++) {
            try {
                callbacks.get(i).run();
            } catch (RuntimeException e) {
                Log.warn("catalog adopt callback failed", e);
            }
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

    /** 重置 store 认领状态机：代次由会话重置入口统一推进，这里清在途标志 / 作业序号与结果队列。 */
    static void resetStoreAdoptState() {
        synchronized (CatalogStore.class) {
            storeAdoptRunning = false;
            storeAdoptJob = 0L;
            STORE_ADOPT_DONE.clear();
        }
    }

    /** 重置 cache 认领状态机：代次由会话重置入口统一推进，这里清在途标志 / 作业序号 / 当前作业与结果队列。 */
    static void resetCacheAdoptState() {
        synchronized (CatalogStore.class) {
            cacheAdoptRunning = false;
            cacheAdoptJobSeq = 0L;
            activeCacheJob = null;
            CACHE_SCAN_DONE.clear();
            CACHE_COPY_DONE.clear();
        }
    }

    /** 一次认领的四个计数（聚在一处，免得循环体往外递四个 `int[]`）。 */
    private static final class AdoptTally {
        int adopted;
        int dropped;
        int skipped;
        int cleared;
        int named;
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
}