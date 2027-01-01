package com.ginka.explainstone.server;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackOwner;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;

/**
 * 索引账本的**落盘面**：脏 id 集合、已提交的版本号、增量提交与整份压缩。
 *
 * <p>`version` 已在 2a 收进来；`CATALOG`（内存目录）仍在 `CatalogStore`，由本类以包级字段直读
 * ——见 `PLAN §4.14.7` 的 2b / 2c。
 *
 * <p><b>纪律</b>：禁写闸只有一处（{@link CatalogStore#writesAllowed()}）。
 */
final class IndexLedger {

    /**
     * 这一轮动过的 id：编码时按**当前**目录状态决定写哪一条，不是按变更类型。
     *
     * <p>攒的是"变过的 id"，不是整份快照：一次拖进 50 首，2 秒后只编 50 行（约 10KB），
     * 写成本只与"改了几条"有关，与库的总规模无关。
     */
    private static final Set<String> DIRTY = new LinkedHashSet<String>();

    /**
     * 读盘成功过没有。
     *
     * <p>**这是 reset() 里唯一真正重要的一行**：下一次 `bootstrap` 会重新读 index.ndjson、
     * 重新扫目录。单人退出存档再进另一个存档时，进程不换、类不换——不归零就会沿用上一个世界的列表。
     */
    static boolean loaded;

    /**
     * 基线可信吗：{@code false} 时所有落盘都被禁，上传也会被拒（见 {@code writesAllowed}）。
     *
     * <p>不可信有两种：索引文件丢了（`indexMissing`），或者读盘 / 重放失败。两种都要"禁写 + 5 秒重试"，
     * 区别只在给管理员的回话不同。
     *
     * <p>**为什么要禁写**：此时内存里是空表，任何落盘都是拿"零条"覆盖盘上的真实内容——索引尤其致命：
     * 上传来的曲目没有 `music/` 原件，条目一丢就再也重建不了（审计 F1 / F2）。
     */
    static boolean trusted;

    /**
     * 索引文件丢了没有：{@code true} = 闸已经触发，`store/` 里还有实体等着被认领。
     *
     * <p>与"读盘失败"分开：两种处境下管理员的下一步完全不同（前者要 `adopt` 拍板，后者等重试）。
     */
    static boolean indexMissing;

    /**
     * 内存目录本体：id → 条目，外加上报时长、改名等操作。
     *
     * <p>为什么它属于账本而不是 {@code CatalogStore}：目录表与它的三本账是同一份状态的两面——
     * 条目变了就要记脏、写 `v` 行、推版本。分开放的话，"改了表忘了记脏"永远有机会发生。
     * 查询侧（`entries` / `entryOf` / `idOf` …）仍是 {@code CatalogStore} 的门面，内部转交到这里。
     */
    static final TrackCatalog CATALOG = new TrackCatalog();

    /**
     * 名字 → 文件 mtime（毫秒）。与索引一起落盘：重启后的重扫靠它判"这个文件没变、不必重算哈希"。
     *
     * <p>包级可见是 transition：本类的调用点还在 `CatalogStore` 里，2c 之后再加访问器。
     */
    static final Map<String, Long> MTIME = new HashMap<String, Long>();

    /**
     * 名字 → 已登记的 id，省去每次反查。
     *
     * <p>它是 `CATALOG` 的**反向索引**，与 `MTIME` 一样必须和目录表同生同灭。
     */
    static final Map<String, TrackId> IDS = new HashMap<String, TrackId>();

    /**
     * id → 来源记录：谁上传的、什么时候。**个人配额的唯一依据**，必须与 index.ndjson 一起落盘。
     *
     * <p>投放口扫描登记的条目**没有**记录（不是谁上传的），读取时统一当
     * {@link TrackOwner#untracked()}。
     */
    static final Map<TrackId, TrackOwner> OWNERS = new HashMap<TrackId, TrackOwner>();

    /** 上一次**提交出去**的索引版本号；与 {@code version} 不同就说明还差一行 `v`。 */
    private static int persistedVersion;

    private IndexLedger() {
    }

    /** 曲目变过了（新增 / 改名 / 补时长 / 换内容 / 被摘掉）。 */
    static void mark(TrackId id) {
        synchronized (CatalogStore.class) {
            if (id != null) {
                DIRTY.add(id.hex());
            }
        }
    }

    static int size() {
        synchronized (CatalogStore.class) {
            return DIRTY.size();
        }
    }

    static boolean isEmpty() {
        synchronized (CatalogStore.class) {
            return DIRTY.isEmpty();
        }
    }

