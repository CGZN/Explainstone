package com.ginka.explainstone.server;

import com.ginka.explainstone.util.Log;

/**
 * 服务端目录的持久化与禁写门禁（U50 批次 3，决策 DK）。
 *
 * <p>这里收着三件事：启动读盘编排（{@link #bootstrap}）、停服 / 换世界重置（{@link #reset}）与
 * 三本账的写回（{@link #flushDeferred} 与 {@code save*Now} / {@code save*Deferred}），以及唯一的
 * 禁写判定 {@link #writesAllowed()}（= {@code loaded && !writesBlocked()}）。
 *
 * <p>拆出去以后 {@code CatalogStore} 门面不再整体持锁：类锁仍是 {@code CatalogStore.class}，但只包
 * 内存小块（决策 DN）；{@link #bootstrap()} 的读盘与失败重试在锁外，{@link #writesBlocked()} 自身
 * 取类锁；其余共享状态的读写按各方法内的 {@code synchronized (CatalogStore.class)} 块为准。
 */
final class CatalogPersistence {

    /** 读盘失败后隔多久再试（毫秒）：别每个 tick 都去撞同一个坏文件。 */
    private static final long LOAD_RETRY_MS = 5000L;

    /**
     * 关停时等最后一次落盘的上限（毫秒）。盘真卡死时宁可丢掉最后一版也不能让关服挂在这里——
     * 5 秒是"机械盘寻道 + 几百 KB 写完"的几十倍余量。
     */
    private static final long FLUSH_TIMEOUT_MS = 5000L;

    private CatalogPersistence() {
    }

    /**
     * 这个世界**最后一次有效读到的版本**：`bootstrap` 每次清表重读前把它记下来。
     *
     * <p>只有一个用途——{@code adopt} 重建索引时用"它 + 1"收尾，保证新版本严格大于客户端
     * 在闸之前拿到的任何一份目录。否则"认领 N 首 → 版本 N、客户端也是 N"会让客户端收到
     * UNCHANGED，守着旧目录永远不换。
     */
    static int versionBeforeReset;

    /** 下一次允许尝试读盘的时刻；0 = 随时可以。 */
    static long nextLoadAttempt;

    /**
     * "写入被禁"那行日志只打一次。
     *
     * <p>闸关着的时候 {@link CatalogStore#bootstrap()} 每 5 秒重试一次，而每次重试都会让排队的写盘再撞一次
     * 闸——所以这一位**只在读盘成功时复位**（失败时保持已打），否则就成了每 5 秒一行的噪声。
     */
    static boolean blockedLogged;

    /** "读不出来"那一行也只打一次，理由同上。 */
    static boolean unreadableLogged;

    /** "索引丢了但有实体"那行错误日志只打一次：它不是自愈状态，每 5 秒刷一行只会淹没别的东西。 */
    static boolean indexMissingLogged;

    /**
     * 扫描路径攒下的"要落盘"标记（{@link #flushDeferred()} 一次提交）。
     *
     * <p>攒的是 {@code IndexLedger.DIRTY} 里那批**变过的 id**，不是整份快照：一次拖进 50 首，
     * 1–2 秒后只编 50 行（约 10KB），写成本只与"改了几条"有关，与库的总规模无关
     * （整份快照的写法在 5000 首的服上改一首也要写 1 MB）。
     *
     * <p>上传/下架这类玩家显式动作不等这 1–2 秒（走 {@code saveIndexNow}），但仍然异步。
     */
    static boolean indexSaveDeferred;

    static boolean historySaveDeferred;

    static boolean deletedSaveDeferred;

    /**
     * 单次增量最多编多少行。超过就改成整份压缩：一次写 500 条 put 行（约 100KB）未必比
     * 写一份全量（几千条，几百 KB）省，而且留下更多历史行等下一轮压缩来吃。
     *
     * <p>包级可见：{@link IndexLedger#put(boolean)} 用它判"该整份重写还是写增量"。
     */
    static final int MAX_DELTA_ROWS = 512;

