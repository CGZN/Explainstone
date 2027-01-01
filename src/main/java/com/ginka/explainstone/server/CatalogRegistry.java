package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.EntityAudit;
import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.media.CatalogScan;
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
 * 服务端目录的哈希登记、上传收尾、删除、实体恢复、孤儿清扫与审计回写（U50 批次 5，决策 DK）。
 *
 * <p>收拢投放口哈希结果登记与上传收尾、单条下架、`store/` 实体补拷贝、孤儿清扫以及实体审计
 * 的四个动作；对外入口与公共结果类型仍在 {@code CatalogStore} 上（原签名转发）。
 * 类锁仍是 {@code CatalogStore.class}，但按决策 DN 不再由门面整体持有：{@code auditEntities}
 * （启动时由 {@link CatalogPersistence#wakeSubsystems} 直接调用）与 {@code applyRestoredEntities}
 * （{@code CatalogTicker} 主线程调用）入口不取类锁；{@code sweepOrphans} / {@code sweepOrphansAsync}
 * 先 {@code bootstrap} 读盘（锁外），后者再进锁取快照；{@code restoreTask} / 后台清扫块不取类锁
 * （在途标记用无锁条件清理）。
 */
final class CatalogRegistry {

    private CatalogRegistry() {
    }

    /** 孤儿清扫的后台线程（B5：登录 / 下线只提交任务，不在 tick 线程列目录）。 */
    static final ExecutorService SWEEP_EXECUTOR = Threads.singleLow("explainstone-sweep");

    /** 孤儿清扫的认领号：0 = 空闲，非 0 = 当前在途任务（后台只用 CAS 清理，不取类锁）。 */
    private static final AtomicLong SWEEP_OWNER = new AtomicLong();

    /** 认领号只增不复用：旧任务结束时不会清掉新世界同位的在途标记。 */
    private static final AtomicLong SWEEP_SEQ = new AtomicLong();

    /** 是否有一次孤儿清扫在途（无锁读）；同一时间最多一个。 */
    static boolean orphanSweepRunning() {
        return SWEEP_OWNER.get() != 0L;
    }

    /**
     * 实体补拷贝的后台线程：单线程 daemon、优先级低一档。
     *
     * <p>为什么不能在调用线程上拷：{@link #ensureEntity} 的调用方都在服务端 tick 线程
     * （实体审计每 5–10 秒最多补一份、下载路径按分片请求触发），一次整文件复制最长 32 MiB；
     * 机械盘上足以把 tick 卡住数秒。复制只写 `store/<id>.ogg.ogg.copy`（实体名 + `.ogg.copy`）再原子改名成实体，
     * 不碰索引与任何账本；单线程也让机械盘上不会多路复制互相打散寻道。
     */
    static final ExecutorService RESTORE_EXECUTOR = Threads.singleLow("explainstone-restore");

    /**
     * 最多同时挂多少个补拷贝任务（排队 + 正在拷）。
     *
     * <p>上限只为防"一次要补几十首 / 恶意逐 id 请求分片"把队列撑大：满额时 {@link #ensureEntity}
     * 直接回 false，由下一轮审计或 60 秒冷却后的请求再试；下载路径此时仍会回落投放口原件，不影响播放。
     */
    static final int MAX_PENDING_RESTORES = 8;

    /**
     * 已经受理、正在排队或拷贝中的实体 id（hex）→ 认领时的会话代次。
     *
     * <p>并发映射：作用有两个：同一 id 不重复排
     * （否则两路会抢同一个 `<id>.ogg.ogg.copy` 临时名），以及给队列一个在途计数。
     * 后台任务结束按 (key, 代次) 条件移除，不取类锁、也不会删掉新世界同 id 的标记。
     */
    static final Map<String, Integer> RESTORES =
        new ConcurrentHashMap<String, Integer>();

    /**
     * 后台补拷贝完成后交回主线程处理的队列（见 {@link #applyRestoredEntities()}）。
     *
     * <p>后台只写实体文件并把结果（含在后台解析出的时长）放进这里；改索引、清缓存、删孤儿与
     * 落盘仍只在主线程做；{@link ServerSessionEpoch} 丢弃换存档前旧任务的迟到结果。
     */
    static final Queue<Restored> RESTORED = new ConcurrentLinkedQueue<Restored>();

    /** 异步下架的后台线程（/es delete 的文件删除不在 tick 线程做，决策 DN）。 */
    static final ExecutorService DELETE_EXECUTOR = Threads.singleLow("explainstone-delete");


    /** 后台下架完成后交回主线程的结果队列（条目摘除与回调见 {@link #applyDeletes()}）。 */
    static final Queue<DeleteDone> DELETE_DONE = new ConcurrentLinkedQueue<DeleteDone>();

    /** 一次后台下架的结果（后台放、主线程取）。 */
    static final class DeleteDone {
        final int epoch;
        final boolean immediate;
        final TrackId id;
        final String name;
        final String actor;
        final Removal removal;
        final CatalogStore.DeleteResult immediateResult;
        final Consumer<CatalogStore.DeleteResult> callback;

        DeleteDone(int epoch, boolean immediate, TrackId id, String name, String actor,
                   Removal removal, CatalogStore.DeleteResult immediateResult,
                   Consumer<CatalogStore.DeleteResult> callback) {
            this.epoch = epoch;
            this.immediate = immediate;
            this.id = id;
            this.name = name;
            this.actor = actor;
            this.removal = removal;
            this.immediateResult = immediateResult;
            this.callback = callback;
        }
    }

    /** 一次补拷贝的结果（后台线程写，主线程读）。 */
    static final class Restored {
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
    /** 哈希结果的登记落点：由 {@link HashPipeline#drain} 在主线程、按投出顺序回调。 */
    private static final HashPipeline.Sink SINK = new HashPipeline.Sink() {
        @Override
        public void apply(HashPipeline.Result result) {
            applyHashed(result);
        }
    };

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
            File music = CatalogStore.musicDir();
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
            CatalogStore.saveIndexNow();
            CatalogStore.saveDeletedNow();
            CatalogStore.saveHistoryNow();
        }
    };

    /**
     * 哈希队列是不是已经跑空：没有待算的名字，也没有在飞的任务（或等主线程登记的结果）。
     *
     * <p>{@code CatalogTicker} 用它决定"现在能不能喊一声目录变了"：一批文件同时落进投放口时，
     * 中途每一次登记都喊，客户端就会被拉着反复拉整份列表；等队列空了再喊，只需一次。
     *
     * <p>**别把它当成"目录已经稳定"**——刚算完的这一批是稳定了，但下一拍的重扫随时可能发现新文件。
     * 它只回答"手上这一批处理完了没有"。
     */
    static boolean hashQueueIdle() {
        return CatalogStore.HASH.idle();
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
    static void pumpHashQueue(boolean allowParallel) {
        CatalogStore.bootstrap();
        if (!CatalogPersistence.isBaselineTrusted()) {
            // 同 {@link CatalogScanner#scanOnce}：清表与登记交替的 5 秒循环里，这里再登记一条会让"版本归零"
            // 之后又冒出一条孤立的条目。在跑的哈希任务 epoch 已经被 bootstrap 作废，
            // 它的结果到了会被 drain 丢掉
            return;
        }
        CatalogStore.HASH.drain(SINK);
        int limit = CatalogStore.HASH.threadLimit(allowParallel);
        while (CatalogStore.HASH.inFlight() < limit) {
            String name = CatalogStore.HASH.poll();
            if (name == null) {
                return;
            }
            File source = new File(CatalogStore.musicDir(), name);
            if (!source.isFile()) {
                IndexLedger.MTIME.remove(name);
                continue;
            }
            CatalogStore.HASH.start(name, source);
        }
    }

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
    private static void applyHashed(HashPipeline.Result done) {
        synchronized (CatalogStore.class) {
            if (done.sourceChanged) {
                // 读取期间 / 落成后源文件就变了：结果可能是旧内容或半截内容，不能登记。
                // 只回滚本次哈希真正落成的实体：目标本来就有别的在途路径放好的同内容时不能删（AUD-S1-1）
                if (CatalogWrites.rollbackEntity(done.id, done.ownedEntity) == CatalogWrites.Rollback.FAILED) {
                    Log.warn("orphan entity kept (locked): " + done.id.hex() + ".ogg");
                }
                IndexLedger.MTIME.remove(done.name);
                CatalogStore.HASH.enqueue(done.name);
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
                // 判据与上传、认领同一条（投放口策略收在 CatalogAdmission，判据在 {@code logic/AdmissionRules}）：
                // 三处口径一致，坏内容才不会从投放口溜进共享曲库，让每个客户端都白等一次。
                //
                // **原件留在投放口里**：服务端不替人删文件；要挪走或删掉由管理员自己决定。
                // 也不写 MTIME：文件没变的话下一轮扫描的指纹不变，不会再排一遍队。
                if (CatalogWrites.rollbackEntity(done.id, done.ownedEntity) == CatalogWrites.Rollback.FAILED) {
                    Log.warn("orphan entity kept (locked): " + done.id.hex() + ".ogg");
                }
                Log.warn("catalog reject name=" + done.name + " id=" + done.id.shortHex()
                    + " why=not-ogg bytes=" + done.lengthBytes
                    + "（内容不是可播的 Ogg 音频；投放口原件保留，请自行处理）");
                return;
            }
            register(done.name, new File(CatalogStore.musicDir(), done.name), done.id,
                done.lengthBytes, done.mtimeMs, done.codec, done.durationMs, done.ownedEntity);
        }
    }

    private static void register(String name, File source, TrackId id, long lengthBytes,
                                 long mtimeMs, Codec codec, long durationMs, boolean ownedEntity) {
        if (!sourceMatchesSnapshot(name, source, id, lengthBytes, mtimeMs, ownedEntity)) {
            return;
        }
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        if (!target.isFile()) {
            // settle 与登记之间实体被移走 / 删掉了：不在 tick 线程同步整文件复制（最长 32 MiB 会阻塞
            // tick 与所有 CatalogStore 同步入口），清掉旧时间戳后重新排队由后台哈希线程再落实体（G9-S11）
            synchronized (CatalogStore.class) {
                IndexLedger.MTIME.remove(name);
                CatalogStore.HASH.enqueue(name);
            }
            Log.warn("catalog register entity missing name=" + name
                + " id=" + id.shortHex() + " (requeued)");
            return;
        }
        // 登记前再复核一次源文件快照：不一致就回滚实体并重新入队
        if (!sourceMatchesSnapshot(name, source, id, lengthBytes, mtimeMs, ownedEntity)) {
            return;
        }
        synchronized (CatalogStore.class) {
            // **同一份内容换个名字出现：扫描不替玩家改名**（实测踩到过：把一首歌拷成副本，
            // 目录里原本那首会被"改名"成副本名，引用旧名字的方块全变"缺失"）。
            // 改名只由上传触发（那是玩家的显式声明）；扫描只负责"发现新文件"。
            if (sameContentOtherName(name, id, mtimeMs)) {
                return;
            }
            evictSameName(name, id);
            // 编码 / 时长由哈希线程从落好的实体页头解析（{@link HashPipeline}），主线程不再为每首新曲目读盘；
            // 时长仍从同一份文件的 Ogg 页头/granule 算出来，不依赖客户端上报。
            CatalogMediaProbe.SERVER_DURATIONS.put(id, Long.valueOf(durationMs));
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
                    CatalogMediaProbe.correctDuration(id, name, parsedDuration, false);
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
    static TrackCatalog.AddResult registerUploaded(TrackId id, String name,
                                                  long sizeBytes, String ownerName,
                                                  String ownerUuid, long addedAt,
                                                  boolean freshContent) {
        CatalogStore.bootstrap();
        return registerUploadedCore(id, name, sizeBytes, ownerName, ownerUuid, addedAt,
            freshContent, false, null, 0L);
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
        CatalogStore.bootstrap();
        return registerUploadedCore(id, name, sizeBytes, ownerName, ownerUuid, addedAt,
            freshContent, true, codec, durationMs);
    }

    private static TrackCatalog.AddResult registerUploadedCore(TrackId id, String name,
                                                               long sizeBytes, String ownerName,
                                                               String ownerUuid, long addedAt,
                                                               boolean freshContent, boolean known,
                                                               Codec codec, long knownDurationMs) {
        synchronized (CatalogStore.class) {
            if (id == null || name == null) {
                return TrackCatalog.AddResult.NAME_TAKEN;
            }
            CatalogWrites.State state = CatalogWrites.decide(id, name);
            if (state == CatalogWrites.State.ALREADY_PRESENT
                || state == CatalogWrites.State.SAME_CONTENT_OTHER_NAME) {
                TrackEntry existing = IndexLedger.CATALOG.entry(id);
                Log.debug("catalog upload dup id=" + id.shortHex()
                    + " name=" + name + " already known as " + existing.name());
                return TrackCatalog.AddResult.ALREADY_PRESENT;
            }
            if (state == CatalogWrites.State.NAME_TAKEN) {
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
                CatalogMediaProbe.SERVER_DURATIONS.put(id, Long.valueOf(parsedDuration));
            } else {
                parsedDuration = serverDurationOf(id, new File(CatalogStore.audioDir(), id.hex() + ".ogg"));
                usedCodec = codecOf(id);
            }
            TrackCatalog.AddResult result = IndexLedger.CATALOG.add(new TrackEntry(id, name, sizeBytes,
                parsedDuration, usedCodec));
            if (result == TrackCatalog.AddResult.ADDED || result == TrackCatalog.AddResult.RENAMED) {
                // 上传历史从这里开始记（U12）：latest.log 会轮转，旧账留不住，历史文件不会。
                // 先记 uploaded，再让 forgetDeleted 补 reregistered（这份内容删过又回来时才有）
                HistoryLog.record(id, History.Kind.UPLOADED, name, ownerName);
                // 只有"三处都为空"的提交才写归属：盘上还有残留时，这份内容不是他带来的，
                // 写了他的名字就会把别人的内容算进他的配额（见 SubmissionRule）
                CatalogWrites.commitAdded(name, id, 0L, false,
                    freshContent ? new TrackOwner(ownerName, ownerUuid, addedAt) : null, false);
                forgetDeleted(id, name, ownerName, true);
                CatalogStore.saveHistoryNow();
                CatalogStore.saveIndexNow();
                // 字段名一律 ASCII：控制台是平台编码（中文 Windows = GBK），中文 grep 不到（附录 C.34）
                Log.info("catalog upload name=" + name + " id=" + id.shortHex()
                    + " by=" + ownerName + " bytes=" + sizeBytes
                    + " owner=" + (freshContent ? "new" : "kept")
                    + " codec=" + IndexLedger.CATALOG.entry(id).codec().name() + " version=" + IndexLedger.version()
                    + " tracks=" + IndexLedger.CATALOG.size());
            }
            return result;
        }
    }

    /**
     * 源文件当前是否仍是后台哈希时读到的那一份（长度与 mtime 都相同）。
     *
     * <p>不一致时不能把"现在这个文件的属性"写进条目与 {@code IndexLedger.MTIME}：实体是旧 / 半截内容，
     * 索引却记着新文件的长度与时间戳，下一轮扫描会永久判"未变"而不再重哈希（G9-S1）。
     * 这里统一回滚未登记实体、清掉旧 MTIME 并把名字重新排入哈希队列。
     */
    private static boolean sourceMatchesSnapshot(String name, File source, TrackId id,
                                                 long lengthBytes, long mtimeMs,
                                                 boolean ownedEntity) {
        if (source.isFile() && source.length() == lengthBytes
            && source.lastModified() == mtimeMs) {
            return true;
        }
        if (CatalogWrites.rollbackEntity(id, ownedEntity) == CatalogWrites.Rollback.FAILED) {
            Log.warn("orphan entity kept (locked): " + id.hex() + ".ogg");
        }
        synchronized (CatalogStore.class) {
            IndexLedger.MTIME.remove(name);
            CatalogStore.HASH.enqueue(name);
        }
        Log.warn("hash source changed before register name=" + name
            + " id=" + id.shortHex()
            + " snapshot=" + lengthBytes + "/" + mtimeMs
            + " current=" + source.length() + "/" + source.lastModified());
        return false;
    }

    /** 时长：以索引里的值为准（新登记由 {@link OggDuration} 解析；读不出时保持 0 或旧索引值）。 */
    static long durationOf(TrackId id) {
        TrackEntry existing = IndexLedger.CATALOG.entry(id);
        return existing == null ? 0L : existing.durationMs();
    }

    /**
     * 记下（或读回缓存）服务端从 `store/&lt;id&gt;.ogg` 页头算出的时长；0 = 读不出。
     *
     * <p>单独缓存是因为 {@link CatalogStore#syncDurationFromFile} 可能被不同客户端的 {@code REPORT_DURATION}
     * 反复触发：同一份内容寻址实体的页头不会变，不能每收一条上报就读一次文件尾。
     */
    private static long serverDurationOf(TrackId id, File file) {
        if (id == null) {
            return 0L;
        }
        Long cached = CatalogMediaProbe.SERVER_DURATIONS.get(id);
        if (cached != null) {
            return cached.longValue();
        }
        long ms = OggDuration.durationMsOf(file);
        CatalogMediaProbe.SERVER_DURATIONS.put(id, Long.valueOf(ms));
        return ms;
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
        // 这里只是**查编码**，不是准入判定；准入统一经 CatalogAdmission
        return OggCodec.detect(new File(CatalogStore.audioDir(), id.hex() + ".ogg"));
    }

    /**
     * 同一份内容已经以**别的名字**登记过：{@code true} = 已处理，调用方直接返回。
     *
     * <p>只补一条"名字 → id"的反查与 mtime，**不改目录里的名字**（理由见调用点的注释）。
     * 这样引用新名字的方块也能解析到同一个 id；列表里显示的仍是第一次登记的那个名字。
     */
    static boolean sameContentOtherName(String name, TrackId id, long mtimeMs) {
        synchronized (CatalogStore.class) {
            if (CatalogWrites.decide(id, name) != CatalogWrites.State.SAME_CONTENT_OTHER_NAME) {
                return false;
            }
            TrackEntry sameContent = IndexLedger.CATALOG.entry(id);
            IndexLedger.IDS.put(name, id);
            IndexLedger.MTIME.put(name, Long.valueOf(mtimeMs));
            Log.debug("catalog dup name=" + name + " id=" + id.shortHex()
                + " already known as " + sameContent.name() + " (ignored)");
            return true;
        }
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
    static void evictSameName(String name, TrackId id) {
        synchronized (CatalogStore.class) {
            TrackId previous = IndexLedger.CATALOG.resolveName(name);
            if (previous == null || previous.equals(id)) {
                return;
            }
            CatalogWrites.unlink(previous, name);
            // 旧 id 从列表里消失了：追加写要把它编成一条 `del`，否则重启后它会"复活"
            IndexLedger.mark(previous);
            // 一个 id 只对应一个名字，所以"名字被顶掉"之后这个 id 就成了孤儿。
            // 不删的话，每次"修好文件再传一遍"都会在 store/ 里留一份几十兆的垃圾。
            if (CatalogWrites.rollbackEntity(previous, true) == CatalogWrites.Rollback.FAILED) {
                Log.warn("orphan entity kept (locked): " + previous.hex() + ".ogg");
            }
            // 旧内容从列表里消失了（同名换了内容），历史里记一条 deleted：
            // 不记的话这首的时间线就断在"上传"上，看不出它是被顶掉还是自己没的
            HistoryLog.record(previous, History.Kind.DELETED, name, "server");
            CatalogStore.saveHistoryDeferred();
        }
    }

    /** `ADDED` / `RENAMED`：新条目真的进列表了，补反查、涨版本、标脏、记首次见到、落盘。 */
    static void settleAdded(TrackEntry entry, String name, TrackId id, long mtimeMs) {
        CatalogWrites.commitAdded(name, id, mtimeMs, true,
            new TrackOwner(TrackOwner.NONE, TrackOwner.NO_UUID, System.currentTimeMillis()), true);
        forgetDeleted(id, name, "server", false);
        CatalogStore.saveIndexDeferred();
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
    static void settleAlreadyPresent(String name, TrackId id, long mtimeMs) {
        IndexLedger.IDS.put(name, id);
        forgetDeleted(id, name, "server", false);
        Long knownMtime = IndexLedger.MTIME.get(name);
        if (knownMtime == null || knownMtime.longValue() != mtimeMs) {
            IndexLedger.MTIME.put(name, Long.valueOf(mtimeMs));
            IndexLedger.mark(id);
            CatalogStore.saveIndexDeferred();
        }
    }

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
                CatalogStore.saveDeletedNow();
            } else {
                CatalogPersistence.deletedSaveDeferred = true;
            }
            // 抹掉也是一次变化：客户端要停止对这首弹"删过"的确认
            bumpDeletedVersion();
            // 账本上看不出"删过又回来"，历史里才有这条时间线（U12）。只有真的抹掉了才记：
            // 首次上传时账本里本来就没有这一条，不该凭空写一个 reregistered
            HistoryLog.record(id, History.Kind.REREGISTERED, name, who);
            if (immediate) {
                CatalogStore.saveHistoryNow();
            } else {
                CatalogStore.saveHistoryDeferred();
            }
            Log.debug("deleted forget id=" + id.shortHex() + " name=" + name);
        }
    }

    /** 账本变过了（记了一条 `deleted` 或抹掉一条）。 */
    static void markDeleted(TrackId id) {
        DeletedLedger.mark(id);
    }

    /** 账本变了：服务端 10 秒一次的推送据此发现变化。 */
    static void bumpDeletedVersion() {
        DeletedLedger.bump();
    }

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
    static CatalogStore.DeleteResult deleteTrack(TrackId id, String actor) {
        CatalogStore.bootstrap();
        if (CatalogPersistence.writesBlocked()) {
            // 基线没读出来：删内存里的条目既落不了盘，重启又会回来——不如直接说"现在不能删"
            return new CatalogStore.DeleteResult(false, null, 0L, false, false);
        }
        if (id == null) {
            return new CatalogStore.DeleteResult(false, null, 0L, false, false);
        }
        String name = IndexLedger.CATALOG.nameOf(id);
        if (name == null) {
            return new CatalogStore.DeleteResult(false, null, 0L, false, false);
        }
        Removal removal = removeFiles(name, id);
        if (!removal.clean) {
            Log.warn("catalog delete failed name=" + name + " id=" + id.shortHex()
                + " by=" + actor
                + " drop=" + (removal.dropExisted ? String.valueOf(removal.dropRemoved) : "absent")
                + " entity=" + (removal.entityExisted ? String.valueOf(removal.entityRemoved) : "absent"));
            return new CatalogStore.DeleteResult(false, name, removal.bytes, removal.dropRemoved,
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
        return new CatalogStore.DeleteResult(true, name, removal.bytes, removal.dropRemoved,
            removal.entityRemoved);
    }

    /**
     * 非阻塞下架（/es delete 用，决策 DN）：主线程取名字与别名快照、提交后台删文件；
     * 后台完成后由 {@link #applyDeletes()} 在主线程摘条目、记日志并回调。
     */
    static void deleteTrackAsync(final TrackId id, final String actor,
                                 final Consumer<CatalogStore.DeleteResult> callback) {
        if (callback == null) {
            return;
        }
        CatalogStore.bootstrap();
        final boolean blocked = CatalogPersistence.writesBlocked();
        final int epoch;
        final String name;
        final List<String> aliases;
        synchronized (CatalogStore.class) {
            epoch = ServerSessionEpoch.current();
            if (blocked || id == null) {
                DELETE_DONE.add(new DeleteDone(epoch, true, id, null, actor, null,
                    new CatalogStore.DeleteResult(false, null, 0L, false, false), callback));
                return;
            }
            name = IndexLedger.CATALOG.nameOf(id);
            if (name == null) {
                DELETE_DONE.add(new DeleteDone(epoch, true, id, null, actor, null,
                    new CatalogStore.DeleteResult(false, null, 0L, false, false), callback));
                return;
            }
            aliases = new ArrayList<String>(IndexLedger.namesOf(id));
        }
        try {
            CatalogStore.dispatch(DELETE_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!ServerSessionEpoch.isCurrent(epoch)) {
                            return;
                        }
                        Removal removal = removeFilesAsync(name, id, aliases, epoch);
                        if (removal == null) {
                            return;
                        }
                        DELETE_DONE.add(new DeleteDone(epoch, false, id, name, actor,
                            removal, null, callback));
                    } catch (Throwable t) {
                        Log.warn("catalog delete failed name=" + name + " id=" + id.shortHex(), t);
                        DELETE_DONE.add(new DeleteDone(epoch, false, id, name, actor,
                            new Removal(), null, callback));
                    }
                }
            });
        } catch (RuntimeException e) {
            Log.warn("catalog delete schedule failed name=" + name, e);
            DELETE_DONE.add(new DeleteDone(epoch, true, id, name, actor, null,
                new CatalogStore.DeleteResult(false, name, 0L, false, false), callback));
        }
    }

    /** 后台删两处文件（与 {@link #removeFiles} 同口径；代次变了立刻中止返回 null）。 */
    private static Removal removeFilesAsync(String name, TrackId id, List<String> aliases,
                                            int epoch) {
        if (!ServerSessionEpoch.isCurrent(epoch)) {
            return null;
        }
        Removal removal = new Removal();
        File drop = new File(CatalogStore.musicDir(), name);
        if (!ServerSessionEpoch.isCurrent(epoch)) {
            return null;
        }
        removal.dropExisted = drop.isFile();
        if (removal.dropExisted) {
            removal.bytes += drop.length();
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                return null;
            }
            removal.dropRemoved = drop.delete();
        }
        File entity = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        if (!ServerSessionEpoch.isCurrent(epoch)) {
            return null;
        }
        removal.entityExisted = entity.isFile();
        if (removal.entityExisted) {
            removal.bytes += entity.length();
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                return null;
            }
            removal.entityRemoved = entity.delete();
        }
        boolean aliasesClean = true;
        for (String alias : aliases) {
            if (alias.equals(name)) {
                continue;
            }
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                return null;
            }
            File copy = new File(CatalogStore.musicDir(), alias);
            if (!copy.isFile()) {
                continue;
            }
            removal.bytes += copy.length();
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                return null;
            }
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

    /** 主线程每 tick 取回后台下架结果（{@link CatalogTicker} 调）：摘条目、记日志并回调。 */
    static void applyDeletes() {
        DeleteDone done;
        while ((done = DELETE_DONE.poll()) != null) {
            if (!ServerSessionEpoch.isCurrent(done.epoch)) {
                // 换世界前的结果：条目摘除与回调一律作废
                continue;
            }
            CatalogStore.DeleteResult result;
            if (done.immediate) {
                result = done.immediateResult;
            } else {
                Removal removal = done.removal;
                if (!removal.clean) {
                    Log.warn("catalog delete failed name=" + done.name + " id=" + done.id.shortHex()
                        + " by=" + done.actor
                        + " drop=" + (removal.dropExisted ? String.valueOf(removal.dropRemoved) : "absent")
                        + " entity=" + (removal.entityExisted ? String.valueOf(removal.entityRemoved) : "absent"));
                    result = new CatalogStore.DeleteResult(false, done.name, removal.bytes,
                        removal.dropRemoved, removal.entityRemoved);
                } else {
                    boolean dropped;
                    synchronized (CatalogStore.class) {
                        String current = IndexLedger.CATALOG.nameOf(done.id);
                        dropped = done.name.equals(current);
                        if (dropped) {
                            dropEntry(done.name, done.id, done.actor);
                        }
                    }
                    if (dropped) {
                        Log.info("catalog delete name=" + done.name + " id=" + done.id.shortHex()
                            + " by=" + done.actor
                            + " drop=" + (removal.dropExisted ? "removed" : "absent")
                            + " entity=" + (removal.entityExisted ? "removed" : "absent")
                            + " bytes=" + removal.bytes + " version=" + IndexLedger.version()
                            + " tracks=" + IndexLedger.CATALOG.size());
                        result = new CatalogStore.DeleteResult(true, done.name, removal.bytes,
                            removal.dropRemoved, removal.entityRemoved);
                    } else {
                        result = new CatalogStore.DeleteResult(false, done.name, removal.bytes,
                            removal.dropRemoved, removal.entityRemoved);
                    }
                }
            }
            try {
                done.callback.accept(result);
            } catch (RuntimeException e) {
                Log.warn("catalog delete callback failed", e);
            }
        }
    }

    /**
     * 删两处文件：投放口原件与 `store/<id>.ogg`。
     *
     * <p>**两条路径各自判"原本在不在、删没删掉"**：只有"原本就不在"和"删掉了"算干净——
     * 把"没删掉"当成"已经不在"会让 {@link #dropEntry} 摘掉一个其实还能播的条目。
     */
    private static Removal removeFiles(String name, TrackId id) {
        Removal removal = new Removal();
        File drop = new File(CatalogStore.musicDir(), name);
        removal.dropExisted = drop.isFile();
        if (removal.dropExisted) {
            removal.bytes += drop.length();
            removal.dropRemoved = drop.delete();
        }
        File entity = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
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
            File copy = new File(CatalogStore.musicDir(), alias);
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
        synchronized (CatalogStore.class) {
            CatalogWrites.unlink(id, name);
            IndexLedger.bump();
            CatalogPersistence.dirty = true;
            IndexLedger.mark(id);
            CatalogStore.saveIndexNow();
            // 账本要记：同名内容再传回来时，客户端会问一句"这首服务端删过"（决策 AR）
            DeletedLedger.record(id, name);
            markDeleted(id);
            bumpDeletedVersion();
            CatalogStore.saveDeletedNow();
            HistoryLog.record(id, History.Kind.DELETED, name, actor);
            CatalogStore.saveHistoryNow();
        }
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
            + " name=" + name + " why=no-entity-no-source");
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

    /**
     * 保证 `store/<id>.ogg` 存在；投放口里还有原件就把补拷贝排进后台线程。
     *
     * <p>为什么需要：`store/` 是服务端实体，但它是普通目录，人可能删掉/搬走里面的文件
     * （实测有人把 `store/*.ogg` 当垃圾清了）。实体没了只靠"回落投放口原件"能播，
     * 可一旦管理员再删掉投放口原件，这首就彻底没了。这里在发文件前或实体审计时排一次补拷贝。
     *
     * <p><b>不要在调用线程上拷</b>：调用方全在服务端 tick 线程（审计每 5–10 秒最多挑一份、
     * 下载按分片请求触发），而整文件复制最长 32 MiB，机械盘上会卡 tick 数秒。这里只做 stat 与
     * 把任务交给 {@link CatalogStore#RESTORE_EXECUTOR}，立刻返回；同一 id 在途时不重复排，队列满额时拒绝。
     *
     * @return 实体当前已经可用，或补拷贝已受理（排队 / 正在拷）。**此刻能不能发文件仍要自己看
     *         `store/<id>.ogg` 是否存在且非空**（{@code AudioStore} 会继续回落投放口原件）
     */
    static boolean ensureEntity(TrackId id, String name) {
        CatalogStore.bootstrap();
        return ensureEntityCore(id, name);
    }

    /**
     * 读线程版实体补拷贝（{@code AudioStore} 读线程专用）：**不触发 bootstrap / loadFrom**，
     * 只做 stat、在途登记与把复制任务排进后台队列（AUD-S1-5）。
     */
    static boolean ensureEntityForReader(TrackId id, String name) {
        return ensureEntityCore(id, name);
    }

    private static boolean ensureEntityCore(TrackId id, String name) {
        if (id == null) {
            return false;
        }
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        if (target.isFile() && target.length() > 0L) {
            return true;
        }
        String key = id.hex();
        if (RESTORES.containsKey(key)) {
            // 已经排过了：本次不重复排，也不在这里等拷贝结束
            return true;
        }
        File source = name == null ? null : new File(CatalogStore.musicDir(), name);
        if (source == null || !source.isFile() || source.length() <= 0L) {
            // 0 字节当"还在拷贝"：复制过去也是个空文件，等于把"缺失"变成"损坏"
            return false;
        }
        if (!CatalogStore.audioDir().isDirectory() && !CatalogStore.audioDir().mkdirs()) {
            return false;
        }
        if (RESTORES.size() >= MAX_PENDING_RESTORES) {
            Log.warn("catalog entity restore queue full id=" + id.shortHex()
                + " pending=" + RESTORES.size());
            return false;
        }
        final int epoch = ServerSessionEpoch.current();
        if (RESTORES.putIfAbsent(key, Integer.valueOf(epoch)) != null) {
            return true;
        }
        try {
            CatalogStore.dispatch(RESTORE_EXECUTOR, restoreTask(id, name, source, target, epoch));
        } catch (RuntimeException e) {
            // 线程池拒收（理论上不会发生）也不能把在途登记留在集合里挡住后续重试
            RESTORES.remove(key, Integer.valueOf(epoch));
            Log.warn("entity restore schedule failed id=" + id.shortHex(), e);
            return false;
        }
        Log.debug("catalog entity restore queued id=" + id.shortHex() + " name=" + name
            + " pending=" + RESTORES.size());
        return true;
    }

    /**
     * 后台补拷贝：只写实体文件、解析页头并把结果放进 {@link CatalogStore#RESTORED}，不碰索引 / 账本；
     * 成败都清掉在途登记。
     *
     * <p>与 {@link HashPipeline} 的后台任务同一条纪律：异常必须自己吞掉并记日志，
     * 否则线程池会静默吞掉（Worker 重开），日志里什么都看不到。
     */
    private static Runnable restoreTask(final TrackId id, final String name,
                                        final File source, final File target, final int epoch) {
        final String key = id.hex();
        return new Runnable() {
            @Override
            public void run() {
                try {
                    if (!ServerSessionEpoch.isCurrent(epoch)) {
                        return;
                    }
                    // 复制中逐块复核代次：换会话后不把旧文件改名成 store 实体、不推进名册版本
                    boolean copied = StoreFiles.copyIfCurrent(source, target, new StoreFiles.Cancel() {
                        @Override
                        public boolean cancelled() {
                            return !ServerSessionEpoch.isCurrent(epoch);
                        }
                    });
                    if (!copied || !ServerSessionEpoch.isCurrent(epoch)) {
                        return;
                    }
                    // 实体补回来以后重新解析页头（时长解析放后台，结果交回主线程统一改索引）
                    // **不在这里碰 SERVER_DURATIONS**（决策 DN）：共享缓存由主线程在 applyRestoredEntities 清
                    long durationMs = OggDuration.durationMsOf(target);
                    if (!ServerSessionEpoch.isCurrent(epoch)) {
                        return;
                    }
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
                    // 只移除本代次登记的在途标记（无锁条件移除）：旧任务结束不会删掉新世界同 id 的标记（G9-S7）
                    RESTORES.remove(key, Integer.valueOf(epoch));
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
    static void applyRestoredEntities() {
        synchronized (CatalogStore.class) {
            Restored restored;
            while ((restored = RESTORED.poll()) != null) {
                if (!ServerSessionEpoch.isCurrent(restored.epoch)) {
                    continue;
                }
                // 共享时长缓存只在主线程清（后台不再写共享缓存，决策 DN）
                CatalogMediaProbe.SERVER_DURATIONS.remove(restored.id);
                TrackEntry existing = IndexLedger.CATALOG.entry(restored.id);
                if (existing == null) {
                    CatalogWrites.Rollback rollback = CatalogWrites.rollbackEntity(restored.id, true);
                    if (rollback == CatalogWrites.Rollback.DELETED
                        || rollback == CatalogWrites.Rollback.FAILED) {
                        Log.warn("entity restore orphan "
                            + (rollback == CatalogWrites.Rollback.DELETED ? "removed" : "delete failed")
                            + " id=" + restored.id.shortHex() + " name=" + restored.name);
                    }
                    continue;
                }
                if (restored.durationMs > 0L) {
                    CatalogMediaProbe.SERVER_DURATIONS.put(restored.id, Long.valueOf(restored.durationMs));
                    CatalogMediaProbe.correctDuration(restored.id, existing.name(), restored.durationMs, false);
                }
            }
        }
    }

    /** 重置实体补拷贝状态机：代次由会话重置入口统一推进，这里清在途集合与结果队列。 */
    static void resetRestoreState() {
        synchronized (CatalogStore.class) {
            RESTORES.clear();
            RESTORED.clear();
        }
    }

    /** 重置异步下架状态机：代次由会话重置入口统一推进，这里清结果队列。 */
    static void resetDeleteState() {
        synchronized (CatalogStore.class) {
            DELETE_DONE.clear();
        }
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
    static CatalogStore.OrphanSweep sweepOrphans(String trigger) {
        CatalogStore.bootstrap();
        // 索引不可信时不能下"没人引用"的结论：那时表是空的，判实体等于把整个 store/ 搬走
        StoreFiles.Sweep sweep = StoreFiles.sweep(trigger, CatalogPersistence.isBaselineTrusted() && !CatalogPersistence.isIndexMissingRead(),
            new StoreFiles.Reference() {
                @Override
                public boolean contains(TrackId id) {
                    return IndexLedger.CATALOG.entry(id) != null;
                }
            });
        return new CatalogStore.OrphanSweep(sweep.moved, sweep.kept, sweep.failed);
    }

    /**
     * 异步孤儿清扫（B5）：登录 / 下线不再在 tick 线程里列举 `store/` 并挪文件。
     *
     * <p>在类锁内取一份"哪些 id 还被引用"的快照与代次，重 IO（列目录、判孤儿、挪进 `rejected/`）
     * 交给后台 `explainstone-sweep`；索引不可信时不做实体判定。同一时间最多一个在途，重复触发
     * 直接忽略。{@link CatalogStore#reset()} 推进代次，后台任务在开始前核一次代次；已在遍历中的 sweep 不会被中断（见附录 G.9）。
     */
    static void sweepOrphansAsync(final String trigger) {
        // bootstrap 读盘不持类锁（决策 DN）：先读完再进锁内取引用快照
        CatalogStore.bootstrap();
        final boolean judge;
        final Set<String> referenced;
        final int epoch;
        final long claim;
        synchronized (CatalogStore.class) {
            if (SWEEP_OWNER.get() != 0L) {
                return;
            }
            judge = CatalogPersistence.isBaselineTrusted() && !CatalogPersistence.isIndexMissingRead();
            referenced = new HashSet<String>();
            if (judge) {
                for (TrackEntry entry : IndexLedger.CATALOG.entries()) {
                    referenced.add(entry.id().hex());
                }
            }
            epoch = ServerSessionEpoch.current();
            claim = SWEEP_SEQ.incrementAndGet();
            SWEEP_OWNER.set(claim);
        }
        try {
            CatalogStore.dispatch(SWEEP_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!ServerSessionEpoch.isCurrent(epoch)) {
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
                                return !ServerSessionEpoch.isCurrent(epoch);
                            }
                        });
                    } catch (Throwable t) {
                        Log.warn("catalog orphan sweep failed trigger=" + trigger, t);
                    } finally {
                        // 无锁条件清理：旧代次任务结束时清不掉新世界已经重新认领的在途标记
                        SWEEP_OWNER.compareAndSet(claim, 0L);
                    }
                }
            });
        } catch (RuntimeException e) {
            SWEEP_OWNER.compareAndSet(claim, 0L);
            Log.warn("catalog orphan sweep schedule failed trigger=" + trigger, e);
        }
    }

    /** 重置孤儿清扫状态机：代次由会话重置入口统一推进，这里清在途认领（后台 CAS 不会清掉新认领）。 */
    static void resetSweepState() {
        synchronized (CatalogStore.class) {
            SWEEP_OWNER.set(0L);
        }
    }

    /**
     * 下载路径发现"实体发不出去、又没有原件"时登记一下，下一轮审计处理
     * （见 {@link EntityAuditor#suspect(TrackId)}）。
     */
    static void suspectBrokenEntity(TrackId id) {
        synchronized (CatalogStore.class) {
            EntityAuditor.suspect(id);
        }
    }

    /**
     * 跑一轮实体审计。
     *
     * <p>判据、名额、可疑份的处理全在 {@link EntityAuditor}（那边只认账接口与 {@link #AUDIT_OPS}）；
     * 这里只剩"把本类的四个动作递过去"。调用点：启动（{@link CatalogStore#bootstrap}）、
     * 同步重扫（{@link CatalogScanner#scanOnce} / {@link CatalogStore#rescanNow}）、周期后台扫描结果应用（{@link CatalogStore#applyScanned} → {@link CatalogScanner#applyAsyncScanLocked}）。
     */
    static void auditEntities() {
        auditEntities(null, CatalogScanner.inspectStore(CatalogStore.audioDir()));
    }

    /**
     * 用已经列好的 `music/` 与 `store/` 结果做审计（周期路径用：两样都由后台扫描带来，主线程
     * 不再列目录、也不再为每个缺失条目 `exists()`）。
     *
     * <p>{@code listing == null} 时回落到 {@link #AUDIT_OPS} 自己的 exists 判据（启动 / 手动重扫）；
     * 否则"原件在不在"直接查扫描列出的普通文件名集合，目录读不出时一律返回"不知道"（不下架）。
     */
    static void auditEntities(CatalogScan.Listing listing, CatalogScanner.StoreView store) {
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

    /**
     * 摘掉一条"两处都没有"的条目（审计路径）。**只改内存**，落盘由调用方合并做一次。
     *
     * <p>动手前再对一次名字：审计是一趟目录遍历 + 一趟条目遍历，中间夹着别的线程登记是可能的
     * （比如后台哈希刚登记了一首同名歌）。名字对不上就什么都不做——宁可下一轮再判，也不能摘错。
     *
     * @return 是否真的摘掉了
     */
    private static boolean dropEntity(TrackId id, String name) {
        synchronized (CatalogStore.class) {
            String known = IndexLedger.CATALOG.nameOf(id);
            if (known == null || !known.equals(name)) {
                return false;
            }
            CatalogWrites.unlink(id, name);
            // **对外的版本号也要涨**：IndexLedger.CATALOG.remove 只涨它自己那份（索引语义），
            // 而协议与日志用的是这里的 version。漏了这一行，客户端永远不会知道列表少了东西
            // （条目没了而版本没变，客户端列表里就会挂着死条目）。
            IndexLedger.bump();
            CatalogPersistence.dirty = true;
            CatalogPersistence.indexSaveDeferred = true;
            IndexLedger.mark(id);
            droppedLog(id, name);
            return true;
        }
    }
}