    static void clearDirty() {
        synchronized (CatalogStore.class) {
            DIRTY.clear();
        }
    }

    /**
     * 同一份内容登记过的**全部名字**（含主名）。
     *
     * <p>名字反查表里一个 id 可能有多个键：{@code sameContentOtherName} 会把"同一份内容以别的
     * 名字出现"也登记进来（不改盘上的文件名）。下架与改名都要按 id 一次摘干净，
     * 否则残留的别名会让"这个名字指向一个不存在的 id"活到下次重启。
     */
    static java.util.List<String> namesOf(TrackId id) {
        synchronized (CatalogStore.class) {
            java.util.List<String> names = new ArrayList<String>();
            for (java.util.Map.Entry<String, TrackId> entry : IDS.entrySet()) {
                if (entry.getValue().equals(id)) {
                    names.add(entry.getKey());
                }
            }
            return names;
        }
    }

    /**
     * 提交索引的变更（只编变过的那几条）。
     *
     * @param version 当前目录版本（过渡期由调用方传，第二步收回）
     * @return {@code true} = 走了整份重写
     */
    static boolean put(boolean urgent) {
        synchronized (CatalogStore.class) {
            if (!CatalogStore.writesAllowed() || DIRTY.isEmpty()) {
                return false;
            }
            // 脏的超过全表一半（或一次改太多）：整份重写更省，也顺手把历史行清掉
            if (DIRTY.size() > CatalogPersistence.MAX_DELTA_ROWS
                || DIRTY.size() * 2 >= CATALOG.size()) {
                compact(urgent);
                return true;
            }
            boolean versionLine = version != persistedVersion;
            byte[] lines = CatalogIndex.delta(CATALOG, version, versionLine,
                MTIME, OWNERS, DIRTY);
            // 提交即算"交出去了"：字节已经进了 WriteQueue 的累积器，写失败也会留在那里等下一次
            DIRTY.clear();
            persistedVersion = version;
            WriteQueue.append(WriteQueue.Kind.INDEX, lines, urgent);
            return false;
        }
    }

    /** 索引整份重写：把同一 id 的历史记录并成一条，并把 {@code v} 行更新到当前版本。 */
    static void compact(boolean urgent) {
        synchronized (CatalogStore.class) {
            if (!CatalogStore.writesAllowed()) {
                return;
            }
            DIRTY.clear();
            persistedVersion = version;
            WriteQueue.compact(WriteQueue.Kind.INDEX,
                CatalogIndex.compacted(CATALOG, version, MTIME,
                    OWNERS), urgent);
        }
    }

    /** 读盘收尾：把"已提交版本"对齐到当前目录版本（迁移期间只可能在内存里提交过）。 */
    static void alignTo() {
        synchronized (CatalogStore.class) {
            persistedVersion = version;
        }
    }

    /**
     * 目录版本：每登记 / 改名 / 删除 +1；{@code 0} = 还没加载 / 扫描过。
     *
     * <p>协议侧有两问，别混："**完全没变**"用相等（`CatalogDigest` 回 {@code UNCHANGED} 就是
     * {@code version == knownVersion}）；"**客户端落后了**"用 {@code >}（版本只增，等于号会把
     * "落后好几版"误判成没变）。它与 {@link #persistedVersion} 不是一回事——后者只回答
     * "这一版写进去了没有"。
     */
    private static int version;

    static int version() {
        synchronized (CatalogStore.class) {
            return version;
        }
    }

    static void bump() {
        synchronized (CatalogStore.class) {
            version++;
        }
    }

    /** 直接给版本赋值（读盘时按索引里记的版本对齐、换存档时归零）。 */
    static void set(int value) {
        synchronized (CatalogStore.class) {
            version = value;
        }
    }

    /** 已提交的版本（排障与"要不要写 v 行"的判断用）。 */
    static int persistedVersion() {
        synchronized (CatalogStore.class) {
            return persistedVersion;
        }
    }

    /** 停服 / 换存档：脏集合与已提交版本一起归零。 */
    static void reset() {
        synchronized (CatalogStore.class) {
            loaded = false;
            trusted = false;
            indexMissing = false;
            CATALOG.clear();
            DIRTY.clear();
            MTIME.clear();
            IDS.clear();
            OWNERS.clear();
            persistedVersion = 0;
            version = 0;
        }
    }

    /**
     * 读三本账的结论，给 {@link CatalogStore#bootstrap()} 编排用。
     *
     * <p>只说结论、不搬结果体：三份的 {@code LoadResult} / {@code Load} 里几十个字段，编排那边只关心
     * 三件事——能不能信、是不是"索引丢了"、那一行 {@code catalog unreadable} 日志里的三个 ok。
     */
    static final class LoadResult {

