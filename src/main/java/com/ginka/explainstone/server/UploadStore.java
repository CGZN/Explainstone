package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

import com.ginka.explainstone.logic.SubmissionRule;
import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.logic.UploadQuota;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.OggDuration;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.UploadSession;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketUploadChunk;
import com.ginka.explainstone.net.PacketUploadDone;
import com.ginka.explainstone.net.PacketUploadQuery;
import com.ginka.explainstone.net.PacketUploadReply;

import com.ginka.explainstone.util.Log;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.FMLCommonHandler;

/**
 * 上传通道的服务端半边：一问一答 → 顺序收片 → **复算 sha1** → 落 store/<id>.ogg → 登记。
 *
 * <p><b>为什么要复算 sha1</b>（决策 U）：客户端说"内容 id 是 X"只是一句声明。不复算，
 * 改过的客户端就能往服务端写一份"内容不是 X 却顶着 X 的名字"的文件，之后所有客户端下载都会
 * 校验失败——坏的是别人的缓存，查起来还找不到原因。复算一次 32MB 大约几十毫秒，只在收尾那一瞬。
 *
 * <p><b>配额只拒收、不淘汰</b>：每人 {@link #PER_PLAYER_BYTES} / {@link #PER_PLAYER_TRACKS}，
 * 超了就明确回绝。§4.14 里"按最久未用淘汰"属于发布后的容量治理，**这里不做**——淘汰等于隐形下架，
 * 和"下架只能由管理员决定"（决策 AI）直接冲突，而且会把别人正在听的歌弄没。
 *
 * <p><b>为什么上传只落 store/、不写 music/</b>：写了就是同一份内容在盘上两份（32MB × 2），
 * 而投放口的作用是"把文件送进来"，上传已经直接把内容送进来了。代价是这份内容的原件只存在
 * 上传者的本机：管理员把 store/<id>.ogg 删掉之后它补不回来，会被自愈逻辑摘掉条目
 * （决策 AJ）——这与"管理员手动删实体"是同一个出口，不算新语义。
 *
 * <p><b>线程（决策 DN）</b>：询问 / 收片 / 收尾入口、超时清理与结果登记都在服务端主线程
 * （包的 Handler 会切回 ServerWorld 的调度队列）；但**所有文件 IO**（.part 创建与删除、
 * 分片写入与摘要累计、收尾校验、页头探测、移入 store/）一律交给按提交顺序串行的后台单线程
 * {@link UploadIoQueue}（线程名 explainstone-upload-io）。主线程只做内存校验与入队，后台完成
 * 后把结果事件放回 {@link #EVENTS}，由 {@link #tick()} 每拍应用并发送回执；因此类锁内不碰磁盘，
 * 后台线程也不取 UploadStore 类锁。
 */
public final class UploadStore {

    /**
     * 每人累计上限。**数只有一处**（{@link UploadQuota#PER_PLAYER_BYTES}）：客户端排队的准入判定
     * 也用这同一个值，否则"界面说能排队、服务端逐首拒收"。
     */
    public static final long PER_PLAYER_BYTES = UploadQuota.PER_PLAYER_BYTES;
    /** 每人曲目数上限（{@link UploadQuota#PER_PLAYER_TRACKS}）。 */
    public static final int PER_PLAYER_TRACKS = UploadQuota.PER_PLAYER_TRACKS;
    /** 多久没有新片就丢弃会话（tick）。30 秒：正常上传每 tick 都在推进，停顿这么久基本是断线了。 */
    private static final int SESSION_TIMEOUT_TICKS = 600;
    /**
     * 上传残片后缀：store/<id>.<owner8>.<会话号>.ogg.part。不以 .ogg 结尾，所以扫描/告警都看不见它。
     *
     * <p>与 {@link CatalogStore#COPY_SUFFIX} 一起构成本类的两类残片：正常取消由本类删，
     * 崩溃残留由 {@link CatalogStore#sweepOrphans(String)} 挪进 rejected/。
     */
    private static final String PART_SUFFIX = ".ogg.part";

    /**
     * 每次受理 Query 分配一个递增会话号，写进残片名：同玩家同内容重复 Query 各用各的残片，
     * 迟到的旧 {@link FinalizeJob} 只会动它自己那份，不会删走新会话的残片（G9-S14）。
     */
    private static final AtomicLong PART_SESSION = new AtomicLong();

    /** 一次上传的现场。session 里管算术，这里只管"谁的、多久没动"以及主线程可见的状态位。 */
    private static final class Job {
        final UploadSession session;
        final UUID uuid;
        final String playerName;
        /**
         * 这次上传的关联标识，来自客户端那条 {@link PacketUploadQuery}。
         *
         * <p>会话建立之后**所有**回执（受理 / 收片失败 / 收尾 / 超时）都带着它回去，
         * 客户端据此丢掉"上一首的迟到回话"。0 表示对端是老客户端，照旧不校验。
         */
        final int token;
        /** 受理时捕获的统一会话代次：任务执行与结果应用都要复核，旧代次副作用丢弃。 */
        final int epoch;
        long lastTick;
        /** BeginDone 事件成功应用后才为 true；之前到达的片/收尾按"没有会话"处理。 */
        boolean ready;
        /** 已作废（取消 / 被顶掉 / 超时 / 重置 / 收片失败），后台任务见之跳过新的 IO。 */
        volatile boolean abandoned;
        /** 取消类作废（注销 / 重置 / 被顶掉 / 超时）：抑制迟到的 ABORTED 回执日志。 */
        volatile boolean canceled;

        Job(UploadSession session, UUID uuid, String playerName, long now, int token, int epoch) {
            this.session = session;
            this.uuid = uuid;
            this.playerName = playerName;
            this.lastTick = now;
            this.token = token;
            this.epoch = epoch;
        }
    }

    /** 每个玩家最多一个进行中的上传：两个人同时传不受影响，一个人同时传两份没有场景。 */
    private static final Map<UUID, Job> JOBS = new HashMap<UUID, Job>();
    private static long tick;
    /** 后台结果事件队列：只在 tick 里由主线程应用并发送回执。 */
    private static final Queue<UploadEvent> EVENTS = new ConcurrentLinkedQueue<UploadEvent>();

    private interface UploadEvent {
        void apply();
    }

    /** 后台收尾完成、等主线程登记与回执的结果队列（见 {@link #applyFinalized()}）。 */
    private static final Queue<Finalized> FINISHED = new ConcurrentLinkedQueue<Finalized>();

    /** 已交给后台收尾、还没在主线程登记的在途字节（计入全局上限，防并发超卖）。 */
    private static long finalizingBytes;

    /**
     * 每个玩家已交给后台收尾、还没在主线程登记的新内容字节 / 曲目数（G9-I4）。
     *
     * <p>Done 先把会话从 {@link #JOBS} 摘掉、后台收尾完成前又还没进曲库，这段窗口里
     * 只看目录用量会让同一玩家在同 tick 再 Query 时绕开每人配额；所以按玩家记在途，
     * Query / Done 复核 / applyFinalized 三处都要把它算进去。
     */
    private static final Map<UUID, Long> FINALIZING_BYTES_BY_PLAYER = new HashMap<UUID, Long>();
    private static final Map<UUID, Integer> FINALIZING_TRACKS_BY_PLAYER =
        new HashMap<UUID, Integer>();

    /**
     * Done 已收下、后台探测（finish 校验 + 目标事实读取）还没回主线程应用的那一段在途。
     *
     * <p>与 finalizing 分开记，保持 finalizingBytes 口径与既有反射断言不变；但全局 pending 与
     * 每人配额都必须把它算进去，否则同 tick Done 后立刻 Query 仍会绕过 200 MiB / 50 首（G9-I4）。
     */
    private static long probingBytes;
    private static final Map<UUID, Long> PROBING_BYTES_BY_PLAYER = new HashMap<UUID, Long>();
    private static final Map<UUID, Integer> PROBING_TRACKS_BY_PLAYER = new HashMap<UUID, Integer>();
    /** 正在后台探测的上传现场（重置时据此标记作废，防止迟到的探测任务继续碰盘/排结果）。 */
    private static final List<Job> PROBING_JOBS = new ArrayList<Job>();

