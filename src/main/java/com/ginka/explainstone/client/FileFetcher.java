package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.ginka.explainstone.client.TrackAnalysisCache;
import com.ginka.explainstone.client.SpeakerPlayback;
import com.ginka.explainstone.download.DownloadJob;
import com.ginka.explainstone.logic.RetryBackoff;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ChunkPlan;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketFileChunk;
import com.ginka.explainstone.net.PacketFileRequest;
import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;

/**
 * 客户端缺曲目时，向服务端要一份。
 *
 * <p>解决的现象（多人实测）：A 的方块播着一首歌，B 走到范围内却**一直没有声音**，
 * `/es reload` 也没用——reload 只是重扫本地目录，文件根本不在 B 的机器上。
 *
 * <p>流程：引擎发现"这块方块要播的曲目本设备没有" → {@link #request(String)} 排队 →
 * 一片一片要（{@link ChunkPlan} 的 28KB 分片，按 **id** 要）→ 写进
 * {@code cache/<sha1>.ogg.part} → 收齐后**校验 sha1** → 改名成 {@code cache/<sha1>.ogg} →
 * 清掉解码失败标记、让引擎立刻重扫。
 *
 * <p>为什么要校验：分片是按 id 索要的，但网络、磁盘、服务端换文件都可能让到手的内容不是这个 id。
 * 不校验的话错内容会被当成"这首"播出去，而且永远不会自愈——因为文件名是对的。
 *
 * <p>线程：全部在客户端主线程（包的 Handler 会切回来）。一次只拉一首，避免多人同时要歌时
 * 把带宽摊平、每首都很久才出声。
 */
public final class FileFetcher {

    /** 等下一片的时限（tick）。超过就判这次失败，隔一会儿重来。 */
    private static final int TIMEOUT_TICKS = 100;
    /** 挂起后隔多久重新要（tick）：服务端也没有时就别每 tick 都问一遍。 */
    private static final int RETRY_COOLDOWN_TICKS = 200;
    /**
     * 同一连接内**连续**超时几次才算"服务端不响应"（决策 AP）。
     *
     * <p>掉线不算：没有连接时 {@link #tick()} 直接冻结计时。所以这里数到 5，指的是
     * "连着" 5 次发出去都没有回音——那才是服务端那边有问题。收到任意一片就清零。
     */
    private static final int MAX_TIMEOUTS = 5;
    /** 同时进行几首。1 = 先把正在听的这首弄好。 */
    private static final int MAX_ACTIVE = 1;

    /** 一首曲子的下载现场。{@code download} 为 null 表示"已请求第 0 片，还没收到"。 */
    private static final class Job {
        final String track;
        /** 这份曲目在服务端的身份（按它要文件）。 */
        final TrackId id;
        /**
         * 边收边算的 sha1。
         *
         * <p>为什么不在收齐后重读整文件：一首 32MB 的曲子重读一遍要一百多毫秒，
         * 而这段代码跑在客户端主线程（会卡一帧）。分片本来就是顺序到达的，
         * 顺手 update 一下不要钱。
         */
        final MessageDigest digest = Hasher.newDigest();
        DownloadJob download;
        RandomAccessFile out;
        File part;
        long lastChunkTick;
        int requests;
        /** 挂起中：在等重试，不要按超时再判一次（决策 AP）。 */
        boolean waiting;
        /** 挂起后允许重发请求的 tick。 */
        long retryAt;
        /** 同一连接内连续超时次数；收到一片即清零。 */
        int timeouts;

        Job(String track, TrackId id) {
            this.track = track;
            this.id = id;
        }
    }

