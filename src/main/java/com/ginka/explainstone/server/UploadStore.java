package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

import com.ginka.explainstone.logic.AdmissionRules;
import com.ginka.explainstone.logic.DropCapacity;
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
import com.ginka.explainstone.util.Threads;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.FMLCommonHandler;

/**
 * 上传通道的服务端半边：一问一答 → 顺序收片 → **复算 sha1** → 落 `store/<id>.ogg` → 登记。
 *
 * <p><b>为什么要复算 sha1</b>（决策 U）：客户端说"内容 id 是 X"只是一句声明。不复算，
 * 改过的客户端就能往服务端写一份"内容不是 X 却顶着 X 的名字"的文件，之后所有客户端下载都会
 * 校验失败——坏的是别人的缓存，查起来还找不到原因。复算一次 32MB 大约几十毫秒，只在收尾那一瞬。
 *
 * <p><b>配额只拒收、不淘汰</b>：每人 {@link #PER_PLAYER_BYTES} / {@link #PER_PLAYER_TRACKS}，
 * 超了就明确回绝。§4.14 里"按最久未用淘汰"属于发布后的容量治理，**这里不做**——
 * 淘汰等于隐形下架，和"下架只能由管理员决定"（决策 AI）直接冲突，而且会把别人正在听的歌弄没。
 *
 * <p><b>为什么上传只落 `store/`、不写 `music/`</b>：写了就是同一份内容在盘上两份（32MB × 2），
 * 而投放口的作用是"把文件送进来"，上传已经直接把内容送进来了。代价是这份内容的原件只存在
 * 上传者的本机：管理员把 `store/<id>.ogg` 删掉之后它补不回来，会被自愈逻辑摘掉条目
 * （决策 AJ）——这与"管理员手动删实体"是同一个出口，不算新语义。
 *
 * <p>线程：询问 / 收片 / 超时 / 文件登记都在主线程（包的 Handler 会切回 ServerWorld 的调度队列）；
 * 收尾的磁盘部分（页头校验、移入 `store/`、读编码与时长）交给后台单线程
 * {@code explainstone-upload}，结果由 {@link #tick()} 每拍在主线程登记并回执（{@link #applyFinalized()}）。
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
     * 上传残片后缀：`store/<id>.<owner8>.<会话号>.ogg.part`。不以 `.ogg` 结尾，所以扫描/告警都看不见它。
     *
     * <p>与 {@link CatalogStore#COPY_SUFFIX} 一起构成本类的两类残片：正常取消由本类删，
     * 崩溃残留由 {@link CatalogStore#sweepOrphans(String)} 挪进 `rejected/`。
     */
    private static final String PART_SUFFIX = ".ogg.part";

    /**
     * 每次受理 Query 分配一个递增会话号，写进残片名：同玩家同内容重复 Query 各用各的残片，
     * 迟到的旧 {@link FinalizeJob} 只会动它自己那份，不会删走新会话的残片（G9-S14）。
     */
    private static final AtomicLong PART_SESSION = new AtomicLong();

    /** 一次上传的现场。{@code session} 里管算术，这里只管"谁的、多久没动"。 */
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
        long lastTick;

        Job(UploadSession session, UUID uuid, String playerName, long now, int token) {
            this.session = session;
            this.uuid = uuid;
            this.playerName = playerName;
            this.lastTick = now;
            this.token = token;
        }
    }

    /** 每个玩家最多一个进行中的上传：两个人同时传不受影响，一个人同时传两份没有场景。 */
    private static final Map<UUID, Job> JOBS = new HashMap<UUID, Job>();
    private static long tick;
    /** "没有会话"的包只回一次就够：不然断线重连时每条残片都会换来一句提示。 */
    private static final Map<UUID, Long> NO_SESSION_WARNED = new HashMap<UUID, Long>();

    /** 收尾后台线程（单线程 daemon、低一档）：只做校验 / 移动 / 读页头解析。 */
    private static final ExecutorService FINALIZER = Threads.singleLow("explainstone-upload");

    /** 后台收尾的调度口子（单测注入）：把 `ExecutorService.execute` 换成测试自己的队列。 */
    interface TaskQueue {
        void execute(ExecutorService fallback, Runnable task);
    }

    private static volatile TaskQueue taskQueue;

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

    /** 后台收尾完成、等主线程登记与回执的结果队列（见 {@link #applyFinalized()}）。 */
    private static final Queue<Finalized> FINISHED = new ConcurrentLinkedQueue<Finalized>();

    /** 换世界 / 关停代次：{@link #reset()} 递增，旧世界后台收尾的迟到结果一律丢弃。 */
    private static volatile int uploadEpoch;

    /** 已交给后台收尾、还没在主线程登记的在途字节（计入全局上限，防并发超卖）。 */
    private static long finalizingBytes;

    /**
     * 每个玩家已交给后台收尾、还没在主线程登记的新内容字节 / 曲目数（G9-I4）。
     *
     * <p>`onDone` 先把会话从 {@link #JOBS} 摘掉、后台收尾完成前又还没进曲库，这段窗口里
     * 只看目录用量会让同一玩家在同 tick 再 Query 时绕开每人配额；所以按玩家记在途，
     * `onQuery` / `onDone` / `applyFinalized` 三处都要把它算进去。
     */
    private static final Map<UUID, Long> FINALIZING_BYTES_BY_PLAYER = new HashMap<UUID, Long>();
    private static final Map<UUID, Integer> FINALIZING_TRACKS_BY_PLAYER =
        new HashMap<UUID, Integer>();

    /** 主线程按 UUID 找在线玩家（回执收件人）；单测可注入空实现，避免依赖 Forge 运行态。 */
    interface PlayerFinder {
        EntityPlayerMP find(UUID uuid);
    }

    private static final PlayerFinder DEFAULT_PLAYER_FINDER = new PlayerFinder() {
        @Override
        public EntityPlayerMP find(UUID uuid) {
            return findPlayer(uuid);
        }
    };

    private static volatile PlayerFinder playerFinder = DEFAULT_PLAYER_FINDER;

    /** 单测注入玩家查找口子（传 {@code null} 恢复真实实现）。 */
    static void setPlayerFinderForTest(PlayerFinder finder) {
        playerFinder = finder == null ? DEFAULT_PLAYER_FINDER : finder;
    }

    /** 回执发送口子（单测可注入捕获器，检查回执码与文案，不依赖在线玩家与 Forge 网络）。 */
    interface ReplySink {
        void send(EntityPlayerMP player, PacketUploadReply reply, int token);
    }

    private static final ReplySink DEFAULT_REPLY_SINK = new ReplySink() {
        @Override
        public void send(EntityPlayerMP player, PacketUploadReply reply, int token) {
            if (player != null) {
                ModNetwork.sendTo(player, reply.token(token));
            }
        }
    };

    private static volatile ReplySink replySink = DEFAULT_REPLY_SINK;

    static void setReplySinkForTest(ReplySink sink) {
        replySink = sink == null ? DEFAULT_REPLY_SINK : sink;
    }

    static final int FINALIZE_OK = 0;
    static final int FINALIZE_NOT_OGG = 1;
    static final int FINALIZE_IO_ERROR = 2;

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
     * 上传收尾的磁盘部分（后台线程 / 单测直接调）：验页头 → 移动到 `store/<id>.ogg` →
     * 从实体解析编码与时长。**不碰任何索引 / 内存状态**。
     */
    static FileResult finalizeUploadFile(File part, File target, long totalBytes) {
        // 判据只有一条（logic/AdmissionRules）。**读不到也拒收**：残片是我们自己在写的，
        // 读不出来说明这次上传已经坏了（磁盘满 / 传输截断），留着只会变成下一份残片的同名冲突。
        AdmissionRules.Decision decision = AdmissionRules.probe(part);
        if (decision != AdmissionRules.Decision.ACCEPT) {
            part.delete();
            Log.warn("upload reject name=" + part.getName()
                + " why=" + AdmissionRules.reason(decision));
            return new FileResult(FINALIZE_NOT_OGG, Codec.UNKNOWN, 0L, null);
        }
        boolean movedTarget = false;
        try {
            File dir = target.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                throw new IOException("cannot create store dir: " + dir);
            }
            if (target.isFile() && target.length() == totalBytes) {
                // 同一份内容别人刚传完（或两次上传撞在一起）：目标已经在，直接丢掉临时文件。
                // **不要 REPLACE_EXISTING**：目标可能正被别人的下载读着，Windows 上替换会失败
                part.delete();
            } else {
                try {
                    Files.move(part.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    part.delete();
                    throw e;
                }
                movedTarget = true;
                StoreFiles.noteRosterChanged();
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
            Codec codec = OggCodec.detect(target);
            long durationMs = OggDuration.durationMsOf(target);
            return new FileResult(FINALIZE_OK, codec, durationMs, null, movedTarget);
        } catch (IOException e) {
            part.delete();
            return new FileResult(FINALIZE_IO_ERROR, Codec.UNKNOWN, 0L, e);
        } catch (RuntimeException e) {
            part.delete();
            Log.error("upload finalize failed target=" + target.getAbsolutePath(), e);
            return new FileResult(FINALIZE_IO_ERROR, Codec.UNKNOWN, 0L,
                new IOException(e.toString(), e));
        }
    }

    /**
     * 临时文件：`store/<id>.<owner8>.<会话号>.ogg.part`。
     *
     * <p><b>为什么带上传者</b>：只按内容哈希命名时，两个玩家同时传同一首歌会落到同一个 `.part`
     * 上——一个 `begin()` 会先 `delete()` 对方的文件再 `setLength(0)`，先完成的那次还会把
     * 对方正在写的文件 `move` 走：Windows 上那个 move 会因句柄占用失败（先完成的人拿到莫名其妙的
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

    /** 服务端每 tick 调一次（由 {@link CatalogTicker} 带着走）：清掉过期会话 + 回填后台收尾结果。 */
    public static synchronized void tick() {
        applyFinalized();
        tick++;
        Iterator<Map.Entry<UUID, Job>> it = JOBS.entrySet().iterator();
        while (it.hasNext()) {
            Job job = it.next().getValue();
            if (tick - job.lastTick <= SESSION_TIMEOUT_TICKS) {
                continue;
            }
            it.remove();
            job.session.abort();
            Log.warn("upload timeout name=" + job.session.name()
                + " id=" + job.session.expected().shortHex() + " received="
                + job.session.received() + "/" + job.session.totalBytes() + " by=" + job.playerName);
            replyRaw(job.uuid, PacketUploadReply.NO_SESSION, job.token);
        }
        // 这张表只按"发过残片的 UUID"增长，长期运行的服会一直堆着（一人一个 Long）。
        // 超阈值时按"上次提示早于 5 分钟"淘汰一遍：那个人现在再发残片，顶多多一句提示。
        if (NO_SESSION_WARNED.size() > 512) {
            Iterator<Map.Entry<UUID, Long>> warned = NO_SESSION_WARNED.entrySet().iterator();
            while (warned.hasNext()) {
                if (tick - warned.next().getValue().longValue() > 6000L) {
                    warned.remove();
                }
            }
        }
    }

    /**
     * 玩家下线：**进行中的上传直接作废，半截 `.part` 立刻删**（他的客户端已经发不出片了）。
     *
     * <p>这是服务端唯一一条"取消上传"的路（对应客户端的 {@code Uploader.reset}）：下线的同一条
     * 事件里把会话从表里摘掉、关句柄、删残片，客户端重进后必须从头传。没有超时以外第二条路——
     * 超时（{@link #SESSION_TIMEOUT_TICKS}）不是"取消"，是"这个玩家不见了"的兜底。
     */
    public static synchronized void cancel(UUID uuid) {
        if (uuid == null) {
            return;
        }
        Job job = JOBS.remove(uuid);
        if (job != null) {
            job.session.abort();
            // 日志按**实际结果**写：abort 里的 delete 可能失败（句柄没关、盘只读），
            // 无条件写 "part=deleted" 会让人在排查残片时先怀疑自己看错了文件
            boolean gone = !job.session.part().exists();
            Log.info("upload canceled on logout name=" + job.session.name()
                + " id=" + job.session.expected().shortHex() + " received="
                + job.session.received() + "/" + job.session.totalBytes()
                + " part=" + (gone ? "deleted" : "left!") + " by=" + job.playerName);
        }
        NO_SESSION_WARNED.remove(uuid);
    }

    // ------------------------------------------------------------------ 生命周期

    /**
     * 服务端关停：**所有进行中的上传一律作废**，半截 `.part` 立刻删。
     *
     * <p>与 {@link #cancel} 同一个道理（客户端已经发不出来了），区别只是"所有人"而不是"某个人"。
     * 不做这一步的后果不是丢数据——上传本来就不支持续传——而是**盘上留一堆残片**，而且
     * {@code JOBS} 里的 {@link Job} 还握着打开的文件句柄：进程不退出（单人存档退出后回到主菜单）
     * 时这些句柄不释放，Windows 上会阻止同名 `.part` 被删除/覆盖，下一次进存档就会看到
     * "上传一开始就 IO_ERROR"。
     *
     * <p>剩下的残片由下一次 {@link CatalogStore#sweepOrphans(String)}（启动 / 玩家进出时跑）
     * 挪进 `rejected/`，所以这里删失败也不致命。
     *
     * @return 作废的会话数（只为日志/测试）
     */
    public static synchronized int reset() {
        int count = JOBS.size();
        for (Job job : JOBS.values()) {
            job.session.abort();
        }
        JOBS.clear();
        NO_SESSION_WARNED.clear();
        // 换世界 / 关停：后台收尾的迟到结果作废（已经落进 store/ 的实体由孤儿清扫收口）
        uploadEpoch++;
        FINISHED.clear();
        finalizingBytes = 0L;
        FINALIZING_BYTES_BY_PLAYER.clear();
        FINALIZING_TRACKS_BY_PLAYER.clear();
        tick = 0L;
        if (count > 0) {
            Log.info("upload reset sessions=" + count + " (server stopping)");
        }
        return count;
    }

    // ------------------------------------------------------------------ 三个入口

    /** 第一步：收不收？ */
    public static synchronized void onQuery(EntityPlayerMP player, PacketUploadQuery message) {
        String playerName = player.getName();
        UUID uuid = player.getUniqueID();
        // 这条询问的关联标识：**连拒绝也要带回去**。拒绝发生在会话建立之前，若不带上，
        // 客户端就分不清这句"名字被占"是刚才那首的还是十秒前那首的（见 PacketUploadQuery#token）
        int token = message.token();
        // 一次询问要建一个 `.part` 文件、还要打一行 INFO。这条路没有限速的话，改过的客户端
        // 一条包就能换一次小文件创建/删除 + 一行日志（见 ChunkBudget.QUERIES_PER_TICK）。
        // **静默丢弃**：回任何一句都会让客户端立刻重问，反而更糟；它自己有超时路径
        if (!ChunkBudget.allowQuery(uuid)) {
            return;
        }
        // 基线没读出来：现在收下这一份也登记不了——写入被 CatalogStore 禁着，传完就是
        // "传成功了但列表里没有"。直接拒，客户端会显示失败并可重试；服务端每 5 秒重试一次读盘
        if (!CatalogStore.isTrusted()) {
            send(player, new PacketUploadReply(PacketUploadReply.IO_ERROR), token);
            Log.warn("upload refused (catalog unreadable) name=" + message.trackName()
                + " by=" + playerName);
            return;
        }

        TrackId id = message.trackId();
        if (id == null) {
            send(player, new PacketUploadReply(PacketUploadReply.BAD_NAME, message.rawId()), token);
            return;
        }
        String name = message.trackName();
        String safe = TrackNames.sanitize(name);
        // 清洗后必须与原值完全相同：否则 `../x.ogg` 会被"清洗成"另一个合法名字，等于绕过检查
        if (safe == null || !safe.equals(name)) {
            send(player, new PacketUploadReply(PacketUploadReply.BAD_NAME, name), token);
            return;
        }
        long total = message.totalBytes();
        if (total <= 0L) {
            send(player, new PacketUploadReply(PacketUploadReply.EMPTY), token);
            return;
        }
        // 本服单文件上限 = min(协议 32 MiB, 投放口总上限)：管理员把总上限配得比 32 MiB 还小时，
        // 收下来也放不进投放口，不如在这里就拒（U4：拒绝要给提交者看，回执里带服务端的真实上限）
        long singleFileLimit = DropCapacity.singleFileLimit(ServerSettings.bytes());
        if (total > singleFileLimit) {
            send(player, new PacketUploadReply(PacketUploadReply.TOO_LARGE, singleFileLimit, 0L),
                token);
            return;
        }

        CatalogStore.requestEnsureScannedAsync();
        // 已经有这份内容：不重复收。名字不同也**不改名**（别人可能正引用着旧名字）
        TrackEntry existing = CatalogStore.entryOf(id);
        if (existing != null) {
            send(player, existing.name().equals(name)
                ? new PacketUploadReply(PacketUploadReply.DUPLICATE, existing.name())
                : new PacketUploadReply(PacketUploadReply.DUPLICATE_OTHER_NAME, existing.name()),
                token);
            Log.debug("upload dup name=" + name + " id=" + id.shortHex()
                + " existing=" + existing.name() + " by=" + playerName);
            return;
        }
        // 名字被别的**内容**占着：玩家永远分不清播的是哪首，直接拒（决策 O）
        TrackId nameOwner = CatalogStore.idOf(name);
        if (nameOwner != null) {
            send(player, new PacketUploadReply(PacketUploadReply.NAME_TAKEN,
                nameOwner.shortHex()), token);
            return;
        }
        // 投放口里已有同名原件（哪怕还没登记）：上传不能用这个名字，否则上传先完成、扫描随后
        // 登记同名投放口内容时会把它顶掉，客户端已收到的 DONE 变成假成功（G9-S13）。
        // 还没算出 id 可以填，text 用占位符，仅作提示。
        if (CatalogStore.dropNamePending(name)) {
            send(player, new PacketUploadReply(PacketUploadReply.NAME_TAKEN, "-"), token);
            Log.debug("upload name pending in drop name=" + name + " id=" + id.shortHex()
                + " by=" + playerName);
            return;
        }
        // **删除账本的第二次比对**（服务端权威）：客户端传之前先用自己那份镜像问过玩家了，
        // 但它可能落后 10 秒——刚删掉的那首，客户端还以为是"没上传过"。这里再拦一次，
        // 拦下来不是拒绝，是"让客户端去问一句，然后把 confirmed 带回来"。
        if (!message.confirmed() && CatalogStore.isDeleted(id)) {
            send(player, new PacketUploadReply(PacketUploadReply.NEED_CONFIRM, name), token);
            Log.debug("upload needs confirm name=" + name + " id=" + id.shortHex()
                + " by=" + playerName);
            return;
        }
        // 全局上限**先判**：服务端爆盘比"你的配额满了"更根本，先回它才不至于让人换个账号再试。
        // 除索引里已有的曲库占用外，还要算上**在途上传会话**（已受理、尚未落盘的字节）：
        // 只算已登记的话，N 个人同时传就能超卖约 (N-1)×32 MiB。同一玩家重问时旧会话会被顶掉，
        // 所以不计他自己的那一份。
        long storeLimit = ServerSettings.storeBytes();
        if (storeLimit > 0L) {
            long storeUsed = CatalogStore.storeBytes();
            long pending = pendingUploadBytes();
            Job running = JOBS.get(uuid);
            if (running != null) {
                pending = Math.max(0L, pending - running.session.totalBytes());
            }
            if (overStoreLimit(storeUsed, pending, total, storeLimit)) {
                send(player, new PacketUploadReply(PacketUploadReply.STORE_FULL,
                    storeUsed + pending + total, storeLimit), token);
                return;
            }
        }
        // 每人配额要把**后台收尾中的在途**算进去（G9-I4）：Done 之后、登记之前目录里还看不到这一首，
        // 只看目录用量会让同一玩家在同 tick 再问一次就超卖
        long used = CatalogStore.uploadedBytesOf(uuid.toString()) + finalizingBytesOf(uuid);
        if (used + total > PER_PLAYER_BYTES) {
            send(player, new PacketUploadReply(PacketUploadReply.QUOTA_BYTES, used + total,
                PER_PLAYER_BYTES), token);
            return;
        }
        int count = CatalogStore.uploadedCountOf(uuid.toString()) + finalizingTracksOf(uuid);
        if (count >= PER_PLAYER_TRACKS) {
            send(player, new PacketUploadReply(PacketUploadReply.QUOTA_TRACKS, count,
                PER_PLAYER_TRACKS), token);
            return;
        }

        // 同一玩家又开了一次：旧的直接作废（残片删掉），不留两份半截文件
        Job previous = JOBS.remove(uuid);
        if (previous != null) {
            previous.session.abort();
        }
        long partSession = PART_SESSION.incrementAndGet();
        UploadSession session = new UploadSession(id, name, total,
            partFile(id, uuid, partSession));
        if (!session.begin()) {
            send(player, new PacketUploadReply(PacketUploadReply.IO_ERROR), token);
            Log.error("upload begin failed id=" + id.shortHex()
                + " part=" + session.part().getAbsolutePath());
            return;
        }
        JOBS.put(uuid, new Job(session, uuid, playerName, tick, token));
        send(player, new PacketUploadReply(PacketUploadReply.ACCEPT), token);
        Log.info("upload accept name=" + name + " id=" + id.shortHex()
            + " bytes=" + total + " chunks=" + session.chunkCount() + " by=" + playerName);
    }

    /** 第二步：收一片。跳号/超长/写盘失败都中止整次上传。 */
    public static synchronized void onChunk(EntityPlayerMP player, PacketUploadChunk message) {
        UUID uuid = player.getUniqueID();
        Job job = JOBS.get(uuid);
        if (job == null) {
            warnNoSession(uuid, player, message.rawId());
            return;
        }
        TrackId id = message.trackId();
        if (id == null || !id.equals(job.session.expected())) {
            abort(player, job, "wrong-id");
            return;
        }
        // 每片都会落一次盘，所以按玩家每 tick 限个数（见 ChunkBudget）。正常客户端自己按
        // 4 片/tick 发，永远碰不到这个上限；改过的客户端按网络速度推，这条就是唯一的闸。
        // 超额直接中止：留着会话只会让下一 tick 继续推，反复"推了又丢"更难排查
        if (!ChunkBudget.allowUpload(uuid)) {
            abort(player, job, "chunk-rate");
            return;
        }
        if (!job.session.accept(message.index(), message.data())) {
            abort(player, job, "chunk#" + message.index());
            return;
        }
        job.lastTick = tick;
    }

    /** 第三步：收尾。复核字节数与摘要，通过才落实体并登记。 */
    public static synchronized void onDone(EntityPlayerMP player, PacketUploadDone message) {
        UUID uuid = player.getUniqueID();
        Job job = JOBS.get(uuid);
        if (job == null) {
            warnNoSession(uuid, player, message.rawId());
            return;
        }
        // **收尾必须对得上号**：先看这条 Done 说的是不是当前这一份。
        // 无条件 `JOBS.remove(uuid)` 的话，上一首超时之后才到的 Done 会把**当前那一份**连会话带
        // 残片一起收掉（finish 拿到 SHORT 就把 B 判死），而它自己那首早就没会话了。
        // onChunk 一直有这个校验（错了就 abort），onDone 漏了。
        TrackId claimed = message.trackId();
        if (claimed == null || !claimed.equals(job.session.expected())) {
            Log.warn("upload done for stale session id="
                + (claimed == null ? message.rawId() : claimed.shortHex())
                + " current=" + job.session.expected().shortHex()
                + " name=" + job.session.name() + " by=" + job.playerName);
            send(player, new PacketUploadReply(PacketUploadReply.NO_SESSION, message.rawId()),
                job.token);
            return;
        }
        JOBS.remove(uuid);
        TrackId id = job.session.expected();
        UploadSession.Result result = job.session.finish();
        if (result == UploadSession.Result.SHORT) {
            // finish() 已经删了残片；这里只需要说清"差多少"
            Log.warn("upload short id=" + id.shortHex()
                + " by=" + job.playerName);
            send(player, new PacketUploadReply(PacketUploadReply.SHORT, job.session.received(),
                job.session.totalBytes()), job.token);
            return;
        }
        if (result == UploadSession.Result.HASH_MISMATCH) {
            Log.warn("upload hash mismatch id=" + id.shortHex()
                + " by=" + job.playerName);
            send(player, new PacketUploadReply(PacketUploadReply.HASH_MISMATCH), job.token);
            return;
        }
        if (result != UploadSession.Result.OK) {
            send(player, new PacketUploadReply(PacketUploadReply.IO_ERROR), job.token);
            return;
        }
        // 最后一关：名字是 .ogg，内容也得是真正的 Ogg（页结构 + Vorbis/Opus 标识头）。
        // 口径必须与投放口扫描 / 认领一致（判据只有一条：logic/AdmissionRules）：只看前 4 字节 `OggS`
        // 会放过"魔数后面全是垃圾"的文件，所有客户端下载后解码失败。客户端上传前也按同一判断提醒，
        // 但**客户端的话不能信**，服务端落盘前再判一次。
        // **校验 / 移动 / 页头解析全交给后台 FINALIZER**：它们在主线程上要读 8 KB 头、移动文件、
        // 再读 8 KB + 最多 256 KB 尾算时长；多人同时收尾 / 杀软扫新文件时会卡 tick。
        // 主线程只做内存判断（是否已存在 / 归属 / 全局上限），后台成功后下一 tick 在主线程登记并回执。
        final TrackId finalId = id;
        final String finalName = job.session.name();
        final long totalBytes = job.session.totalBytes();
        final File part = job.session.part();
        final File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        // 落盘之前先看三处：任何一处已经有这份内容，这次就不是"新提交"，归属保留原样
        // （含"上次删除只删干净了两处"的残留——那份内容不是他带来的）
        boolean alreadyStored = target.isFile() && target.length() == totalBytes;
        boolean catalogHad = CatalogStore.containsId(id);
        final boolean fresh = SubmissionRule.isFresh(catalogHad,
            target.isFile(), new File(CatalogStore.musicDir(), finalName).isFile());
        // 全局上限在落盘前**再复核一次**：受理（Query）到收尾（Done）之间别的会话可能已经落盘，
        // 把剩余空间用掉了。已经存在同内容实体的（下面只扔残片）不占新空间，不拦。
        if (!alreadyStored && !catalogHad) {
            long storeLimit = ServerSettings.storeBytes();
            if (storeLimit > 0L) {
                long storeUsed = CatalogStore.storeBytes();
                long pending = pendingUploadBytes();
                if (overStoreLimit(storeUsed, pending, totalBytes, storeLimit)) {
                    part.delete();
                    Log.warn("upload store full name=" + finalName
                        + " id=" + id.shortHex() + " by=" + job.playerName);
                    send(player, new PacketUploadReply(PacketUploadReply.STORE_FULL,
                        storeUsed + pending + totalBytes, storeLimit), job.token);
                    return;
                }
            }
        }
        // 每人配额在落盘前**按在途再复核一次**：Query 到 Done 之间同一玩家可能已有别的收尾
        // 在途 / 已登记，超限就删残片并回配额错误（G9-I4）
        if (fresh) {
            long heldBytes = CatalogStore.uploadedBytesOf(job.uuid.toString())
                + finalizingBytesOf(job.uuid) + totalBytes;
            if (heldBytes > PER_PLAYER_BYTES) {
                part.delete();
                Log.warn("upload quota bytes name=" + finalName
                    + " id=" + id.shortHex() + " bytes=" + heldBytes + " by=" + job.playerName);
                send(player, new PacketUploadReply(PacketUploadReply.QUOTA_BYTES, heldBytes,
                    PER_PLAYER_BYTES), job.token);
                return;
            }
            int heldTracks = CatalogStore.uploadedCountOf(job.uuid.toString())
                + finalizingTracksOf(job.uuid) + 1;
            if (heldTracks > PER_PLAYER_TRACKS) {
                part.delete();
                Log.warn("upload quota tracks name=" + finalName
                    + " id=" + id.shortHex() + " tracks=" + heldTracks + " by=" + job.playerName);
                send(player, new PacketUploadReply(PacketUploadReply.QUOTA_TRACKS, heldTracks,
                    PER_PLAYER_TRACKS), job.token);
                return;
            }
        }
        final int epoch = uploadEpoch;
        final long addedAt = System.currentTimeMillis();
        final FinalizeJob finalJob = new FinalizeJob(epoch, id, finalName, totalBytes,
            job.playerName, job.uuid, addedAt, fresh, job.token, part, target);
        beginFinalizing(job.uuid, totalBytes, fresh);
        finalizingBytes += totalBytes;
        try {
            dispatch(FINALIZER, new Runnable() {
                @Override
                public void run() {
                    FileResult result;
                    try {
                        result = finalizeUploadFile(finalJob.part, finalJob.target,
                            finalJob.totalBytes);
                    } catch (Throwable t) {
                        // 任务异常必须自己吞掉并交结果：漏一条，这个上传的客户端只能等到超时
                        Log.warn("upload finalize crashed id=" + finalJob.id.shortHex(), t);
                        finalJob.part.delete();
                        result = new FileResult(FINALIZE_IO_ERROR, Codec.UNKNOWN, 0L,
                            new IOException(t.toString(), t));
                    }
                    if (result.outcome == FINALIZE_NOT_OGG) {
                        Log.warn("upload not-ogg id=" + finalJob.id.shortHex()
                            + " name=" + finalJob.name + " by=" + finalJob.playerName);
                    } else if (result.outcome == FINALIZE_IO_ERROR) {
                        Log.error("upload move failed id=" + finalJob.id.shortHex(), result.error);
                    }
                    FINISHED.add(new Finalized(finalJob, result));
                }
            });
        } catch (RuntimeException e) {
            finalizingBytes -= totalBytes;
            endFinalizing(job.uuid, totalBytes, fresh);
            part.delete();
            Log.error("upload finalize schedule failed id=" + id.shortHex(), e);
            send(player, new PacketUploadReply(PacketUploadReply.IO_ERROR), job.token);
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
        if (job.epoch != uploadEpoch) {
            // 换世界 / 关停前的结果：不登记进新世界，也不动新世界的在途计数
            return;
        }
        // 先把该玩家在途（含当前这一份）记下来，再释放全局 / 每人计数：配额复核要用"含当前这一份"的值
        long inFlightBytes = finalizingBytesOf(job.playerUuid);
        int inFlightTracks = finalizingTracksOf(job.playerUuid);
        finalizingBytes = Math.max(0L, finalizingBytes - job.totalBytes);
        endFinalizing(job.playerUuid, job.totalBytes, job.freshContent);
        EntityPlayerMP player = playerFinder.find(job.playerUuid);
        FileResult result = done.result;
        if (result.outcome == FINALIZE_NOT_OGG) {
            send(player, new PacketUploadReply(PacketUploadReply.NOT_OGG, job.name), job.token);
            return;
        }
        if (result.outcome != FINALIZE_OK) {
            send(player, new PacketUploadReply(PacketUploadReply.IO_ERROR), job.token);
            return;
        }
        // 登记前按"目录已用 + 含当前这一份的在途"再复核每人配额：并发收尾 / 慢收尾期间
        // 同一玩家可能已越过上限，超限就回滚本次移出的实体并回配额错误（G9-I4）
        // 期间已被别人登记同 id / 占了同名时，交给下面的 registerUploadedKnown 走既有分支，
        // 不能因为配额先把重复/占名报成配额错误
        boolean willAddNew = job.freshContent && !CatalogStore.containsId(job.id)
            && CatalogStore.idOf(job.name) == null;
        if (willAddNew) {
            long heldBytes = CatalogStore.uploadedBytesOf(job.playerUuid.toString())
                + inFlightBytes;
            if (heldBytes > PER_PLAYER_BYTES) {
                rollbackFinalizedEntity(job, result);
                Log.warn("upload finalized over quota name=" + job.name
                    + " id=" + job.id.shortHex() + " bytes=" + heldBytes
                    + " by=" + job.playerName);
                send(player, new PacketUploadReply(PacketUploadReply.QUOTA_BYTES, heldBytes,
                    PER_PLAYER_BYTES), job.token);
                return;
            }
            int heldTracks = CatalogStore.uploadedCountOf(job.playerUuid.toString())
                + inFlightTracks;
            if (heldTracks > PER_PLAYER_TRACKS) {
                rollbackFinalizedEntity(job, result);
                Log.warn("upload finalized over quota name=" + job.name
                    + " id=" + job.id.shortHex() + " tracks=" + heldTracks
                    + " by=" + job.playerName);
                send(player, new PacketUploadReply(PacketUploadReply.QUOTA_TRACKS, heldTracks,
                    PER_PLAYER_TRACKS), job.token);
                return;
            }
        }
        TrackCatalog.AddResult added = CatalogStore.registerUploadedKnown(job.id, job.name,
            job.totalBytes, job.playerName, job.playerUuid.toString(), job.addedAt,
            job.freshContent, result.codec, result.durationMs);
        if (added == TrackCatalog.AddResult.NAME_TAKEN) {
            // 只在竞态下发生（Query 与 Done 之间有人用同一个名字传了别的文件）。
            // 这一份内容没登记上：文件留着就是永远不会被引用的孤儿；但若同一份内容已被别人登记，
            // `store/<id>.ogg` 正是他在用的实体，不能删。
            if (!CatalogStore.containsId(job.id)) {
                job.target.delete();
            }
            send(player, new PacketUploadReply(PacketUploadReply.NAME_TAKEN, job.name),
                job.token);
            return;
        }
        if (added == TrackCatalog.AddResult.ALREADY_PRESENT) {
            // 同一份内容已经在索引里（扫描先登记 / 并发上传竞态）。不能回 DONE：目录里
            // 没有本次请求的名字映射，客户端会以为成功，之后引用该名字就会缺失（G9-S5）。
            // 已有实体正被引用，不能删；按既有命名回 DUPLICATE / DUPLICATE_OTHER_NAME。
            TrackEntry existing = CatalogStore.entryOf(job.id);
            if (existing != null && existing.name().equals(job.name)) {
                send(player, new PacketUploadReply(PacketUploadReply.DUPLICATE, existing.name()),
                    job.token);
            } else {
                String existingName = existing != null ? existing.name() : job.name;
                send(player, new PacketUploadReply(
                    PacketUploadReply.DUPLICATE_OTHER_NAME, existingName), job.token);
            }
            return;
        }
        send(player, new PacketUploadReply(PacketUploadReply.DONE, job.name,
            job.totalBytes, 0L), job.token);
    }

    private static EntityPlayerMP findPlayer(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        return server == null ? null : server.getPlayerList().getPlayerByUUID(uuid);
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

    /**
     * 配额复核超限时回滚实体：只删本次收尾真的移出来、且还没被任何目录条目引用的那份。
     * 目标实体若是别人先落好的同一份内容（{@code movedTarget = false}）或已被引用，不能删。
     */
    private static void rollbackFinalizedEntity(FinalizeJob job, FileResult result) {
        if (!result.movedTarget || CatalogStore.containsId(job.id)) {
            return;
        }
        if (job.target != null && job.target.isFile() && !job.target.delete()) {
            Log.warn("upload quota rollback delete failed target=" + job.target.getAbsolutePath());
        }
    }

    /** 所有在途上传会话还欠着的字节数（已受理、尚未落盘）。调用方在主线程且持有类锁。 */
    private static long pendingUploadBytes() {
        long total = finalizingBytes;
        for (Job job : JOBS.values()) {
            total += job.session.totalBytes();
        }
        return total;
    }

    /**
     * 再收 {@code addBytes} 会不会把曲库顶过全局上限：已用 + 在途 + 本次 &gt; 上限。
     *
     * <p>"在途必须先占位"（否则并发上传超卖），{@code limit <= 0} 表示不限。纯算术，单独成方法给单测。
     */
    static boolean overStoreLimit(long storeUsed, long pendingInFlight, long addBytes, long limit) {
        if (limit <= 0L) {
            return false;
        }
        return storeUsed + pendingInFlight + addBytes > limit;
    }

    private static void abort(EntityPlayerMP player, Job job, String reason) {
        JOBS.remove(job.uuid);
        job.session.abort();
        Log.warn("upload aborted id=" + job.session.expected().shortHex()
            + " name=" + job.session.name() + " reason=" + reason + " by=" + job.playerName);
        send(player, new PacketUploadReply(PacketUploadReply.ABORTED, reason), job.token);
    }

    /** 没有会话时只回一次（同一玩家 5 秒内不重复），避免残片把聊天栏刷满。 */
    private static void warnNoSession(UUID uuid, EntityPlayerMP player, String rawId) {
        Long last = NO_SESSION_WARNED.get(uuid);
        if (last != null && tick - last.longValue() < 100L) {
            return;
        }
        NO_SESSION_WARNED.put(uuid, Long.valueOf(tick));
        // 这里没有会话可查，也就没有关联标识：回 0，客户端按旧行为处理（就是它当前那一首）。
        // 这条只可能由"客户端自己当前这首"的片/收尾触发——会话不在时它别无可能，
        // 所以 0 在这里不是妥协，而是唯一的正确答案（见 PacketUploadQuery#token）
        send(player, new PacketUploadReply(PacketUploadReply.NO_SESSION, rawId), 0);
    }

    /**
     * 回一句，并把这个回执绑到某一次上传上。
     *
     * <p>token 显式传，**不从会话里查**：`abort` 与超时路径都是先把 {@link Job} 从表里摘掉
     * 再回话的，查表会得到 null，于是悄悄退回 0——那正是"迟到的回话打到下一首上"的老毛病。
     * 显式传的话，这个调用点想跑也跑不掉（编译器会拦）。
     */
    private static void send(EntityPlayerMP player, PacketUploadReply reply, int token) {
        replySink.send(player, reply, token);
    }

    /**
     * 超时/被顶掉时按 UUID 找玩家回一句。
     *
     * <p>只打一行日志的话，会话被超时清掉后客户端收不到 {@code NO_SESSION}，只能干等自己的
     * 界面超时。这里真的查一次在线玩家；已经下线（或服务端正在关停）时找不到人，落回日志。
     *
     * <p>token 由调用方给：**会话已经被摘掉了**，查不回来（见 {@link #send}）。
     */
    private static void replyRaw(UUID uuid, byte code, int token) {
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        EntityPlayerMP player = server == null ? null : server.getPlayerList().getPlayerByUUID(uuid);
        if (player != null) {
            send(player, new PacketUploadReply(code), token);
            return;
        }
        Log.debug("upload session expired code=" + code + " token=" + token
            + " uuid=" + uuid + " (player offline)");
    }
}