        /** 三本账都可用：可以往下叫醒审计 / 清扫 / 扫描。 */
        static final int OK = 0;

        /** 有一份读不出来：禁写、5 秒后重试，别往下走。 */
        static final int UNREADABLE = 1;

        /** 索引没有可用内容而 `store/` 里有实体：等 {@code adopt} 认领，别往下走。 */
        static final int INDEX_MISSING = 2;

        final int outcome;

        /** {@link #INDEX_MISSING} 时 `store/` 里的实体数（那一行 error 日志要报）。 */
        final int entities;

        final boolean indexOk;

        /** 索引两份文件都不在（全新安装）：区分"丢了"与"没用过"要靠它和实体数一起看。 */
        final boolean indexFresh;

        final boolean deletedOk;

        final boolean historyOk;

        /** 索引里缺 codec 字段、待后台探测文件头的曲目 id（读盘阶段不再同步读 8KB 头）。 */
        final java.util.List<TrackId> pendingCodecs;

        LoadResult(int outcome, int entities, boolean indexOk, boolean indexFresh,
                   boolean deletedOk, boolean historyOk) {
            this(outcome, entities, indexOk, indexFresh, deletedOk, historyOk,
                java.util.Collections.<TrackId>emptyList());
        }

        LoadResult(int outcome, int entities, boolean indexOk, boolean indexFresh,
                   boolean deletedOk, boolean historyOk, java.util.List<TrackId> pendingCodecs) {
            this.outcome = outcome;
            this.entities = entities;
            this.indexOk = indexOk;
            this.indexFresh = indexFresh;
            this.deletedOk = deletedOk;
            this.historyOk = historyOk;
            this.pendingCodecs = pendingCodecs == null
                ? java.util.Collections.<TrackId>emptyList() : pendingCodecs;
        }
    }