    private static final Map<String, Job> JOBS = new LinkedHashMap<String, Job>();
    /** 服务端明确说没有的曲目 → 什么时候再问一次（不是永久放弃，服务端随时可能补歌）。 */
    private static final Map<String, Long> ABSENT_UNTIL = new HashMap<String, Long>();
    /** 已经打过"开始取回"日志的曲目，避免每 5 tick 刷一行。 */
    private static final Set<String> ANNOUNCED = new HashSet<String>();
    /** 服务端说没有之后，隔多久再问（tick）。 */
    private static final int ABSENT_RETRY_TICKS = 20 * 60;
    /** track → 可以重试的 tick。 */
    private static final Map<String, Long> RETRY_AT = new HashMap<String, Long>();
    /**
     * track → **连续**失败次数。成功取回、{@code /es reload}、换曲目都会清掉。
     *
     * <p>它只做一件事：把"无限重试"变成有限次（{@link RetryBackoff#MAX_AUTO_RETRIES}），
     * 否则一首始终失败的歌会让客户端每隔十秒重下整首，持续吃带宽与磁盘写。
     */
    private static final Map<String, Integer> FAILURES = new HashMap<String, Integer>();
    private static long tick;
    /**
     * 上一 tick 有没有活动连接：用来抓"刚连上"那一帧，立刻把在途请求补发（决策 AP）。
     *
     * <p>它只在 {@link #tick()} 里更新，而 tick 只在**世界加载着**的时候被调用。所以
     * {@code resumed} 分支对应的是"世界还在、连接短暂没了"这一种情形；整段断开（世界卸载）
     * 走的是 {@link #reset()}——那时候现场直接作废，没有"续要"可言。
     */
    private static boolean connectionWasPresent;

    private FileFetcher() {
    }

    /**
     * 引擎每 tick 调一次：推进超时判定，顺便把时钟往前挪。
     *
     * <p><b>没有连接时不推进任何一个下载</b>（决策 AP）：掉线本来就会让在途的分片全丢，
     * 如果照常计时，5 秒后就判一次超时并把 {@code .part} 删掉，玩家只是断了一次线，
     * 却要从第 0 片重下——这就是"断了就白下 30MB"的来源。
     * 冻结计时之后，掉线既不计失败也不发包，重连那一帧再按"下一片"续要。
     */
    public static void tick() {
        tick++;
        boolean nowConnected = connected();
        boolean resumed = nowConnected && !connectionWasPresent;
        connectionWasPresent = nowConnected;
        if (JOBS.isEmpty()) {
            return;
        }
        if (!nowConnected) {
            for (Job job : JOBS.values()) {
                job.lastChunkTick = tick;
            }
            return;
        }
        if (resumed) {
            // 世界还在、连接刚回来：在途的那片已经丢了，服务端不会补发；不主动重发就得白等 5 秒
            for (Job job : JOBS.values()) {
                sendNext(job);
            }
            return;
        }
        List<Job> stalled = new ArrayList<Job>();
        List<Job> retry = new ArrayList<Job>();
        for (Job job : JOBS.values()) {
            if (job.waiting) {
                if (tick >= job.retryAt) {
                    retry.add(job);
                }
            } else if (tick - job.lastChunkTick > TIMEOUT_TICKS) {
                stalled.add(job);
            }
        }
        for (Job job : stalled) {
            stall(job);
        }
        for (Job job : retry) {
            sendNext(job);
        }
    }

    /** 有活动连接吗：没有连接就没有收发，一切计时都得停。 */
    private static boolean connected() {
        Minecraft minecraft = Minecraft.getMinecraft();
        return minecraft != null && minecraft.player != null && minecraft.getConnection() != null;
    }

    /** 本设备没有这首 → 排队去要。重复调用无害。 */
    public static void request(String track) {
        if (track == null || JOBS.containsKey(track) || isAbsent(track)) {
            return;
        }
        if (!connected()) {
            // 没有连接时发包没有去处；引擎每 tick 都会再问，连上自然会进来
            return;
        }
        Long retryAt = RETRY_AT.get(track);
        if (retryAt != null && tick < retryAt.longValue()) {
            return;
        }
        if (RetryBackoff.exhausted(failures(track))) {
            // 连续失败到上限：停手。日志已在 fail() 里打过一行，这里静默——
            // 引擎每 tick 都会再问一次，跟着打就会变成每秒一行的刷屏
            return;
        }
        if (JOBS.size() >= MAX_ACTIVE) {
            return;
        }
        // 名字 → id：列表还没到时解析不出来，那就**这一轮什么都不做**。
        // 不能退化成"按名字要"（协议已经没有那条路了），也不能记成"服务端没有"——
        // 那会让这首在接下来的 60 秒里被当成不存在。
        TrackId id = ClientCatalog.idOf(track);
        if (id == null || TrackLibrary.hasCached(id)) {
            return;
        }
        if (ANNOUNCED.add(track)) {
            Log.debug("本设备没有曲目「" + track + "」id=" + id.shortHex()
                + "，向服务端请求");
        }
        Job job = new Job(track, id);
        job.lastChunkTick = tick;
        JOBS.put(track, job);
        sendNext(job);
    }