    /** 自上次广播以来有没有变化（由 {@link CatalogTicker} 在看家节拍收一次）。 */
    static boolean dirty;
    /**
     * 启动 / 换世界时把一切叫醒：读三本账 → 建立基线 → 审计 → 清扫 → 首扫。
     *
     * <p>**它不是"账本读盘"**（见 PLAN §4.14.7）：读盘那一段已经在 2c-2 收进
     * {@link IndexLedger#loadFrom()}，本方法只剩"按顺序叫醒各子系统"的编排。
     */
    static void bootstrap() {
        IndexLedger.LoadResult loaded = prepareLoad();
        if (loaded == null) {
            return;
        }
        boolean proceed;
        synchronized (CatalogStore.class) {
            proceed = reportLoad(loaded);
        }
        if (!proceed) {
            return;
        }
        // 叫醒子系统包含实体审计与 store/ 列举（都是磁盘 IO）：按决策 DN 不持类锁
        wakeSubsystems();
        CatalogMediaProbe.scheduleCodecProbes(loaded.pendingCodecs);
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
        // 第一段（类锁内）：只做内存状态判定与占位，不碰磁盘
        synchronized (CatalogStore.class) {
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
            // **清表前记住这个世界最后一次有效版本**：`adopt` 重建索引时要给出一个
            // 比客户端手上那份更大的版本号——否则"认领 11 首 → 版本 11、客户端也是 11"会让
            // 客户端收到 UNCHANGED，守着旧目录永远不换（闸之前它拿到的就是 11）
            if (IndexLedger.version() > versionBeforeReset) {
                versionBeforeReset = IndexLedger.version();
            }
            // 清表在 {@link IndexLedger#loadFrom()} 里（它从零开始读），这里只作废本类的两样东西：
            // 指纹（失败的那一轮里扫描可能已经跑过、并把指纹更新成了"当前目录"——重试成功后
            // 不清它，那些文件就再也不会被排进哈希队列）与在飞结果（内存已清空，旧结果回来会串号）
            CatalogScanner.lastFingerprint = Long.MIN_VALUE;
            CatalogStore.HASH.reset();
        }
        // 第二段（锁外）：stat 基线 + 读三本账（磁盘 IO 不持类锁，决策 DN）
        // **追加写的基线**：这一次读盘看到的三份文件有多大，就是"往后追加之后应该
        // 不少于"的起点。放在这里而不是成功路径的末尾，是因为**闸分支也要记**——索引不见了 /
        // 读不出来时基线必须归零，否则等 `adopt` 重建完、第一条追加就会被"比基线小"挡住。
        // `noteBaseline` 自己会跳过"正有内容在排队"的槽（那时的文件大小不代表写完之后的大小）
        WriteQueue.noteBaseline(WriteQueue.Kind.INDEX);
        WriteQueue.noteBaseline(WriteQueue.Kind.DELETED);
        WriteQueue.noteBaseline(WriteQueue.Kind.HISTORY);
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
                    + " store=" + CatalogStore.audioDir().getAbsolutePath());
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
                    + " dir=" + CatalogStore.musicDir().getAbsolutePath());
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
        // {@link CatalogStore#sweepOrphans(String)} 挪进 `rejected/`——删掉就再也找不回来了，而它们可能是
        // 一次中断事故里唯一能看的现场。启动与玩家进出各跑一次，见 {@code Explainstone#serverStarting}
        // 与 {@link CatalogTicker}。这里删的话，sweep 永远看不到它们
        CatalogRegistry.auditEntities();
        CatalogScanner.applyStoreView(CatalogScanner.inspectStore(CatalogStore.audioDir()));
        if (!CatalogStore.musicDir().isDirectory()) {
            // 目录整个不在（盘没挂、被改名、被删）：条目一律保留，但要让人知道"现在补不回来"
            Log.warn("catalog warn music-dir-missing dir="
                + CatalogStore.musicDir().getAbsolutePath() + " (entries kept, nothing can be restored)");
        }
        // **无论空不空都打一行，而且带目录**：放错目录是"补歌不生效"最常见的原因
        // （多人的客户端 music/ 与被扫的服务端 music/ 是两个目录）。字段名一律 ASCII，
        // 因为客户端/服务端的控制台编码不同，中文 grep 不到（附录 C.34）。
        Log.info("catalog dir=" + CatalogStore.musicDir().getAbsolutePath()
            + " loaded version=" + IndexLedger.version() + " tracks=" + IndexLedger.CATALOG.size());
    }

    /** 基线可信吗（见 {@link IndexLedger#trusted}）；顺手跑一次 {@link #bootstrap}。 */
    static boolean isTrusted() {
        bootstrap();
        synchronized (CatalogStore.class) {
            return IndexLedger.trusted;
        }
    }

    /**
     * "现在允许写盘吗"：{@code loaded && !writesBlocked()}。
     *
     * <p>三本账（`IndexLedger` / `DeletedLedger` / `HistoryLog`）落盘都只认这一处判断，
     * 各写一份迟早不一致，那就是"停写期间还写盘"那类事故。
     */
    static boolean writesAllowed() {
        return IndexLedger.loaded && !writesBlocked();
    }

    /**
     * 基线不可信时返回 {@code true}，并只打一次 "catalog write blocked" 日志（读盘成功时复位）。
     *
     * <p>包级可见：`CatalogStore.deleteTrack` 要单独问它（删条目时不能只问 writesAllowed）。
     */
    static boolean writesBlocked() {
        synchronized (CatalogStore.class) {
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
    }

    /** 扫描入口读的可信位（不触发读盘；禁写判定唯一来源仍是 {@link #writesAllowed()}）。 */
    static boolean isTrustedForScan() {
        synchronized (CatalogStore.class) {
            return IndexLedger.trusted;
        }
    }

    /** 已 bootstrap 过的调用方读的可信位（不触发读盘）。 */
    static boolean isBaselineTrusted() {
        synchronized (CatalogStore.class) {
            return IndexLedger.trusted;
        }
    }

    /** 索引缺口位（不触发读盘）：`store/` 里还有实体但索引丢了。 */
    static boolean isIndexMissingRead() {
        synchronized (CatalogStore.class) {
            return IndexLedger.indexMissing;
        }
    }

    /** 索引文件丢了没有：给 `/es server adopt` 判适用条件与命令层分开回话。 */
    static boolean indexMissing() {
        synchronized (CatalogStore.class) {
            return IndexLedger.indexMissing;
        }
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

    /**
     * 把攒下的变更交给 {@link WriteQueue}（{@code CatalogTicker} 每个看家节拍调一次）。
     *
     * <p><b>这里只编码增量行，不写盘</b>：一次上传/扫描改几条就编几条（几十到几百字节），
     * 与库的总规模无关。序列化与写盘仍在
     * {@code explainstone-writer} 上，落盘时刻由 {@code WriteSchedule} 定（静默 1 秒 / 最迟 2 秒）。
     *
     * <p><b>什么时候转成压缩</b>，三条路：
     * <ol>
     *   <li>这一轮脏的 id 超过全表一半（或超过 {@link #MAX_DELTA_ROWS}）：编 500 行 put 不比
     *       写一份全量省，而且留下更多历史行等下一轮压缩来吃；</li>
     *   <li>历史待追加事件攒到上限：压缩天然包含它们；</li>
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
    static void flushDeferred() {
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
    static void saveIndexDeferred() {
        indexSaveDeferred = true;
    }

    /** 扫描路径的历史写盘：同上。 */
    static void saveHistoryDeferred() {
        historySaveDeferred = true;
    }

    /**
     * 立即提交索引（玩家显式动作：上传、下架、时长修正）。
     *
     * <p>"立即"= 不等静默，**不是**在主线程上写：写盘永远在 {@code explainstone-writer} 上。
     * 顺手取消掉攒着的那次，免得稍后再写一遍同样的内容。
     */
    static void saveIndexNow() {
        indexSaveDeferred = false;
        IndexLedger.put(true);
    }

    /** 立即提交历史（玩家显式动作）。 */
    static void saveHistoryNow() {
        historySaveDeferred = false;
        HistoryLog.put(true);
    }

    /** 立即提交账本。 */
    static void saveDeletedNow() {
        deletedSaveDeferred = false;
        DeletedLedger.put(true);
    }

    /** 取走"有没有变化"的标记：{@code CatalogTicker} 在看家节拍用它决定要不要广播。 */
    static boolean takeDirty() {
        synchronized (CatalogStore.class) {
            boolean was = dirty;
            dirty = false;
            return was;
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
    static void adoptBaseline(boolean changed) {
        IndexLedger.indexMissing = false;
        indexMissingLogged = false;
        IndexLedger.trusted = true;
        IndexLedger.loaded = true;
        nextLoadAttempt = 0L;
        blockedLogged = false;
        IndexLedger.set(Math.max(IndexLedger.version(), versionBeforeReset) + 1);
        dirty = changed;
    }

    /**
     * 重置前把攒着的写盘交出去并**等它落完**（磁盘 IO 与等待不持类锁，决策 DN）。
     *
     * <p>必须先于推进统一代次：写队列任务携带取走时的代次，先推进会让还在飞 / 刚排的
     * 旧代次写入在提交前被放弃，停服前最后一批"立即落盘"的索引变更就丢了。
     * ServerState.reset() 在推进代次前也先调这里，两条重置入口口径一致。
     */
    static void flushPendingWrites() {
        flushDeferred();
        WriteQueue.flushAndWait(FLUSH_TIMEOUT_MS);
    }

    /**
     * 服务端关停 / 换存档：把整份内存索引丢掉。**只清内存，不碰磁盘**。
     *
     * <p>对外入口与详细说明仍在 {@code CatalogStore#reset()}；这里只做实际清理：先把攒着的写盘
     * 交出去并等落完，再推进写队列代次、清各套后台状态机与三本账，最后把持久化标志（loaded /
     * trusted / indexMissing / 日志去重位 / 重试时刻）复位。
     */
    static void reset() {
        // 锁外先把攒着的写盘交出去并**等它落完**；扫描路径的登记只在这一点上落盘，
        // 直接清表等于把这一轮扫出来的条目全丢了
        flushPendingWrites();
        // 第一段（类锁内）：推进统一会话代次封住旧世界，只做内存操作（决策 DN）
        boolean was;
        synchronized (CatalogStore.class) {
            ServerSessionEpoch.advance();
            was = IndexLedger.loaded;
        }
        // 等不到 / 已超时也要隔离：槽里残留的追加 / 全量属于旧世界，推进代次后清空，
        // 写线程上还没落盘的任务在提交前发现代次不符会放弃，不会盖住新世界的索引
        WriteQueue.resetEpoch();
        // 第二段（类锁内）：清各状态机与三本账，只做内存操作
        synchronized (CatalogStore.class) {
        IndexLedger.CATALOG.clear();
        CatalogMediaProbe.SERVER_DURATIONS.clear();
        // 各套后台状态机的重置入口：统一代次已在上面推进，这里只清结果队列 / pending / 在途标志 / 作业序号
        CatalogMediaProbe.resetDurationProbeState();
        CatalogMediaProbe.resetCodecProbeState();
        CatalogRegistry.resetSweepState();
        CatalogAdoption.resetStoreAdoptState();
        CatalogAdoption.resetCacheAdoptState();
        CatalogRegistry.resetRestoreState();
        CatalogRegistry.resetDeleteState();
        IndexLedger.IDS.clear();
        IndexLedger.MTIME.clear();
        IndexLedger.OWNERS.clear();
        CatalogStore.HASH.reset();
        CatalogScanner.resetScanState();
        DeletedLedger.clear();
        HistoryLog.clear();
        IndexLedger.set(0);
        versionBeforeReset = 0;
        CatalogScanner.lastFingerprint = Long.MIN_VALUE;
        IndexLedger.loaded = false;
        dirty = false;
        CatalogScanner.scanCount = 0;
        CatalogScanner.lastSkippedLog = null;
        CatalogScanner.lastStrayLog = null;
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
        }
        if (was) {
            Log.info("catalog reset (server stopping)");
        }
    }
}