    /**
     * 读三本账，并把每本的"读盘收尾"做完：半行压缩、codec 回填、旧格式迁移、版本基线对齐。
     *
     * <p>这是 2c-2 从 {@link CatalogStore#bootstrap()} 切出来的那一段。**它不是启动编排**：
     * 本方法不碰 `HashPipeline`、不碰审计、不碰清扫——那些是"叫醒子系统"，留在 `bootstrap` 里
     * （见 PLAN §4.14.7）。这里只回答一件半事：三本账现在能不能用（能不能用 + 盘上要收什么尾）。
     *
     * <p>**顺序有讲究，别重排**：索引先读（{@code trusted} 要它），两本边账跟着读，三份都 ok 才允许
     * 往下走；`IDS` / `MTIME` / `OWNERS` 必须在两次 {@link #compact} 之前补齐（压缩要拿它们编码）。
     *
     * @return 结论。拿到 {@link LoadResult#INDEX_MISSING} 或 {@link LoadResult#UNREADABLE} 的调用方
     *         **不许**再往下叫醒任何子系统，直接 return 等下一次重试
     */
    static LoadResult loadFrom() {
        synchronized (CatalogStore.class) {
        // **每次尝试都从零开始**：失败的那一轮里，扫描 / 上传仍然会被调用，它们会往这几张表里
        // 塞东西；不清的话，重试成功时会叠在真实数据上（名字冲突、来源串号）
        CATALOG.clear();
        IDS.clear();
        MTIME.clear();
        OWNERS.clear();
        // 账本先读：后面的 auditEntities 会往里记新删的条目；历史同理（只加不减）
        DeletedIndex.Load deletedLoad = DeletedIndex.load();
        DeletedLedger.load(deletedLoad.tracks);
        // 读盘时账本里已经有东西：版本给个非 0 值，10 秒推送才会把它发出去。
        // （文件里没有版本号，也不需要——客户端的镜像每次进服都是空的）
        HistoryIndex.Load historyLoad = HistoryIndex.load();
        HistoryLog.load(historyLoad.history);
        CatalogIndex.LoadResult index = CatalogIndex.load(CATALOG);
        set(index.version);
        // 三份里有一份没读出来，就整份不可信：内存里是空表（或只有半份），落盘等于覆盖真实内容
        trusted = index.ok && deletedLoad.ok && historyLoad.ok;
        indexMissing = false;
        if (!index.ok || index.fresh) {
            // 索引这一份没有可用内容：**缺失**（fresh = 可能被删了）或**读不出来**（!ok = 被截成
            // 0 字节 / 读盘失败）。只要 `store/` 里还有实体，就必须当成"索引丢了"处理——当成
            // 新装的服接着写，等于立刻把空表落盘，那些实体从此谁也认不出（见 `bootstrap` 的闸）
            int entities = StoreFiles.countEntities();
            if (entities > 0) {
                trusted = false;
                indexMissing = true;
                return new LoadResult(LoadResult.INDEX_MISSING, entities,
                    index.ok, index.fresh, deletedLoad.ok, historyLoad.ok);
            }
        }
        if (!trusted) {
            return new LoadResult(LoadResult.UNREADABLE, 0,
                index.ok, index.fresh, deletedLoad.ok, historyLoad.ok);
        }
        for (TrackEntry entry : CATALOG.entries()) {
            IDS.put(entry.name(), entry.id());
        }
        MTIME.putAll(index.mtimes);
        for (Map.Entry<String, TrackOwner> owner : index.owners.entrySet()) {
            TrackId id = TrackId.parseOrNull(owner.getKey());
            if (id != null && owner.getValue() != null) {
                OWNERS.put(id, owner.getValue());
            }
        }
        if (index.tailDropped > 0) {
            // 末尾那条半行已经丢掉，但**必须马上压缩**把它从文件里清掉：留着它，下一次追加会在
            // 它前面补一个换行，它就永久留在文件中间——下次启动会被判成"内容缺了一块"而禁写
            // （见 {@link CatalogIndex#replay}）。压缩本身也把丢掉的条目数落进日志
            compact(true);
            Log.warn("catalog index rewritten after dropping half line count="
                + index.tailDropped + " file=" + CatalogIndex.file().getAbsolutePath());
        }
        if (index.codecBackfilled > 0) {
            // 索引里没有 codec 字段：读盘阶段不再同步读文件头（B5），由后台探测后在主线程回填；
            // 探测出 Opus 时由 CatalogStore 改正编码并记脏回写（不在这里整份压缩）
            Log.info("catalog codec backfill deferred rows=" + index.codecBackfilled);
        }
        // **迁移必须在这里、而且必须是压缩**：读到的是 4.2.6 的整份 JSON，ndjson 里一个字节都没有。
        // 这时候要是走追加，得到的是"只有增量、没有基础数据"的文件，下次启动一读就是空列表。
        //
        // 旧 `.json` **迁移写完就删**。顺序只能是"先写成功、再删"——压缩还在队列里时
        // 旧文件是唯一一份完整数据，先删它就等于把回滚的路也一起断了（写入失败的情形由
        // WriteQueue 的标记兜住：没写成功，标记就一直留着，文件也一直在）。
        if (index.migrated) {
            WriteQueue.dropLegacyWhenWritten(WriteQueue.Kind.INDEX);
            compact(true);
            Log.info("catalog migrated to ndjson tracks=" + CATALOG.size()
                + " file=" + CatalogIndex.file().getAbsolutePath()
                + " legacy=" + WriteQueue.legacyFile(WriteQueue.Kind.INDEX).getName()
                + " (legacy is removed once the ndjson write succeeds)");
        } else if (index.ok) {
            // 正常读到 ndjson：目录里若还躺着旧 `.json`，它已经被取代（上一次迁移写完但没来得及删）。
            // **只有 ok 才删**：读失败时旧文件可能就是唯一一份完整数据
            WriteQueue.dropLegacyNow(WriteQueue.Kind.INDEX);
        }
        if (deletedLoad.migrated) {
            WriteQueue.dropLegacyWhenWritten(WriteQueue.Kind.DELETED);
            DeletedLedger.compact(true);
        } else if (deletedLoad.emptyFile) {
            // 0 字节 = 被清空（日志已在读盘时打过）。就地重写一份带标记的空账本：
            // 不写这一次，下一次启动仍然分不清"没有记录"与"又被清空"
            DeletedLedger.compact(true);
        } else if (deletedLoad.ok) {
            WriteQueue.dropLegacyNow(WriteQueue.Kind.DELETED);
        }
        if (historyLoad.migrated) {
            WriteQueue.dropLegacyWhenWritten(WriteQueue.Kind.HISTORY);
            HistoryLog.compact(true);
        } else if (historyLoad.emptyFile) {
            HistoryLog.compact(true);
        } else if (historyLoad.ok) {
            WriteQueue.dropLegacyNow(WriteQueue.Kind.HISTORY);
        }
        // 迁移完成之前的"提交"只可能在内存里（上面三行都是直接压缩），
        // 版本号基线在这里对齐：之后只有真的变了才写 `v` 行
        alignTo();
        return new LoadResult(LoadResult.OK, 0,
            index.ok, index.fresh, deletedLoad.ok, historyLoad.ok, index.codecPending);
        }
    }
}