    /** 有取回任务在进行吗（「全部缓存」靠它做到一次只推一首，不然会自己跟自己抢唯一的下载槽）。 */
    public static boolean isBusy() {
        return !JOBS.isEmpty();
    }

    /** 这首已经在队列里了吗。 */
    public static boolean isActive(String track) {
        return track != null && JOBS.containsKey(track);
    }

    /**
     * 断开 / 换服时收拾现场：关掉在途的句柄、删掉半成品、清掉按 tick 记的冷却。
     *
     * <p><b>为什么要单独一个</b>：{@link #clearState()} 是 {@code /es reload} 用的，连"连续失败
     * 次数"一起清（那是玩家主动要求重来）。这里只收拾现场——失败计数跨会话仍然有效，
     * 一部始终坏的文件不该靠"退一下世界"把重试预算洗掉。
     *
     * <p><b>不收拾会怎样</b>：{@code RandomAccessFile} 与 {@code .part} 只在这里和 {@code fail()}
     * 里关。整段断开时 world 变 null，{@link #tick()} 不再被调用，于是那个句柄会一直开着、
     * 半成品一直躺着——玩家退到标题画面就再也等不到超时（超时计时也停了）。
     */
    public static void reset() {
        for (Job job : JOBS.values()) {
            closeQuietly(job);
            if (job.part != null) {
                job.part.delete();
            }
        }
        JOBS.clear();
        // 这三张表存的都是**世界 tick**：换了世界它们就是一堆未来/过去的绝对数
        ABSENT_UNTIL.clear();
        RETRY_AT.clear();
        ANNOUNCED.clear();
    }

    /** `/es reload` 调用：把"服务端没有/失败冷却"这类记忆清掉，允许立刻重试。 */
    public static void clearState() {
        for (Job job : JOBS.values()) {
            closeQuietly(job);
            if (job.part != null) {
                job.part.delete();
            }
        }
        JOBS.clear();
        ABSENT_UNTIL.clear();
        RETRY_AT.clear();
        FAILURES.clear();
        ANNOUNCED.clear();
    }

    /**
     * 收到一片（客户端线程）。
     *
     * <p>顺序校验交给 {@link DownloadJob}：它本来就为"串行分片"写的，索引错位/长度不符都会判失败。
     */
    public static void onChunk(PacketFileChunk message) {
        Job job = jobFor(message.trackId());
        if (job == null) {
            return;
        }
        job.lastChunkTick = tick;
        // 有回音就说明对面活着：挂起标记与连续超时计数一起清掉
        job.waiting = false;
        job.retryAt = 0L;
        job.timeouts = 0;
        if (message.totalBytes() < 0L) {
            ABSENT_UNTIL.put(job.track, tick + ABSENT_RETRY_TICKS);
            // 只进日志（见附录 F 的「聊天栏 vs 日志」）：这是后台自动发起的请求，玩家没在等这一条，
            // 而它每次走近大方块都会重来一遍。fail() 已经把曲目名与原因写进日志。
            fail(job.track, "服务端也没有这首（" + job.track + "）", false);
            return;
        }
        if (job.download == null) {
            job.download = new DownloadJob(job.track, message.totalBytes(), ChunkPlan.CHUNK_BYTES);
            job.download.begin();
            if (!openPart(job)) {
                fail(job.track, "无法写入音频文件目录");
                return;
            }
        }
        int index = message.index();
        int length = message.data().length;
        if (!job.download.acceptChunk(index, length)) {
            fail(job.track, job.download.lastError());
            return;
        }
        try {
            job.out.seek(ChunkPlan.chunkStart(index, ChunkPlan.CHUNK_BYTES));
            job.out.write(message.data());
            // 顺序分片：写到哪就算到哪（DownloadJob 已经把"索引跳跃"挡在外面）
            job.digest.update(message.data(), 0, length);
        } catch (IOException e) {
            fail(job.track, "写入失败：" + e.getMessage());
            return;
        }
        if (job.download.progressPercent() >= 100 && job.download.complete()) {
            finish(job);
            return;
        }
        sendNext(job);
    }