    /**
     * 已交给后台收尾、结果还没在主线程应用的任务现场（重置时标记 abandoned；
     * 直接调用 UploadStore.reset() 的单测不一定推进统一代次，借此仍能丢弃迟到结果）。
     */
    private static final List<FinalizeJob> ACTIVE_FINALIZE = new ArrayList<FinalizeJob>();

    /** 主线程按 UUID 找在线玩家（回执收件人）；单测可注入空实现，避免依赖 Forge 运行态。 */
    interface PlayerFinder {
        EntityPlayerMP find(UUID uuid);
    }

    /** 单测注入玩家查找口子（传 null 恢复真实实现）；实现在 UploadReceipts。 */
    static void setPlayerFinderForTest(PlayerFinder finder) {
        UploadReceipts.setPlayerFinderForTest(finder);
    }

    /** 回执发送口子（单测可注入捕获器，检查回执码与文案，不依赖在线玩家与 Forge 网络）。 */
    interface ReplySink {
        void send(EntityPlayerMP player, PacketUploadReply reply, int token);
    }

    static void setReplySinkForTest(ReplySink sink) {
        UploadReceipts.setReplySinkForTest(sink);
    }

    static final int FINALIZE_OK = 0;
    static final int FINALIZE_NOT_OGG = 1;
    static final int FINALIZE_IO_ERROR = 2;
    /** 后台收尾发现会话代次已变：什么都没做 / 结果必须丢弃。 */
    static final int FINALIZE_STALE = 3;

    /** 后台收尾任务提交时拍下的上下文（之后只在后台读、主线程登记时读）。 */
    private static final class FinalizeJob {
        final int epoch;
        final TrackId id;
        final String name;
        final long totalBytes;
        final String playerName;
        final UUID playerUuid;
        final long addedAt;
        final boolean freshContent;
        final int token;
        final File part;
        final File target;
        /** 重置时置位：迟到的后台收尾任务不再移盘、不再排结果。 */
        volatile boolean abandoned;

        FinalizeJob(int epoch, TrackId id, String name, long totalBytes, String playerName,
                    UUID playerUuid, long addedAt, boolean freshContent, int token,
                    File part, File target) {
            this.epoch = epoch;
            this.id = id;
            this.name = name;
            this.totalBytes = totalBytes;
            this.playerName = playerName;
            this.playerUuid = playerUuid;
            this.addedAt = addedAt;
            this.freshContent = freshContent;
            this.token = token;
            this.part = part;
            this.target = target;
        }
    }

    /** 后台收尾对盘上文件做的事的结果（纯 IO；单测直接调 {@link #finalizeUploadFile}）。 */
    static final class FileResult {
        final int outcome;
        final Codec codec;
        final long durationMs;
        final IOException error;
        /** 这次收尾是否把临时文件移成了目标实体（配额回滚时只有自己移出来的才能删）。 */
        final boolean movedTarget;

        FileResult(int outcome, Codec codec, long durationMs, IOException error) {
            this(outcome, codec, durationMs, error, false);
        }

        FileResult(int outcome, Codec codec, long durationMs, IOException error,
                   boolean movedTarget) {
            this.outcome = outcome;
            this.codec = codec;
            this.durationMs = durationMs;
            this.error = error;
            this.movedTarget = movedTarget;
        }
    }

    private static final class Finalized {
        final FinalizeJob job;
        final FileResult result;

        Finalized(FinalizeJob job, FileResult result) {
            this.job = job;
            this.result = result;
        }
    }

    private UploadStore() {
    }

    /**
     * 上传收尾的磁盘部分（后台线程 / 单测直接调）：验页头 → 移动到 store/<id>.ogg →
     * 从实体解析编码与时长。**不碰任何索引 / 内存状态**。
     */
    static FileResult finalizeUploadFile(File part, File target, long totalBytes) {
        return finalizeUploadFile(part, target, totalBytes, ServerSessionEpoch.current());
    }

    private static FileResult staleFinalize(boolean movedTarget) {
        return new FileResult(FINALIZE_STALE, Codec.UNKNOWN, 0L, null, movedTarget);
    }