    /** 进度百分比；没有在下载返回 -1。 */
    public static int progressPercent(String track) {
        if (track == null) {
            return -1;
        }
        Job job = JOBS.get(track);
        if (job == null || job.download == null) {
            return job == null ? -1 : 0;
        }
        return job.download.progressPercent();
    }

    /** 服务端刚才说没有这首（过一阵会自动再问）。 */
    public static boolean isAbsent(String track) {
        if (track == null) {
            return false;
        }
        Long until = ABSENT_UNTIL.get(track);
        if (until == null) {
            return false;
        }
        if (tick >= until.longValue()) {
            ABSENT_UNTIL.remove(track);
            return false;
        }
        return true;
    }

    /** 这个 id 对应的下载现场；没有返回 null（迟到的片、或已失败的下载）。 */
    private static Job jobFor(TrackId id) {
        if (id == null) {
            return null;
        }
        for (Job job : JOBS.values()) {
            if (job.id.equals(id)) {
                return job;
            }
        }
        return null;
    }

    private static void sendNext(Job job) {
        int index = job.download == null ? 0 : job.download.expectedChunkIndex();
        job.waiting = false;
        job.retryAt = 0L;
        job.requests++;
        job.lastChunkTick = tick;
        ModNetwork.sendToServer(new PacketFileRequest(job.id, index));
    }

    /**
     * 这次等不到：**挂起但保留现场**（决策 AP）。
     *
     * <p>与 {@link #fail} 的分工：这里只处理"对面暂时没回音"，已收字节与 {@code .part} 都留着，
     * 到点从 {@code expectedChunkIndex()} 接着要；{@link #fail} 才删现场。
     */
    private static void stall(Job job) {
        job.timeouts++;
        long received = job.download == null ? 0L : job.download.receivedBytes();
        long total = job.download == null ? 0L : job.download.totalBytes();
        if (job.timeouts >= MAX_TIMEOUTS) {
            // 同样是后台事件：fail() 的日志里有曲目名与「连续 N 次没有响应」，聊天栏不再重复一遍
            fail(job.track, "服务端连续 " + MAX_TIMEOUTS + " 次没有响应");
            return;
        }
        job.waiting = true;
        job.retryAt = tick + RETRY_COOLDOWN_TICKS;
        Log.warn("下载挂起「" + job.track + "」：已收 " + received + "/" + total
            + " 字节，第 " + job.timeouts + " 次超时，" + (RETRY_COOLDOWN_TICKS / 20) + " 秒后从第 "
            + (job.download == null ? 0 : job.download.expectedChunkIndex()) + " 片续要");
    }

    /**
     * 缓存里的这份文件已判坏（决策 AQ）：删掉现场，立刻重新取一份。
     *
     * <p>调用前文件应已删掉——这里不删文件，只清掉"我记得它不可用/服务端没有"这类状态，
     * 否则 {@code request()} 会被 {@code hasCached} 或冷却期直接挡回去。
     */
    public static void refetch(String track) {
        if (track == null) {
            return;
        }
        Job job = JOBS.remove(track);
        if (job != null) {
            closeQuietly(job);
            if (job.part != null) {
                job.part.delete();
            }
        }
        RETRY_AT.remove(track);
        ABSENT_UNTIL.remove(track);
        ANNOUNCED.remove(track);
        // 失败计数也要清：文件是这份代码自己删的（CacheVerifier 判坏），不是传输失败。
        // 不清就留着，`request()` 在 RetryBackoff.exhausted 处直接 return——删掉的文件再也下不回来，
        // 只有 /es reload 能救。
        FAILURES.remove(track);
        Log.info("缓存已作废，重新取回曲目「" + track + "」");
        request(track);
    }

    private static boolean openPart(Job job) {
        File target = TrackLibrary.cachedFileOf(job.id);
        if (target == null || target.getParentFile() == null) {
            Log.warn("下载缓存目录未初始化，无法落地 id=" + job.id.shortHex());
            return false;
        }
        if (!target.getParentFile().isDirectory() && !target.getParentFile().mkdirs()) {
            return false;
        }
        job.part = new File(target.getParentFile(), job.id.hex() + ".ogg.part");
        try {
            job.part.delete();
            job.out = new RandomAccessFile(job.part, "rw");
            return true;
        } catch (IOException e) {
            Log.error("无法创建临时文件 " + job.part, e);
            return false;
        }
    }

    private static void finish(Job job) {
        File target = TrackLibrary.cachedFileOf(job.id);
        closeQuietly(job);
        if (target == null || job.part == null) {
            fail(job.track, "收齐了但没有目标路径");
            return;
        }
        // **收齐之后必须校验**（用的是一路算下来的摘要，不重读文件）：按 id 要来的东西
        // 不一定是这个 id 的内容（服务端换了文件、传输途中出了差错都有可能）。
        // 不校验的话，错内容会顶着正确的文件名一直播下去，永不自愈。
        TrackId actual = Hasher.finish(job.digest);
        if (!actual.equals(job.id)) {
            fail(job.track, "内容校验失败（要的是 " + job.id.shortHex() + "，收到 "
                + actual.shortHex() + "）");
            return;
        }
        if (target.exists() && !target.delete()) {
            fail(job.track, "旧文件删不掉");
            return;
        }
        if (!job.part.renameTo(target)) {
            fail(job.track, "改名失败（可能被杀软占用）");
            return;
        }
        JOBS.remove(job.track);
        // 新文件进来了：失败标记与旧元信息都得作废，否则引擎还会认为它坏/老时长
        // 成功取回：连续失败计数清零，否则一首歌偶尔失败几次会被后面的成功掩盖成全好，
        // 而"停手"那一步又会因为旧计数提前触发
        FAILURES.remove(job.track);
        // **只作废这一首**：刚落地的是新文件，别的曲目一个字节都没变。整表作废（clear）会让
        // 所有在播曲目重新整文件解码一遍——批量取回 20 首就是 20 轮全表重算
        TrackAnalysisCache.invalidate(job.track);
        // 不再 `TrackLibrary.rescan()`：缓存目录不参与"本地曲源"的扫描，引擎按 id 直接找得到它
        SpeakerPlayback.requestScan();
        // 成功也只在日志里留一行：取回一首歌是后台常态，而玩家已经能听见声音了
        Log.info("曲目已从服务端取回：id=" + job.id.shortHex()
            + " name=" + job.track
            + " bytes=" + target.length());
    }

    private static void fail(String track, String reason) {
        fail(track, reason, true);
    }

    /**
     * @param countFailure 是否算作一次"传输失败"。**服务端明确说没有这首时传 {@code false}**：
     *                     那种情况由 {@link #ABSENT_UNTIL} 每 60 秒温和地问一次，不该把重试次数烧光
     *                     ——否则管理员十分钟后补了歌，客户端已经停手，玩家得自己 {@code /es reload}
     */
    private static void fail(String track, String reason, boolean countFailure) {
        Job job = JOBS.remove(track);
        if (job != null) {
            closeQuietly(job);
            if (job.part != null) {
                job.part.delete();
            }
        }
        int fails = countFailure ? failures(track) + 1 : failures(track);
        if (countFailure) {
            FAILURES.put(track, Integer.valueOf(fails));
        }
        // 退避递增：常数冷却会让"一首始终失败"的歌每 10 秒重下整首（32 MiB），
        // 而取回是引擎每 tick 都会再问的，所以必须靠这里把节奏拉开（见 RetryBackoff）
        int delay = RetryBackoff.delayTicks(fails <= 0 ? 1 : fails);
        RETRY_AT.put(track, Long.valueOf(tick + delay));
        Log.warn("下载曲目失败「" + track + "」：" + reason
            + " fails=" + fails + " retry_in=" + (delay / 20) + "s");
        if (countFailure && RetryBackoff.exhausted(fails)) {
            // 到上限就停手：之后再失败也不会自动重试，必须 /es reload 或换一首
            Log.warn("下载已停止自动重试「" + track + "」：连续失败 " + fails
                + " 次；排除原因（服务端 store/ 里的文件、网络丢片）后 /es reload");
        }
    }

    /** 这首连续失败了几次（没有记录 = 0）。 */
    private static int failures(String track) {
        Integer value = FAILURES.get(track);
        return value == null ? 0 : value.intValue();
    }

    private static void closeQuietly(Job job) {
        if (job.out != null) {
            try {
                job.out.close();
            } catch (IOException e) {
                // 关不掉就算了，下一次会先 delete 再重建
            }
            job.out = null;
        }
    }
}