    /**
     * 带会话代次的上传收尾（决策 DN）：校验 / 创建目录 / 移入 store/ / 移动后测量各点复核代次；
     * 旧代次不移动残片、不触发 {@link StoreFiles#noteRosterChanged()}，直接返回 {@link #FINALIZE_STALE}。
     */
    static FileResult finalizeUploadFile(File part, File target, long totalBytes, int epoch) {
        if (!ServerSessionEpoch.isCurrent(epoch)) {
            return staleFinalize(false);
        }
        // 判据与处置收在 CatalogAdmission（决策 DK）：上传入口只有认得出才收，**读不到也拒收**——
        // 残片是我们自己在写的，读不出来说明这次上传已经坏了（磁盘满 / 传输截断），
        // 留着只会变成下一份残片的同名冲突。
        String rejectWhy = CatalogAdmission.uploadRejectReason(part);
        if (!ServerSessionEpoch.isCurrent(epoch)) {
            return staleFinalize(false);
        }
        if (rejectWhy != null) {
            part.delete();
            Log.warn("upload reject name=" + part.getName() + " why=" + rejectWhy);
            return new FileResult(FINALIZE_NOT_OGG, Codec.UNKNOWN, 0L, null);
        }
        boolean movedTarget = false;
        try {
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                return staleFinalize(false);
            }
            File dir = target.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                throw new IOException("cannot create store dir: " + dir);
            }
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                return staleFinalize(false);
            }
            if (target.isFile() && target.length() == totalBytes) {
                // 同一份内容别人刚传完（或两次上传撞在一起）：目标已经在，直接丢掉临时文件。
                // **不要 REPLACE_EXISTING**：目标可能正被别人的下载读着，Windows 上替换会失败
                if (!ServerSessionEpoch.isCurrent(epoch)) {
                    return staleFinalize(false);
                }
                part.delete();
            } else {
                // 移入 store/ 前最后复核一次：旧代次绝不移动残片、绝不推进名册版本
                if (!ServerSessionEpoch.isCurrent(epoch)) {
                    return staleFinalize(false);
                }
                try {
                    Files.move(part.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    if (!ServerSessionEpoch.isCurrent(epoch)) {
                        return staleFinalize(false);
                    }
                    part.delete();
                    throw e;
                }
                movedTarget = true;
                if (ServerSessionEpoch.isCurrent(epoch)) {
                    StoreFiles.noteRosterChanged();
                }
                if (!ServerSessionEpoch.isCurrent(epoch)) {
                    // 移入后会话已换：不再登记、不再动名册（旧实体留给孤儿清扫）
                    return staleFinalize(true);
                }
                // 落地之后再量一次：盘满 / 配额 / 网络盘截断都可能让"移动成功但只有半截"
                if (target.length() != totalBytes) {
                    long actual = target.length();
                    // 半截实体留在 store/ 里会被后续流程当成完整曲目：先删掉再报错，
                    // 并记下删没删掉（删不掉时盘上仍有同名残体，排障要看这一行）
                    boolean deleted = target.delete();
                    Log.warn("upload finalize truncated name=" + target.getName()
                        + " actual=" + actual + "/" + totalBytes
                        + " target=" + (deleted ? "deleted" : "delete_failed!"));
                    throw new IOException("entity truncated after move: "
                        + actual + "/" + totalBytes);
                }
            }
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                return staleFinalize(movedTarget);
            }
            Codec codec = OggCodec.detect(target);
            long durationMs = OggDuration.durationMsOf(target);
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                return staleFinalize(movedTarget);
            }
            return new FileResult(FINALIZE_OK, codec, durationMs, null, movedTarget);
        } catch (IOException e) {
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                return staleFinalize(movedTarget);
            }
            part.delete();
            return new FileResult(FINALIZE_IO_ERROR, Codec.UNKNOWN, 0L, e);
        } catch (RuntimeException e) {
            if (!ServerSessionEpoch.isCurrent(epoch)) {
                return staleFinalize(movedTarget);
            }
            part.delete();
            Log.error("upload finalize failed target=" + target.getAbsolutePath(), e);
            return new FileResult(FINALIZE_IO_ERROR, Codec.UNKNOWN, 0L,
                new IOException(e.toString(), e));
        }
    }

    /**
     * 临时文件：store/<id>.<owner8>.<会话号>.ogg.part。
     *
     * <p><b>为什么带上传者</b>：只按内容哈希命名时，两个玩家同时传同一首歌会落到同一个 .part
     * 上——一个 begin() 会先 delete() 对方的文件再 setLength(0)，先完成的那次还会把
     * 对方正在写的文件 move 走：Windows 上那个 move 会因句柄占用失败（先完成的人拿到莫名其妙的
     * IO_ERROR），Linux 上则让另一方最后收尾时找不到自己的残片（拿到 NOT_OGG）。内容本身不会错
     * （同一个 id 就是同一份字节），坏的是两个人的回话。
     *
     * <p><b>为什么带会话号</b>：同玩家同内容重复 Query 会重建残片；固定路径时旧 FinalizeJob
     * 迟到运行会移动 / 删除新会话刚写的残片（G9-S14）。会话号每次 Query 递增，旧任务只碰旧文件。
     *
     * <p>取前 8 位十六进制 = 32 bit：**理论上有碰撞，只是概率低到不值得为它把文件名拉长一倍**
     * （同一时刻在传的人个位数，生日碰撞在 2^16 量级才需要担心）。真撞上了，最坏也是"两次上传
     * 互相踩残片"，内容校验仍会把关。
     */
    public static File partFile(TrackId id, UUID owner, long session) {
        String who = owner == null ? "unknown0" : owner.toString().replace("-", "").substring(0, 8);
        return new File(CatalogStore.audioDir(),
            id.hex() + "." + who + "." + Long.toString(session, 36) + PART_SUFFIX);
    }

    // ------------------------------------------------------------------ 后台任务提交与执行（不得取类锁）

    /** 上传队列的调度口子（单测注入）：兼容既有测试里的 UploadStore.TaskQueue 形状。 */
    interface TaskQueue extends UploadIoQueue.TaskQueue {
    }

    static void setTaskQueueForTest(TaskQueue queue) {
        UploadIoQueue.setTaskQueueForTest(queue);
    }

    private static void safeAbort(UploadSession session) {
        try {
            session.abort();
        } catch (RuntimeException e) {
            // 清理任务异常不能带走队列：残片留给孤儿清扫
            Log.warn("upload abort failed", e);
        }
    }

    /** 静默清理：取消 / 被顶掉 / 超时 / 重置时关句柄删残片，不产生回执或日志。 */
    private static void scheduleAbortQuietly(final Job job) {
        try {
            UploadIoQueue.submit(new Runnable() {
                @Override
                public void run() {
                    safeAbort(job.session);
                }
            });
        } catch (RuntimeException e) {
            Log.warn("upload cleanup schedule failed", e);
        }
    }

    /**
     * 主线程入口同步判定的中止（wrong-id / chunk-rate）：先从表里摘掉再让 IO 线程删残片，
     * 删完把结果事件交回 tick 记日志并回 ABORTED。
     */
    private static void abortAsync(final Job job, final String reason) {
        if (JOBS.get(job.uuid) == job) {
            JOBS.remove(job.uuid);
        }
        job.abandoned = true;
        try {
            UploadIoQueue.submit(new Runnable() {
                @Override
                public void run() {
                    safeAbort(job.session);
                    if (!ServerSessionEpoch.isCurrent(job.epoch)) {
                        return;
                    }
                    EVENTS.add(new AbortedEvent(job, reason));
                }
            });
        } catch (RuntimeException e) {
            if (ServerSessionEpoch.isCurrent(job.epoch)) {
                EVENTS.add(new AbortedEvent(job, reason));
            }
        }
    }

    private static void scheduleBegin(final Job job) {
        final int epoch = job.epoch;
        UploadIoQueue.submit(new Runnable() {
            @Override
            public void run() {
                if (job.abandoned || !ServerSessionEpoch.isCurrent(epoch)) {
                    return;
                }
                boolean ok;
                try {
                    ok = job.session.begin();
                } catch (RuntimeException e) {
                    ok = false;
                }
                if (!ok) {
                    safeAbort(job.session);
                    if (job.abandoned || !ServerSessionEpoch.isCurrent(epoch)) {
                        return;
                    }
                    EVENTS.add(new BeginDoneEvent(job, false));
                    return;
                }
                if (job.abandoned || !ServerSessionEpoch.isCurrent(epoch)) {
                    safeAbort(job.session);
                    return;
                }
                EVENTS.add(new BeginDoneEvent(job, true));
            }
        });
    }

    private static void scheduleChunk(final Job job, final int index, final byte[] data) {
        UploadIoQueue.submit(new Runnable() {
            @Override
            public void run() {
                if (job.abandoned || !ServerSessionEpoch.isCurrent(job.epoch)) {
                    return;
                }
                boolean accepted;
                try {
                    accepted = job.session.accept(index, data);
                } catch (RuntimeException e) {
                    accepted = false;
                }
                if (accepted) {
                    return;
                }
                job.abandoned = true;
                safeAbort(job.session);
                if (!ServerSessionEpoch.isCurrent(job.epoch)) {
                    return;
                }
                EVENTS.add(new AbortedEvent(job, "chunk#" + index));
            }
        });
    }

    private static void scheduleDoneProbe(final Job job, final File target, final File musicFile) {
        final int epoch = job.epoch;
        UploadIoQueue.submit(new Runnable() {
            @Override
            public void run() {
                if (job.abandoned) {
                    safeAbort(job.session);
                    return;
                }
                UploadSession.Result result;
                try {
                    result = job.session.finish();
                } catch (RuntimeException e) {
                    safeAbort(job.session);
                    if (ServerSessionEpoch.isCurrent(epoch) && !job.abandoned) {
                        EVENTS.add(new DoneProbeEvent(job, UploadSession.Result.NOT_OPEN, 0L,
                            false, 0L, false, target));
                    }
                    return;
                }
                long received = job.session.received();
                if (result != UploadSession.Result.OK) {
                    if (ServerSessionEpoch.isCurrent(epoch) && !job.abandoned) {
                        EVENTS.add(new DoneProbeEvent(job, result, received,
                            false, 0L, false, target));
                    }
                    return;
                }
                if (!ServerSessionEpoch.isCurrent(epoch) || job.abandoned) {
                    // 旧代次：不测目标、不发结果；残片已关闭（与 finalizeUploadFile 旧代次口径一致）
                    return;
                }
                boolean targetIsFile = target.isFile();
                long targetLength = targetIsFile ? target.length() : 0L;
                boolean musicIsFile = musicFile.isFile();
                if (!ServerSessionEpoch.isCurrent(epoch) || job.abandoned) {
                    return;
                }
                EVENTS.add(new DoneProbeEvent(job, result, received,
                    targetIsFile, targetLength, musicIsFile, target));
            }
        });
    }

    /** 后台收尾线程体（只由 UploadIoQueue 调用）：校验 / 移动 / 读页头解析，结果交回 FINISHED。 */
    private static void runFinalize(final FinalizeJob finalJob) {
        if (finalJob.abandoned || !ServerSessionEpoch.isCurrent(finalJob.epoch)) {
            // 旧会话 / 已作废：不碰盘、不排结果（旧代次副作用一律丢弃）
            return;
        }
        FileResult result;
        try {
            result = finalizeUploadFile(finalJob.part, finalJob.target,
                finalJob.totalBytes, finalJob.epoch);
        } catch (Throwable t) {
            if (finalJob.abandoned || !ServerSessionEpoch.isCurrent(finalJob.epoch)) {
                return;
            }
            // 任务异常必须自己吞掉并交结果：漏一条，这个上传的客户端只能等到超时
            Log.warn("upload finalize crashed id=" + finalJob.id.shortHex(), t);
            finalJob.part.delete();
            result = new FileResult(FINALIZE_IO_ERROR, Codec.UNKNOWN, 0L,
                new IOException(t.toString(), t));
        }
        if (finalJob.abandoned || result.outcome == FINALIZE_STALE
            || !ServerSessionEpoch.isCurrent(finalJob.epoch)) {
            return;
        }
        if (result.outcome == FINALIZE_NOT_OGG) {
            Log.warn("upload not-ogg id=" + finalJob.id.shortHex()
                + " name=" + finalJob.name + " by=" + finalJob.playerName);
        } else if (result.outcome == FINALIZE_IO_ERROR) {
            Log.error("upload move failed id=" + finalJob.id.shortHex(), result.error);
        }
        FINISHED.add(new Finalized(finalJob, result));
    }

    /**
     * Done 收尾复核后被拒（存储满 / 配额超）：后台删掉残片，删完把日志与回执事件交回 tick。
     * 无论删除成败都要回话——客户端不能因为清理失败而一直等。
     */
    private static void rejectDone(final Job job, final String warnLine,
                                   final PacketUploadReply reply) {
        final int epoch = job.epoch;
        try {
            UploadIoQueue.submit(new Runnable() {
                @Override
                public void run() {
                    safeAbort(job.session);
                    if (!ServerSessionEpoch.isCurrent(epoch)) {
                        return;
                    }
                    EVENTS.add(new RejectedReplyEvent(job, warnLine, reply));
                }
            });
        } catch (RuntimeException e) {
            if (ServerSessionEpoch.isCurrent(epoch)) {
                EVENTS.add(new RejectedReplyEvent(job, warnLine, reply));
            }
        }
    }

    private static void scheduleCancelAbort(final Job job) {
        final int epoch = job.epoch;
        try {
            UploadIoQueue.submit(new Runnable() {
                @Override
                public void run() {
                    safeAbort(job.session);
                    // 日志按**实际结果**写：abort 里的 delete 可能失败（句柄没关、盘只读），
                    // 无条件写 part=deleted 会让人在排查残片时先怀疑自己看错了文件
                    boolean gone = !job.session.part().exists();
                    long received = job.session.received();
                    if (!ServerSessionEpoch.isCurrent(epoch)) {
                        return;
                    }
                    EVENTS.add(new CanceledEvent(job, gone, received));
                }
            });
        } catch (RuntimeException e) {
            if (ServerSessionEpoch.isCurrent(epoch)) {
                EVENTS.add(new CanceledEvent(job, false, job.session.received()));
            }
            Log.warn("upload cleanup schedule failed", e);
        }
    }

    // ------------------------------------------------------------------ 事件（只在 tick 主线程应用）

    private static void applyEvents() {
        UploadEvent event;
        while ((event = EVENTS.poll()) != null) {
            try {
                event.apply();
            } catch (RuntimeException e) {
                // 一条事件应用失败不能中断同拍其余条目的回执与登记（G9-S10）
                Log.warn("upload event apply failed", e);
            }
        }
    }

    private static final class BeginDoneEvent implements UploadEvent {
        final Job job;
        final boolean ok;

        BeginDoneEvent(Job job, boolean ok) {
            this.job = job;
            this.ok = ok;
        }

        @Override
        public void apply() {
            if (!ServerSessionEpoch.isCurrent(job.epoch)) {
                return;
            }
            if (JOBS.get(job.uuid) != job || job.canceled || job.abandoned) {
                return;
            }
            if (!ok) {
                JOBS.remove(job.uuid);
                job.abandoned = true;
                job.canceled = true;
                Log.error("upload begin failed id=" + job.session.expected().shortHex()
                    + " part=" + job.session.part().getAbsolutePath());
                UploadReceipts.send(UploadReceipts.find(job.uuid),
                    UploadReceipts.ioError(), job.token);
                return;
            }
            job.ready = true;
            job.lastTick = tick;
            UploadReceipts.send(UploadReceipts.find(job.uuid),
                UploadReceipts.accept(), job.token);
            Log.info("upload accept name=" + job.session.name()
                + " id=" + job.session.expected().shortHex()
                + " bytes=" + job.session.totalBytes()
                + " chunks=" + job.session.chunkCount() + " by=" + job.playerName);
        }
    }

    private static final class DoneProbeEvent implements UploadEvent {
        final Job job;
        final UploadSession.Result result;
        final long received;
        final boolean targetIsFile;
        final long targetLength;
        final boolean musicIsFile;
        final File target;

        DoneProbeEvent(Job job, UploadSession.Result result, long received,
                       boolean targetIsFile, long targetLength, boolean musicIsFile, File target) {
            this.job = job;
            this.result = result;
            this.received = received;
            this.targetIsFile = targetIsFile;
            this.targetLength = targetLength;
            this.musicIsFile = musicIsFile;
            this.target = target;
        }

        @Override
        public void apply() {
            if (!ServerSessionEpoch.isCurrent(job.epoch)) {
                return;
            }
            if (!UploadVerdict.eventActive(job.abandoned, job.canceled)) {
                return;
            }
            removeProbingJob(job);
            long totalBytes = job.session.totalBytes();
            endProbing(job.uuid, totalBytes);
            EntityPlayerMP player = UploadReceipts.find(job.uuid);
            TrackId id = job.session.expected();
            if (result == UploadSession.Result.SHORT) {
                // finish() 已经删了残片；这里只需要说清"差多少"
                Log.warn("upload short id=" + id.shortHex() + " by=" + job.playerName);
                UploadReceipts.send(player, UploadReceipts.shortReply(received, totalBytes),
                    job.token);
                return;
            }
            if (result == UploadSession.Result.HASH_MISMATCH) {
                Log.warn("upload hash mismatch id=" + id.shortHex() + " by=" + job.playerName);
                UploadReceipts.send(player, UploadReceipts.hashMismatch(), job.token);
                return;
            }
            if (result != UploadSession.Result.OK) {
                UploadReceipts.send(player, UploadReceipts.ioError(), job.token);
                return;
            }
            String finalName = job.session.name();
            File part = job.session.part();
            // 落盘之前先看三处：任何一处已经有这份内容，这次就不是"新提交"，归属保留原样
            // （含"上次删除只删干净了两处"的残留——那份内容不是他带来的）
            boolean alreadyStored = targetIsFile && targetLength == totalBytes;
            boolean catalogHad = CatalogStore.containsId(id);
            boolean fresh = SubmissionRule.isFresh(catalogHad, targetIsFile, musicIsFile);
            // 全局上限在落盘前**再复核一次**：受理（Query）到收尾（Done）之间别的会话可能已经落盘，
            // 把剩余空间用掉了。已经存在同内容实体的（下面只扔残片）不占新空间，不拦。
            if (!alreadyStored && !catalogHad) {
                long storeLimit = CatalogAdmission.storeLimitBytes();
                if (storeLimit > 0L) {
                    long storeUsed = CatalogStore.storeBytes();
                    long pending = pendingUploadBytes();
                    UploadVerdict.StoreVerdict store = UploadVerdict.checkStoreLimit(
                        alreadyStored, catalogHad, totalBytes, storeUsed, pending, storeLimit);
                    if (store.over) {
                        String warn = "upload store full name=" + finalName
                            + " id=" + id.shortHex() + " by=" + job.playerName;
                        rejectDone(job, warn, UploadReceipts.storeFull(store.usedAndPending,
                            store.limit));
                        return;
                    }
                }
            }
            // 每人配额在落盘前**按在途再复核一次**：Query 到 Done 之间同一玩家可能已有别的收尾
            // 在途 / 已登记，超限就删残片并回配额错误（G9-I4）
            if (fresh) {
                long heldBytesBase = CatalogStore.uploadedBytesOf(job.uuid.toString())
                    + finalizingBytesOf(job.uuid);
                int heldTracksBase = CatalogStore.uploadedCountOf(job.uuid.toString())
                    + finalizingTracksOf(job.uuid);
                UploadVerdict.QuotaVerdict quota = UploadVerdict.checkQuota(heldBytesBase,
                    heldTracksBase, totalBytes);
                if (quota.overBytes) {
                    String warn = "upload quota bytes name=" + finalName
                        + " id=" + id.shortHex() + " bytes=" + quota.usedBytes
                        + " by=" + job.playerName;
                    rejectDone(job, warn, UploadReceipts.quotaBytes(quota.usedBytes,
                        PER_PLAYER_BYTES));
                    return;
                }
                if (quota.overTracks) {
                    String warn = "upload quota tracks name=" + finalName
                        + " id=" + id.shortHex() + " tracks=" + quota.usedTracks
                        + " by=" + job.playerName;
                    // firstNumber 与 Query 同口径传已有数量（不含本次，AUD-S3-2 / C1-6）
                    rejectDone(job, warn, UploadReceipts.quotaTracks(
                        Math.max(0, quota.usedTracks - 1), PER_PLAYER_TRACKS));
                    return;
                }
            }
            // **校验 / 移动 / 页头解析继续交给后台 UploadIoQueue**：它们在主线程上要读 8 KB 头、
            // 移动文件、再读 8 KB + 最多 256 KB 尾算时长；多人同时收尾 / 杀软扫新文件时会卡 tick。
            // 主线程只做内存判断（是否已存在 / 归属 / 全局上限），后台成功后下一 tick 在主线程登记并回执。
            final int epoch = job.epoch;
            final long addedAt = System.currentTimeMillis();
            final FinalizeJob finalJob = new FinalizeJob(epoch, id, finalName, totalBytes,
                job.playerName, job.uuid, addedAt, fresh, job.token, part, target);
            beginFinalizing(job.uuid, totalBytes, fresh);
            finalizingBytes += totalBytes;
            ACTIVE_FINALIZE.add(finalJob);
            try {
                UploadIoQueue.submit(new Runnable() {
                    @Override
                    public void run() {
                        runFinalize(finalJob);
                    }
                });
            } catch (RuntimeException e) {
                ACTIVE_FINALIZE.remove(finalJob);
                finalJob.abandoned = true;
                finalizingBytes = Math.max(0L, finalizingBytes - totalBytes);
                endFinalizing(job.uuid, totalBytes, fresh);
                Log.error("upload finalize schedule failed id=" + id.shortHex(), e);
                scheduleAbortQuietly(job);
                UploadReceipts.send(player, UploadReceipts.ioError(), job.token);
            }
        }
    }

    private static final class AbortedEvent implements UploadEvent {
        final Job job;
        final String reason;

        AbortedEvent(Job job, String reason) {
            this.job = job;
            this.reason = reason;
        }

        @Override
        public void apply() {
            if (!ServerSessionEpoch.isCurrent(job.epoch)) {
                return;
            }
            if (JOBS.get(job.uuid) == job) {
                JOBS.remove(job.uuid);
            }
            job.abandoned = true;
            // 已在 Done 探测中的现场：探测任务见 abandoned 直接 return、不会产 DoneProbeEvent，
            // 必须在这里幂等释放探测计数（AUD-S3-1），否则 probingBytes / 每人计数永不归零。
            if (removeProbingJob(job)) {
                endProbing(job.uuid, job.session.totalBytes());
            }
            if (job.canceled) {
                return;
            }
            Log.warn("upload aborted id=" + job.session.expected().shortHex()
                + " name=" + job.session.name() + " why=" + reason + " by=" + job.playerName);
            UploadReceipts.send(UploadReceipts.find(job.uuid),
                UploadReceipts.aborted(reason), job.token);
        }
    }

    private static final class CanceledEvent implements UploadEvent {
        final Job job;
        final boolean gone;
        final long received;

        CanceledEvent(Job job, boolean gone, long received) {
            this.job = job;
            this.gone = gone;
            this.received = received;
        }

        @Override
        public void apply() {
            if (!ServerSessionEpoch.isCurrent(job.epoch)) {
                return;
            }
            Log.info("upload canceled on logout name=" + job.session.name()
                + " id=" + job.session.expected().shortHex() + " received="
                + received + "/" + job.session.totalBytes()
                + " part=" + (gone ? "deleted" : "left!") + " by=" + job.playerName);
        }
    }

    private static final class RejectedReplyEvent implements UploadEvent {
        final Job job;
        final String warnLine;
        final PacketUploadReply reply;

        RejectedReplyEvent(Job job, String warnLine, PacketUploadReply reply) {
            this.job = job;
            this.warnLine = warnLine;
            this.reply = reply;
        }

        @Override
        public void apply() {
            if (!ServerSessionEpoch.isCurrent(job.epoch)) {
                return;
            }
            Log.warn(warnLine);
            UploadReceipts.send(UploadReceipts.find(job.uuid), reply, job.token);
        }
    }

    // ------------------------------------------------------------------ 主线程入口（只做内存校验与入队）

    /** 服务端每 tick 调一次（由 {@link CatalogTicker} 带着走）：回填结果 / 事件 + 清理过期会话。 */
    public static synchronized void tick() {
        applyFinalized();
        applyEvents();
        tick++;
        Iterator<Map.Entry<UUID, Job>> it = JOBS.entrySet().iterator();
        while (it.hasNext()) {
            Job job = it.next().getValue();
            if (!UploadVerdict.sessionTimedOut(tick, job.lastTick, SESSION_TIMEOUT_TICKS)) {
                continue;
            }
            it.remove();
            job.abandoned = true;
            job.canceled = true;
            scheduleAbortQuietly(job);
            Log.warn("upload timeout name=" + job.session.name()
                + " id=" + job.session.expected().shortHex() + " received="
                + job.session.received() + "/" + job.session.totalBytes() + " by=" + job.playerName);
            UploadReceipts.replyRaw(job.uuid, PacketUploadReply.NO_SESSION, job.token);
        }
        // 这张表只按"发过残片的 UUID"增长，长期运行的服会一直堆着（一人一个 Long）。
        // 超阈值时按"上次提示早于 5 分钟"淘汰一遍：那个人现在再发残片，顶多多一句提示。
        UploadReceipts.pruneWarned(tick);
    }

    /**
     * 玩家下线：**进行中的上传直接作废，半截 .part 交给上传 IO 队列删**（他的客户端已经发不出片了）。
     *
     * <p>这是服务端唯一一条"取消上传"的路（对应客户端的 Uploader.reset）：下线的同一条
     * 事件里把会话从表里摘掉、标记作废并入队清理，客户端重进后必须从头传。没有超时以外第二条路——
     * 超时（{@link #SESSION_TIMEOUT_TICKS}）不是"取消"，是"这个玩家不见了"的兜底。
     */
    public static synchronized void cancel(UUID uuid) {
        if (uuid == null) {
            return;
        }
        Job job = JOBS.remove(uuid);
        if (job != null) {
            job.abandoned = true;
            job.canceled = true;
            scheduleCancelAbort(job);
        }
        UploadReceipts.forgetWarned(uuid);
    }

    // ------------------------------------------------------------------ 生命周期

    /**
     * 服务端关停：**所有进行中的上传一律作废**，半截 .part 交给上传 IO 队列删。
     *
     * <p>与 {@link #cancel} 同一个道理（客户端已经发不出来了），区别只是"所有人"而不是"某个人"。
     * 不做这一步的后果不是丢数据——上传本来就不支持续传——而是**盘上留一堆残片**，而且
     * JOBS 里的 {@link Job} 还握着打开的文件句柄：进程不退出（单人存档退出后回到主菜单）
     * 时这些句柄不释放，Windows 上会阻止同名 .part 被删除/覆盖，下一次进存档就会看到
     * "上传一开始就 IO_ERROR"。
     *
     * <p>剩下的残片由下一次 {@link CatalogStore#sweepOrphans(String)}（启动 / 玩家进出时跑）
     * 挪进 rejected/，所以这里删失败也不致命。
     *
     * <p>统一会话代次已由会话重置入口（ServerState.reset / CatalogPersistence.reset）推进；
     * 这里只清状态并把清理任务交给 UploadIoQueue——锁内不做任何文件 IO。
     *
     * @return 作废的会话数（只为日志/测试）
     */
    public static synchronized int reset() {
        int count = JOBS.size();
        for (Job job : JOBS.values()) {
            job.abandoned = true;
            job.canceled = true;
            scheduleAbortQuietly(job);
        }
        JOBS.clear();
        for (int i = 0; i < PROBING_JOBS.size(); i++) {
            Job probing = PROBING_JOBS.get(i);
            probing.abandoned = true;
            probing.canceled = true;
        }
        PROBING_JOBS.clear();
        UploadReceipts.clearWarned();
        // 换世界 / 关停：清掉旧结果队列（旧后台任务的副作用按代次与 abandoned 丢弃）
        EVENTS.clear();
        FINISHED.clear();
        for (int i = 0; i < ACTIVE_FINALIZE.size(); i++) {
            ACTIVE_FINALIZE.get(i).abandoned = true;
        }
        ACTIVE_FINALIZE.clear();
        finalizingBytes = 0L;
        FINALIZING_BYTES_BY_PLAYER.clear();
        FINALIZING_TRACKS_BY_PLAYER.clear();
        probingBytes = 0L;
        PROBING_BYTES_BY_PLAYER.clear();
        PROBING_TRACKS_BY_PLAYER.clear();
        tick = 0L;
        if (count > 0) {
            Log.info("upload reset sessions=" + count + " (server stopping)");
        }
        return count;
    }

    // ------------------------------------------------------------------ 三个入口

    /** 第一步：收不收？受理后建残片的磁盘动作交给 UploadIoQueue，ACCEPT 由 tick 应用结果时发送。 */
    public static synchronized void onQuery(EntityPlayerMP player, PacketUploadQuery message) {
        String playerName = player.getName();
        UUID uuid = player.getUniqueID();
        // 这条询问的关联标识：**连拒绝也要带回去**。拒绝发生在会话建立之前，若不带上，
        // 客户端就分不清这句"名字被占"是刚才那首的还是十秒前那首的（见 PacketUploadQuery#token）
        int token = message.token();
        // 一次询问要建一个 .part 文件、还要打一行 INFO。这条路没有限速的话，改过的客户端
        // 一条包就能换一次小文件创建/删除 + 一行日志（见 ChunkBudget.QUERIES_PER_TICK）。
        // **静默丢弃**：回任何一句都会让客户端立刻重问，反而更糟；它自己有超时路径
        if (!ChunkBudget.allowQuery(uuid)) {
            return;
        }
        // 基线没读出来：现在收下这一份也登记不了——写入被 CatalogStore 禁着，传完就是
        // "传成功了但列表里没有"。直接拒，客户端会显示失败并可重试；服务端每 5 秒重试一次读盘
        if (!CatalogStore.isTrusted()) {
            UploadReceipts.send(player, UploadReceipts.ioError(), token);
            Log.warn("upload refused (catalog unreadable) name=" + message.trackName()
                + " by=" + playerName);
            return;
        }

        TrackId id = message.trackId();
        if (id == null) {
            UploadReceipts.send(player, UploadReceipts.badName(message.rawId()), token);
            return;
        }
        String name = message.trackName();
        // 清洗后必须与原值完全相同：否则 ../x.ogg 会被"清洗成"另一个合法名字，等于绕过检查
        if (!UploadVerdict.validName(name)) {
            UploadReceipts.send(player, UploadReceipts.badName(name), token);
            return;
        }
        long total = message.totalBytes();
        if (!UploadVerdict.positiveBytes(total)) {
            UploadReceipts.send(player, UploadReceipts.empty(), token);
            return;
        }
        // 本服单文件上限 = min(协议 32 MiB, 投放口总上限)：管理员把总上限配得比 32 MiB 还小时，
        // 收下来也放不进投放口，不如在这里就拒（U4：拒绝要给提交者看，回执里带服务端的真实上限）
        long singleFileLimit = CatalogAdmission.singleFileLimit();
        if (UploadVerdict.overSingleFileLimit(total, singleFileLimit)) {
            UploadReceipts.send(player, UploadReceipts.tooLarge(singleFileLimit), token);
            return;
        }

        CatalogStore.requestEnsureScannedAsync();
        // 幂等判定统一走 CatalogWrites（U56）：
        // ① 已经有这份内容：不重复收。名字不同也**不改名**（别人可能正引用着旧名字）
        // ② 名字被别的**内容**占着：玩家永远分不清播的是哪首，直接拒（决策 O）
        CatalogWrites.State state = CatalogWrites.decide(id, name);
        if (state == CatalogWrites.State.ALREADY_PRESENT
            || state == CatalogWrites.State.SAME_CONTENT_OTHER_NAME) {
            TrackEntry existing = CatalogStore.entryOf(id);
            UploadReceipts.send(player, existing.name().equals(name)
                ? UploadReceipts.duplicate(existing.name())
                : UploadReceipts.duplicateOtherName(existing.name()),
                token);
            Log.debug("upload dup name=" + name + " id=" + id.shortHex()
                + " existing=" + existing.name() + " by=" + playerName);
            return;
        }
        if (state == CatalogWrites.State.NAME_TAKEN) {
            TrackId nameOwner = CatalogStore.idOf(name);
            UploadReceipts.send(player, UploadReceipts.nameTaken(nameOwner.shortHex()), token);
            return;
        }
        // 投放口里已有同名原件（哪怕还没登记）：上传不能用这个名字，否则上传先完成、扫描随后
        // 登记同名投放口内容时会把它顶掉，客户端已收到的 DONE 变成假成功（G9-S13）。
        // 还没算出 id 可以填，text 用占位符，仅作提示。
        if (CatalogStore.dropNamePending(name)) {
            UploadReceipts.send(player, UploadReceipts.nameTaken("-"), token);
            Log.debug("upload name pending in drop name=" + name + " id=" + id.shortHex()
                + " by=" + playerName);
            return;
        }
        // **删除账本的第二次比对**（服务端权威）：客户端传之前先用自己那份镜像问过玩家了，
        // 但它可能落后 10 秒——刚删掉的那首，客户端还以为是"没上传过"。这里再拦一次，
        // 拦下来不是拒绝，是"让客户端去问一句，然后把 confirmed 带回来"。
        if (!message.confirmed() && CatalogStore.isDeleted(id)) {
            UploadReceipts.send(player, UploadReceipts.needConfirm(name), token);
            Log.debug("upload needs confirm name=" + name + " id=" + id.shortHex()
                + " by=" + playerName);
            return;
        }
        // 全局上限**先判**：服务端爆盘比"你的配额满了"更根本，先回它才不至于让人换个账号再试。
        // 除索引里已有的曲库占用外，还要算上**在途上传会话**（已受理、尚未落盘的字节）：
        // 只算已登记的话，N 个人同时传就能超卖约 (N-1)×32 MiB。同一玩家重问时旧会话会被顶掉，
        // 所以不计他自己的那一份。
        long storeLimit = CatalogAdmission.storeLimitBytes();
        if (storeLimit > 0L) {
            long storeUsed = CatalogStore.storeBytes();
            long pending = pendingUploadBytes();
            Job running = JOBS.get(uuid);
            if (running != null) {
                pending = Math.max(0L, pending - running.session.totalBytes());
            }
            UploadVerdict.StoreVerdict store = UploadVerdict.checkStoreLimit(false, false,
                total, storeUsed, pending, storeLimit);
            if (store.over) {
                UploadReceipts.send(player, UploadReceipts.storeFull(store.usedAndPending,
                    store.limit), token);
                return;
            }
        }
        // 每人配额要把**后台收尾中的在途**与**Done 探测中的在途**算进去（G9-I4）：
        // Done 之后、登记之前目录里还看不到这一首，只看目录用量会让同一玩家在同 tick 再问一次就超卖
        long used = CatalogStore.uploadedBytesOf(uuid.toString()) + finalizingBytesOf(uuid)
            + probingBytesOf(uuid);
        int count = CatalogStore.uploadedCountOf(uuid.toString()) + finalizingTracksOf(uuid)
            + probingTracksOf(uuid);
        UploadVerdict.QuotaVerdict quota = UploadVerdict.checkQuota(used, count, total);
        if (quota.overBytes) {
            UploadReceipts.send(player, UploadReceipts.quotaBytes(quota.usedBytes,
                PER_PLAYER_BYTES), token);
            return;
        }
        if (quota.overTracks) {
            UploadReceipts.send(player, UploadReceipts.quotaTracks(count,
                PER_PLAYER_TRACKS), token);
            return;
        }

        // 同一玩家又开了一次：旧的直接作废（残片交给 IO 队列删掉），不留两份半截文件
        Job previous = JOBS.remove(uuid);
        if (previous != null) {
            previous.abandoned = true;
            previous.canceled = true;
            scheduleAbortQuietly(previous);
        }
        long partSession = PART_SESSION.incrementAndGet();
        UploadSession session = new UploadSession(id, name, total,
            partFile(id, uuid, partSession));
        Job job = new Job(session, uuid, playerName, tick, token, ServerSessionEpoch.current());
        JOBS.put(uuid, job);
        try {
            scheduleBegin(job);
        } catch (RuntimeException e) {
            if (JOBS.get(uuid) == job) {
                JOBS.remove(uuid);
            }
            job.abandoned = true;
            job.canceled = true;
            Log.error("upload begin failed id=" + id.shortHex()
                + " part=" + session.part().getAbsolutePath(), e);
            UploadReceipts.send(player, UploadReceipts.ioError(), token);
        }
    }

    /** 第二步：收一片。跳号/超长/写盘失败都中止整次上传（写盘与摘要交给 UploadIoQueue）。 */
    public static synchronized void onChunk(EntityPlayerMP player, PacketUploadChunk message) {
        UUID uuid = player.getUniqueID();
        Job job = JOBS.get(uuid);
        if (!UploadVerdict.sessionUsable(job != null, job != null && job.ready,
            job != null && job.abandoned)) {
            UploadReceipts.warnNoSession(uuid, player, message.rawId(), tick);
            return;
        }
        TrackId id = message.trackId();
        if (!UploadVerdict.sameTrack(id, job.session.expected())) {
            abortAsync(job, "wrong-id");
            return;
        }
        // 每片都会落一次盘，所以按玩家每 tick 限个数（见 ChunkBudget）。正常客户端自己按
        // 4 片/tick 发，永远碰不到这个上限；改过的客户端按网络速度推，这条就是唯一的闸。
        // 超额直接中止：留着会话只会让下一 tick 继续推，反复"推了又丢"更难排查
        if (!ChunkBudget.allowUpload(uuid)) {
            abortAsync(job, "chunk-rate");
            return;
        }
        job.lastTick = tick;
        final int index = message.index();
        final byte[] data = message.data();
        try {
            scheduleChunk(job, index, data);
        } catch (RuntimeException e) {
            abortAsync(job, "chunk#" + index);
        }
    }

    /** 第三步：收尾。复核字节数与摘要、探测目标事实都在 UploadIoQueue，主线程由 tick 应用结果。 */
    public static synchronized void onDone(EntityPlayerMP player, PacketUploadDone message) {
        UUID uuid = player.getUniqueID();
        Job job = JOBS.get(uuid);
        if (!UploadVerdict.sessionUsable(job != null, job != null && job.ready,
            job != null && job.abandoned)) {
            UploadReceipts.warnNoSession(uuid, player, message.rawId(), tick);
            return;
        }
        // **收尾必须对得上号**：先看这条 Done 说的是不是当前这一份。
        // 无条件 JOBS.remove(uuid) 的话，上一首超时之后才到的 Done 会把**当前那一份**连会话带
        // 残片一起收掉（finish 拿到 SHORT 就把 B 判死），而它自己那首早就没会话了。
        // onChunk 一直有这个校验（错了就 abort），onDone 漏了。
        TrackId claimed = message.trackId();
        if (!UploadVerdict.sameTrack(claimed, job.session.expected())) {
            Log.warn("upload done for stale session id="
                + (claimed == null ? message.rawId() : claimed.shortHex())
                + " current=" + job.session.expected().shortHex()
                + " name=" + job.session.name() + " by=" + job.playerName);
            // 旧会话（A 的 Done 在 B 活跃后到达）直接丢弃：不能拿当前活跃 job B 的 token 回
            // noSession，否则客户端 B 会按 token==当前 把它当成自己的失败（AUD-S3-3）；也不回
            // token=0（老客户端按「0 一律按当前」更糟）。A 早已不是当前任务，静默丢弃即可。
            return;
        }
        JOBS.remove(uuid);
        TrackId id = job.session.expected();
        long totalBytes = job.session.totalBytes();
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        File musicFile = new File(CatalogStore.musicDir(), job.session.name());
        beginProbing(job.uuid, totalBytes);
        PROBING_JOBS.add(job);
        try {
            scheduleDoneProbe(job, target, musicFile);
        } catch (RuntimeException e) {
            removeProbingJob(job);
            endProbing(job.uuid, totalBytes);
            job.abandoned = true;
            job.canceled = true;
            Log.error("upload finalize schedule failed id=" + id.shortHex(), e);
            scheduleAbortQuietly(job);
            UploadReceipts.send(player, UploadReceipts.ioError(), job.token);
        }
    }

    /**
     * 主线程回填后台收尾结果（{@link #tick()} 每 tick 调）：登记索引并回执上传者。
     * 上传者在后台期间断开也照常登记，只是没法把回执发回去。
     */
    private static void applyFinalized() {
        Finalized done;
        while ((done = FINISHED.poll()) != null) {
            try {
                applyOneFinalized(done);
            } catch (RuntimeException e) {
                // 一条收尾失败不能中断队列里其余条目的登记与回执（G9-S10）
                Log.warn("upload finalize apply failed id=" + done.job.id.shortHex()
                    + " name=" + done.job.name, e);
            }
        }
    }

    /** 单条后台收尾结果的主线程登记与回执；由 {@link #applyFinalized()} 逐条隔离调用。 */
    private static void applyOneFinalized(Finalized done) {
        FinalizeJob job = done.job;
        ACTIVE_FINALIZE.remove(job);
        if (job.abandoned || !ServerSessionEpoch.isCurrent(job.epoch)) {
            // 换世界 / 关停前的结果：不登记进新世界，也不动新世界的在途计数
            return;
        }
        // 先把该玩家在途（含当前这一份）记下来，再释放全局 / 每人计数：配额复核要用"含当前这一份"的值
        long inFlightBytes = finalizingBytesOf(job.playerUuid);
        int inFlightTracks = finalizingTracksOf(job.playerUuid);
        finalizingBytes = Math.max(0L, finalizingBytes - job.totalBytes);
        endFinalizing(job.playerUuid, job.totalBytes, job.freshContent);
        EntityPlayerMP player = UploadReceipts.find(job.playerUuid);
        FileResult result = done.result;
        if (result.outcome == FINALIZE_NOT_OGG) {
            UploadReceipts.send(player, UploadReceipts.notOgg(job.name), job.token);
            return;
        }
        if (result.outcome != FINALIZE_OK) {
            UploadReceipts.send(player, UploadReceipts.ioError(), job.token);
            return;
        }
        // 登记前按"目录已用 + 含当前这一份的在途"再复核每人配额：并发收尾 / 慢收尾期间
        // 同一玩家可能已越过上限，超限就回滚本次移出的实体并回配额错误（G9-I4）
        // 期间已被别人登记同 id / 占了同名时，交给下面的 registerUploadedKnown 走既有分支，
        // 不能因为配额先把重复/占名报成配额错误
        boolean willAddNew = job.freshContent && !CatalogStore.containsId(job.id)
            && CatalogStore.idOf(job.name) == null;
        if (willAddNew) {
            UploadVerdict.QuotaVerdict quota = UploadVerdict.checkHeldQuota(
                CatalogStore.uploadedBytesOf(job.playerUuid.toString()) + inFlightBytes,
                CatalogStore.uploadedCountOf(job.playerUuid.toString()) + inFlightTracks);
            if (quota.overBytes) {
                rollbackQuota(job, result);
                Log.warn("upload finalized over quota name=" + job.name
                    + " id=" + job.id.shortHex() + " bytes=" + quota.usedBytes
                    + " by=" + job.playerName);
                UploadReceipts.send(player, UploadReceipts.quotaBytes(quota.usedBytes,
                    PER_PLAYER_BYTES), job.token);
                return;
            }
            if (quota.overTracks) {
                rollbackQuota(job, result);
                Log.warn("upload finalized over quota name=" + job.name
                    + " id=" + job.id.shortHex() + " tracks=" + quota.usedTracks
                    + " by=" + job.playerName);
                // firstNumber 与 Query 同口径传已有数量（不含本次，AUD-S3-2 / C1-6）
                UploadReceipts.send(player, UploadReceipts.quotaTracks(
                    Math.max(0, quota.usedTracks - 1), PER_PLAYER_TRACKS), job.token);
                return;
            }
        }
        TrackCatalog.AddResult added = CatalogStore.registerUploadedKnown(job.id, job.name,
            job.totalBytes, job.playerName, job.playerUuid.toString(), job.addedAt,
            job.freshContent, result.codec, result.durationMs);
        if (added == TrackCatalog.AddResult.NAME_TAKEN) {
            // 只在竞态下发生（Query 与 Done 之间有人用同一个名字传了别的文件）。
            // 回滚只删**本次收尾移出**的实体：同一份内容已被别人登记时目录引用着它，
            // 盘上原本就有的那份（movedTarget=false）也不是我们带来的，都不能删。
            CatalogWrites.rollbackEntity(job.id, result.movedTarget);
            // 协议约定 NAME_TAKEN 的 text 是竞争条目 id 前 8 位（AUD-C1-7），不是曲名
            TrackId takenBy = CatalogStore.idOf(job.name);
            UploadReceipts.send(player, UploadReceipts.nameTaken(
                takenBy == null ? job.name : takenBy.shortHex()), job.token);
            return;
        }
        if (added == TrackCatalog.AddResult.ALREADY_PRESENT) {
            // 同一份内容已经在索引里（扫描先登记 / 并发上传竞态）。不能回 DONE：目录里
            // 没有本次请求的名字映射，客户端会以为成功，之后引用该名字就会缺失（G9-S5）。
            // 已有实体正被引用，不能删；按既有命名回 DUPLICATE / DUPLICATE_OTHER_NAME。
            TrackEntry existing = CatalogStore.entryOf(job.id);
            if (existing != null && existing.name().equals(job.name)) {
                UploadReceipts.send(player, UploadReceipts.duplicate(existing.name()),
                    job.token);
            } else {
                String existingName = existing != null ? existing.name() : job.name;
                UploadReceipts.send(player, UploadReceipts.duplicateOtherName(existingName),
                    job.token);
            }
            return;
        }
        UploadReceipts.send(player, UploadReceipts.done(job.name, job.totalBytes), job.token);
    }

    // ------------------------------------------------------------------ 工具

    /** 该玩家在后台收尾中的新内容字节数（调用方在主线程且持有类锁）。 */
    private static long finalizingBytesOf(UUID uuid) {
        if (uuid == null) {
            return 0L;
        }
        Long value = FINALIZING_BYTES_BY_PLAYER.get(uuid);
        return value == null ? 0L : value.longValue();
    }

    /** 该玩家在后台收尾中的新内容曲目数（调用方在主线程且持有类锁）。 */
    private static int finalizingTracksOf(UUID uuid) {
        if (uuid == null) {
            return 0;
        }
        Integer value = FINALIZING_TRACKS_BY_PLAYER.get(uuid);
        return value == null ? 0 : value.intValue();
    }

    /** 提交后台收尾时给该玩家记在途（只算会写入归属的新内容）。 */
    private static void beginFinalizing(UUID uuid, long bytes, boolean fresh) {
        if (uuid == null || !fresh) {
            return;
        }
        FINALIZING_BYTES_BY_PLAYER.put(uuid, Long.valueOf(finalizingBytesOf(uuid) + bytes));
        FINALIZING_TRACKS_BY_PLAYER.put(uuid, Integer.valueOf(finalizingTracksOf(uuid) + 1));
    }

    /** 收尾结果落定 / 提交失败时释放该玩家的在途。 */
    private static void endFinalizing(UUID uuid, long bytes, boolean fresh) {
        if (uuid == null || !fresh) {
            return;
        }
        long leftBytes = Math.max(0L, finalizingBytesOf(uuid) - bytes);
        if (leftBytes == 0L) {
            FINALIZING_BYTES_BY_PLAYER.remove(uuid);
        } else {
            FINALIZING_BYTES_BY_PLAYER.put(uuid, Long.valueOf(leftBytes));
        }
        int leftTracks = Math.max(0, finalizingTracksOf(uuid) - 1);
        if (leftTracks == 0) {
            FINALIZING_TRACKS_BY_PLAYER.remove(uuid);
        } else {
            FINALIZING_TRACKS_BY_PLAYER.put(uuid, Integer.valueOf(leftTracks));
        }
    }

    /** 该玩家 Done 探测中的字节数（调用方在主线程且持有类锁）。 */
    private static long probingBytesOf(UUID uuid) {
        if (uuid == null) {
            return 0L;
        }
        Long value = PROBING_BYTES_BY_PLAYER.get(uuid);
        return value == null ? 0L : value.longValue();
    }

    /** 该玩家 Done 探测中的曲目数（调用方在主线程且持有类锁）。 */
    private static int probingTracksOf(UUID uuid) {
        if (uuid == null) {
            return 0;
        }
        Integer value = PROBING_TRACKS_BY_PLAYER.get(uuid);
        return value == null ? 0 : value.intValue();
    }

    /** Done 收下时先记探测在途（全局与每人），防同 tick 再 Query 绕过上限。 */
    private static void beginProbing(UUID uuid, long bytes) {
        if (uuid == null) {
            return;
        }
        probingBytes += bytes;
        PROBING_BYTES_BY_PLAYER.put(uuid, Long.valueOf(probingBytesOf(uuid) + bytes));
        PROBING_TRACKS_BY_PLAYER.put(uuid, Integer.valueOf(probingTracksOf(uuid) + 1));
    }

    /** Done 探测结果应用时释放该玩家的探测在途。 */
    private static void endProbing(UUID uuid, long bytes) {
        if (uuid == null) {
            return;
        }
        probingBytes = Math.max(0L, probingBytes - bytes);
        long leftBytes = Math.max(0L, probingBytesOf(uuid) - bytes);
        if (leftBytes == 0L) {
            PROBING_BYTES_BY_PLAYER.remove(uuid);
        } else {
            PROBING_BYTES_BY_PLAYER.put(uuid, Long.valueOf(leftBytes));
        }
        int leftTracks = Math.max(0, probingTracksOf(uuid) - 1);
        if (leftTracks == 0) {
            PROBING_TRACKS_BY_PLAYER.remove(uuid);
        } else {
            PROBING_TRACKS_BY_PLAYER.put(uuid, Integer.valueOf(leftTracks));
        }
    }

    /** 摘掉探测中的现场；返回是否真的在表里（调用方据此幂等释放探测计数）。 */
    private static boolean removeProbingJob(Job job) {
        for (int i = 0; i < PROBING_JOBS.size(); i++) {
            if (PROBING_JOBS.get(i) == job) {
                PROBING_JOBS.remove(i);
                return true;
            }
        }
        return false;
    }

    /**
     * 配额复核超限时回滚实体：只删本次收尾真的移出来、且还没被任何目录条目引用的那份。
     * 目标实体若是别人先落好的同一份内容（movedTarget = false）或已被引用，不能删。
     * 判定与删除收口在 {@link CatalogWrites#rollbackEntity}（决策 DL），这里只补日志。
     */
    private static void rollbackQuota(FinalizeJob job, FileResult result) {
        if (CatalogWrites.rollbackEntity(job.id, result.movedTarget)
            == CatalogWrites.Rollback.FAILED) {
            Log.warn("upload quota rollback delete failed target=" + job.target.getAbsolutePath());
        }
    }

    /** 所有在途上传会话还欠着的字节数（已受理、尚未落盘）。调用方在主线程且持有类锁。 */
    private static long pendingUploadBytes() {
        long total = finalizingBytes + probingBytes;
        for (Job job : JOBS.values()) {
            total += job.session.totalBytes();
        }
        return total;
    }

    /**
     * 再收 addBytes 会不会把曲库顶过全局上限：判定本体在
     * {@link CatalogAdmission#overStoreLimit}（决策 DK 批次 1 收口）；这里保留同签名转发，
     * 供既有单测与同包调用继续使用，不再另写一份算术。
     */
    static boolean overStoreLimit(long storeUsed, long pendingInFlight, long addBytes, long limit) {
        return UploadVerdict.overStoreLimit(storeUsed, pendingInFlight, addBytes, limit);
    }
}
