package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.client.SpeakerPlayback;
import com.ginka.explainstone.client.gui.GuiText;
import com.ginka.explainstone.logic.AdmissionRules;
import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.logic.UploadQuota;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ChunkPlan;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketUploadChunk;
import com.ginka.explainstone.net.PacketUploadDone;
import com.ginka.explainstone.net.PacketUploadQuery;
import com.ginka.explainstone.net.PacketUploadReply;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

import net.minecraft.client.Minecraft;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.util.text.event.ClickEvent;

/**
 * 客户端上传：`/es upload <文件名>` → 问服务端收不收 → 一片片发 → 等收尾回执。
 *
 * <p><b>为什么先算 sha1 再问</b>：id 就是内容哈希，服务端靠它判"这份是不是已经有了"。
 * 本地算一遍（后台线程，32MB 约几十毫秒）比"传完 32MB 再说已经有"便宜太多。
 *
 * <p><b>为什么每 tick 只发几片</b>：一次把 32MB 全塞进网络会让这一 tick 卡住、也会把别人的
 * 游戏流量挤掉。{@link #CHUNKS_PER_TICK} × 28KB ≈ 112KB/tick（约 2.2MB/s），
 * 一首 5MB 的歌 2–3 秒传完，32MB 约 15 秒。
 *
 * <p><b>同时只传一首，其余排队</b>：带宽是共用的，两首并行只会两首都慢，也让"传完了吗"这类提示
 * 混在一起。所以同一时刻只有一个任务在传，点下来的其余任务按点击顺序排成队——上传页上标「等待上传」
 * 的就是这张队列，排几首就有几行。
 *
 * <p><b>排队的那几首也在点击那一刻就查账本</b>：算 sha1 与"服务端删过没有"都在点下去的那一瞬
 * 开始，而不是等排到队头——否则玩家点了一首删过的歌、几分钟后才被弹框问"还传吗"，那时他早忘了
 * 自己点过什么。等待上传与"等服务端受理"只影响**发片**，不影响检查。
 *
 * <p><b>队列有上限，判据是配额</b>：再排一首之后"本会话已传 + 队列中 + 这一首"仍要在个人配额之内
 * （{@link UploadQuota}）。不限的话，排进去的那些只会挨个被服务端拒收，玩家得读一串同样的失败。
 *
 * <p>线程：哈希、提交时的 Ogg 页头探测、分片读取都在各自的后台单线程；状态机、队列与发包
 * 全部在客户端主线程（与 {@link FileFetcher} 同一套约定）。
 */
public final class Uploader {

    /** 每 tick 发几片（28KB/片）。 */
    private static final int CHUNKS_PER_TICK = 4;
    /** 等回执的时限（tick）。200 tick = 10 秒：正常情况下服务端下一 tick 就回。 */
    private static final int TIMEOUT_TICKS = 200;
    /**
     * 哈希**真正开始执行**后的执行上限（毫秒）：排队等待不计时，只看读盘 + 摘要计算本身；
     * 60 秒足够慢盘算完 32 MiB，同时真正卡死的读盘仍能被看门狗收掉（G9-C5）。
     */
    static final long HASH_EXEC_TIMEOUT_MS = 60_000L;
    /**
     * 等玩家确认的时限（tick）：60 秒。
     *
     * <p>比回执时限长得多是刻意的：确认框是**给人读的**（"这首服务端删过，还传吗"），
     * 10 秒走不完很正常。超时按"取消"处理——不能让它一直占着队列。
     */
    private static final int CONFIRM_TICKS = 1200;

    // 六个相位只在 UploadPhases 里定义一次；这里保留同名引用，调用点不用动
    private static final int PHASE_CHECKING = UploadPhases.CHECKING;
    private static final int PHASE_READY = UploadPhases.READY;
    private static final int PHASE_WAIT_CONFIRM = UploadPhases.WAIT_CONFIRM;
    private static final int PHASE_WAIT_ACCEPT = UploadPhases.WAIT_ACCEPT;
    private static final int PHASE_SENDING = UploadPhases.SENDING;
    private static final int PHASE_WAIT_DONE = UploadPhases.WAIT_DONE;

    private static final class Job {
        final File file;
        final String name;
        final long size;
        /**
         * **不进聊天栏**：界面点出来的、以及自动挑中的任务，全部消息都改投
         * {@link UploadNotice}（上传页底部那行）。
         *
         * <p>实测反馈：界面点一首超限的文件，聊天栏冒出一句"文件太大"——人正盯着上传页，
         * 那句话却出现在另一个地方；点十首就是十句。失败原因本来就该写在这一页上。
         * 只有命令（{@code /es upload}）还走聊天栏：那是玩家主动提问的地方。
         */
        final boolean quiet;
        /**
         * **自动上传挑中的**（投放口冒出个新文件），不是人点的。
         *
         * <p>唯一差别在"删过的内容"上：人点的可以先问一句再传；自动的**不问也不传**——
         * 弹框会打断玩家手里的事，而"悄悄把管理员删掉的歌传回来"更糟（决策 AV）。
         */
        final boolean auto;
        /**
         * 玩家已经确认过"服务端删过这首，仍要传回"。
         *
         * <p>它只影响**第一道比对**：客户端账本镜像命中时不再问。真正的裁决仍在服务端，
         * 服务端若仍回 {@code NEED_CONFIRM}（镜像过期），这里还会再问一次。
         */
        boolean confirmed;
        TrackId id;
        /** 下一片待派发给后台读的索引（主线程记账；派发后递增）。 */
        int readNext;
        int readsInFlight;
        /** 后台读失败后不再接收结果；任务作废 / 收尾由 {@link #readerReleased} 标记。 */
        boolean readFailed;
        /** 主线程已收到的、按 index 排好序的待发块，以及乱序暂存的块（同线程 IO 一般不会乱序）。 */
        final Deque<ReadChunk> ready = new ArrayDeque<ReadChunk>();
        final Map<Integer, ReadChunk> buffered = new TreeMap<Integer, ReadChunk>();
        int nextResult;
        /**
         * 后台读线程专用句柄：打开 / seek / 读 / 关闭都在 {@code explainstone-upload-io} 线程里。
         * 主线程不直接碰它，只置 {@link #readerReleased} 并排一个关闭任务。
         */
        volatile RandomAccessFile ioIn;
        /** 任务收尾后为 true：后台任务看到就放弃，关闭任务负责收掉句柄。 */
        volatile boolean readerReleased;
        int nextChunk;
        int chunkCount;
        int phase = PHASE_CHECKING;
        long lastTick;
        /** 后台哈希是否已经真正开始执行（排队等待期间保持 false，不计执行超时）。 */
        volatile boolean hashStarted;
        /** 哈希真正开始执行的单调毫秒时刻（看门狗从这一刻起算）。 */
        volatile long hashStartedAtMs;
        /** 读盘哈希任务是否已作废（取消 / 断线 / 重置）：任务里每块检查，取消后尽快停手。 */
        volatile boolean hashCancelled;
        /** 创建这个任务时的哈希会话代次；换服 / 重置后旧任务即使还没跑到也不再读盘。 */
        final int hashEpoch;
        /**
         * 这一首的确认框**真的上过屏**没有（{@link #markConfirmShown} 置真）。
         *
         * <p>超时只对已上屏的队头生效：玩家开着背包 / 聊天时 {@code ClientSetup} 不弹框，
         * 那段时间不能算进 60 秒——否则他还没见过框，任务就被静默取消了。
         */
        boolean confirmShown;
        /**
         * "开始发片"这条日志打过了没有。
         *
         * <p>**聊天栏一条都不打**：进度由上传页的顶部行显示，聊天栏只留失败与排队这种"人必须知道"的事。
         * 这里只写客户端日志（`upload chunking name=… chunks=…`），排障时够用。
         */
        boolean announcedUploading;
        /**
         * 这一首的**关联标识**：跟着询问发出去，服务端的每句回话都原样带回来。
         *
         * <p>为什么必须有：回执没有关联字段时，{@link #onReply} 只能按"通道里现在是谁"来判。
         * 一首在等受理时压过 10 秒被判超时、队列在同一 tick 接上下一首之后，上一首的迟到回执
         * 会被当成这一首的——`DONE` 把它记成"传成功"（其实一片都没发），`NAME_TAKEN` / `TOO_LARGE`
         * 直接把它判死并显示上一首的理由。服务端会话按玩家开、超时 30 秒，迟到回执是常态。
         *
         * <p>一个任务一个号，**整个任务期间不变**（确认后重新询问也用同一个）：所以它标识的是
         * "这一首"，不是"这一次询问"。从 1 起，0 留给"对端不认这个字段"。
         */
        final int token;

        Job(File file, String name, long size, boolean quiet, boolean auto) {
            this.file = file;
            this.name = name;
            this.size = size;
            this.quiet = quiet;
            this.auto = auto;
            this.token = nextToken();
            this.hashEpoch = hashSessionEpoch;
        }
    }

    /** 后台读线程交回主线程的一块：{@code error != null} 表示这一片读失败。 */
    private static final class ReadChunk {
        final int index;
        final byte[] data;
        final String error;

        ReadChunk(int index, byte[] data, String error) {
            this.index = index;
            this.data = data;
            this.error = error;
        }
    }

    /** 后台读线程交回主线程的一条结果：目标任务 + 那一块（结果队列的元素）。 */
    private static final class ReadResult {
        final Job target;
        final ReadChunk chunk;

        ReadResult(Job target, ReadChunk chunk) {
            this.target = target;
            this.chunk = chunk;
        }
    }

    /** 正在占用上传通道的那一首（可能还在算哈希 / 等确认，不一定已经在发片）。 */
    private static Job job;
    /**
     * 算 sha1 的**单线程**：检查前移到点击那一刻之后，连点十首就是十次整文件读——
     * 十个线程同时读 32MB 会把磁盘打满。排成一条队，
     * 一次一首，几十到几百毫秒一首，与"点下去就查"的体感并不冲突。
     */
    private static final ExecutorService HASHER = Threads.single("explainstone-upload-hash");
    /**
     * 上传分片读的**单线程**：慢盘或网络盘上每 tick 在主线程 seek/readFully 4×28KB 会卡帧，
     * 所以只在这里打开句柄、按偏移读块，读完交回主线程发包；同一任务内按 FIFO 保序。
     */
    private static final ExecutorService IO = Threads.single("explainstone-upload-io");
    /** 提交时的 Ogg 页头探测（读 8KB）：从点击那一刻的主线程挪到独立后台线程。 */
    private static final ExecutorService PROBE = Threads.single("explainstone-upload-probe");
    /** 后台最多预读几块（8×28KB≈224KB）：够主线程连续发几 tick，又不会把整个文件读进内存。 */
    private static final int PREFETCH_CHUNKS = 8;
    /**
     * 排队中的任务，FIFO。**界面上的「等待上传」就是这张表**：排了几首就有几行。
     *
     * <p>个数不写死——能不能再排一首由 {@link #admit(long)} 判：都传完也不超个人配额才收。
     * 队里的任务**在点下去那一刻就已经开始算哈希、比账本**，只是不占带宽。
     */
    private static final Deque<Job> queue = new ArrayDeque<Job>();
    /**
     * 等着玩家回答"这首服务端删过，还传吗"的任务，FIFO。
     *
     * <p>为什么是一张表而不是一个字段：点在队里的任务现在也在点击那一刻查账本，一次连点几首
     * 删过的歌就会同时有几个待答。对话框一次只画队头那条，答完再画下一条（同一套 `ConfirmScreen`）。
     * 待答的可能是正在占通道的那首，也可能是队里排着的——两者的区别只在"答完立刻去问服务端"
     * 还是"等轮到它时再问"。
     */
    private static final Deque<Job> confirmQueue = new ArrayDeque<Job>();
    /**
     * 后台分片读交回主线程的结果队列（主线程在 {@link #tick()} 开头取走）。
     *
     * <p>不用 {@code Minecraft.addScheduledTask}：那要求客户端实例存在，实例为空时结果直接丢掉，
     * {@code readsInFlight} 永不归零、预读窗口卡死；静态队列也不依赖 Minecraft 即可单测。
     */
    private static final ConcurrentLinkedQueue<ReadResult> READ_RESULTS =
        new ConcurrentLinkedQueue<ReadResult>();
    private static long tick;
    /**
     * 本会话里"已经算进账"的用量：传成功一首加一首。
     *
     * <p>客户端不知道玩家入服前传过多少，所以这只是**下界估计**：起手按 0 算（因此队列最多排到一整份
     * 配额），一旦服务端回过 {@code QUOTA_*}，就换成服务端给的真实用量，并把队里已经放不下的摘掉。
     */
    private static long sessionBytes;
    private static int sessionTracks;
    /**
     * 本服**单文件上限**：起手按协议常量（32 MiB），服务端回过 {@code TOO_LARGE} 之后换成它给的真实值。
     *
     * <p>为什么要记：投放口总上限可能小于 32 MiB（U3/U4 之后单文件上限 = {@code min(32 MiB, 总上限)}）。
     * 不记的话，界面会把这些文件显示成"可上传"，点下去才被拒——一句又一句"文件太大"。
     * 记下来之后，下次重排列表它们就直接是「不可上传 / 超过 X MiB」。
     */
    private static long singleFileLimit = TransferLimits.MAX_TRACK_BYTES;
    /** 上一次发出去的关联标识（见 {@link Job#token}）。溢出后跳过 0——0 是"对端不认这个字段"。 */
    private static int tokenSeq;
    /** 哈希会话代次：{@link #reset()} 递增，换服 / 重置后旧任务排队的哈希任务不再读盘（G9-C5）。 */
    private static volatile int hashSessionEpoch;

    private Uploader() {
    }

    /** 给新任务一个号：**不用 0**，其余从 1 单调递增（溢出绕回 1 也不影响判定）。 */
    private static int nextToken() {
        tokenSeq++;
        if (tokenSeq <= 0) {
            tokenSeq = 1;
        }
        return tokenSeq;
    }

    /** 有没有正在进行的上传（命令用来回"先等这首传完"）。 */
    public static boolean isBusy() {
        return job != null;
    }

    /** 正在传的名字，没有就 {@code null}（上传界面据此标「上传中」）。 */
    public static String currentName() {
        return job == null ? null : job.name;
    }

    /**
     * **真的在发片**的那一首；算哈希 / 等确认 / 等服务端受理时返回 {@code null}。
     *
     * <p>界面用它画「上传中」与顶部进度行：点击一行之后要先算 sha1、比对删除账本、再等服务端
     * 回一句"收不收"，这几步里"上传中"是假话——那几行应当是「等待上传」，顶部也还不该有进度。
     * 只有服务端回过 {@code ACCEPT}（进入 {@link #PHASE_SENDING}）才算开始传。
     */
    public static String uploadingName() {
        Job current = job;
        return current == null || current.phase < PHASE_SENDING ? null : current.name;
    }

    /**
     * **所有"占着位置但还没开始传"的名字**：正在算哈希 / 等确认 / 等服务端受理的这一首，
     * 加上队列里排着的。
     *
     * <p>上传页把它们统一画成「等待上传」——这正是玩家看到的真相：点了，还没开始传。
     */
    public static Set<String> pendingNames() {
        Set<String> names = new HashSet<String>();
        Job current = job;
        if (current != null && current.phase < PHASE_SENDING) {
            names.add(current.name);
        }
        for (Job next : queue) {
            names.add(next.name);
        }
        return names;
    }

    /**
     * **通道里与队里的全部名字**（含已经开始发片的那一首）。
     *
     * <p>与 {@link #pendingNames()} 的区别只在"正在发片的算不算"：那个是给界面画状态的
     * （发片的那首画「上传中」），这个是给**批量上传**数账的——点完二十首，要有办法回答
     * "到底几首进了队"，否则只能是"我点了"而不是"它收了"。
     */
    public static Set<String> inFlightNames() {
        Set<String> names = new HashSet<String>();
        Job current = job;
        if (current != null) {
            names.add(current.name);
        }
        for (Job next : queue) {
            names.add(next.name);
        }
        return names;
    }

    /**
     * 正在等玩家回答"删过的这首还传吗"；有就返回名字，否则 {@code null}（界面弹确认框用）。
     *
     * <p>可能来自正在占通道的那首，也可能来自队里排着的——对玩家来说没有区别，都是"你点的这首"。
     */
    public static String confirmName() {
        Job pending = confirmQueue.peekFirst();
        return pending == null ? null : pending.name;
    }

    /**
     * 确认框**真的弹出来了**（{@code ClientSetup} 在 {@code displayGuiScreen} 之前调）。
     *
     * <p>超时要从"上屏"那一刻算：队头可能已经等了一会儿（玩家开着背包 / 聊天，界面没弹），
     * 那段时间不该算进 60 秒——否则框还没出现就先被判超时了。因此同时把
     * {@link Job#confirmShown} 置真；在它置真之前 {@link #tick()} 不判超时。
     */
    public static void markConfirmShown() {
        Job pending = confirmQueue.peekFirst();
        if (pending != null) {
            pending.confirmShown = true;
            pending.lastTick = tick;
        }
    }

    /**
     * 当前待答队头的任务号（没有就返回 -1）。
     *
     * <p>界面把它带进 {@code ConfirmScreen}，回答时原样交回 {@link #answerConfirm(int, boolean)}：
     * 这样可以认出"迟到的回答"——框还挂着，但队头已经换人或空了。
     */
    public static int confirmToken() {
        Job pending = confirmQueue.peekFirst();
        return pending == null ? -1 : pending.token;
    }

    /** 把下一首（如果有）作为新的队头：它还没上屏，超时从现在起不生效，等弹框时重新计。 */
    private static void armConfirmHead() {
        Job next = confirmQueue.peekFirst();
        if (next != null) {
            next.confirmShown = false;
            next.lastTick = tick;
        }
    }

    /**
     * 回答确认框。{@code yes=false} 与超时走同一条路：**不传，队列继续**。
     *
     * <p>{@code token} 必须等于当前队头的任务号：超时 / 被摘 / 已答之后才到的回答
     * **静默丢弃**，不能记到下一首头上（否则玩家晚点一下"否"就把下一首取消了）。
     *
     * <p>回答"传"的那一刻就**乐观抹掉账本那一条**（由 {@link #requestAccept} 做）：服务端收下之后
     * 必定抹掉它，而等下一份推送（最多 10 秒）才更新的话，这段时间里再点同一首还会被问一遍。
     *
     * <p>只有客户端主线程调（对话框按钮 / ESC）。
     */
    public static void answerConfirm(int token, boolean yes) {
        Job pending = confirmQueue.peekFirst();
        if (pending == null || pending.token != token) {
            return;
        }
        confirmQueue.pollFirst();
        pending.confirmShown = false;
        armConfirmHead();
        if (!isLive(pending)) {
            return;
        }
        if (yes) {
            pending.confirmed = true;
            pending.phase = PHASE_READY;
            // **点完「传回去」就抹**：队里那首也一样，不等轮到它发片（需求就是"点了就删"）
            forgetDeleted(pending);
            // 排在队里的那首：轮到它时 activate() 会去问服务端；占着通道的那首：现在就问
            if (pending == job) {
                requestAccept(pending);
            }
            return;
        }
        cancel(pending, GuiText.format("msg.explainstone.upload.deleted_canceled", pending.name));
    }

    /** 排队中还有几首（界面顶部只报这个数，不点名）。 */
    public static int queuedCount() {
        return queue.size();
    }

    /** 已发片数 / 总片数（0–100）；不在发片 / 收尾阶段时返回 -1。 */
    public static int progressPercent() {
        Job current = job;
        if (current == null || current.chunkCount <= 0) {
            return -1;
        }
        // 收尾（片发完、等服务端复核）也算 100%：这时显示"进度未知"会让刚满格的一条跳回去
        if (current.phase != PHASE_SENDING && current.phase != PHASE_WAIT_DONE) {
            return -1;
        }
        int percent = (int) (current.nextChunk * 100L / current.chunkCount);
        return percent < 0 ? 0 : (percent > 100 ? 100 : percent);
    }

    /**
     * 开始一次上传。校验都在这里做完，**不合格就不发包**（省得玩家等一圈才看到"名字不合法"）。
     */
    public static void start(File file, String rawName) {
        submit(file, rawName, null, false, false, false);
    }

    /**
     * 玩家已经确认过"服务端删过这首，仍要传回"（{@code /es upload <名字> confirm}）。
     *
     * <p>确认只跳过一次**本地**账本比对；服务端若仍然回 {@code NEED_CONFIRM}（本地那份过期了），
     * 这里还会再问一次——两边都不拦，才真的传。
     */
    public static void startConfirmed(File file, String rawName) {
        submit(file, rawName, null, false, false, true);
    }

    /**
     * 上传页点出来的上传：**聊天栏一条都不发**，成败都写在上传页上。
     *
     * <p>页面上已经有行状态（上传中 / 等待上传）、顶部进度行，失败原因另有底部那行（{@link UploadNotice}）。
     * 唯一还在聊天栏说话的上传入口是命令 {@code /es upload}。
     */
    public static void startQuiet(File file, String rawName) {
        // 新的一次尝试开始，上一条结论先撤掉：否则"文件太大"会一直挂在状态行上，
        // 看起来像这一次也失败了
        UploadNotice.clear();
        submit(file, rawName, null, true, false, false);
    }

    /**
     * 自动上传挑中的那一首：与界面同一条通道（不进聊天栏），**删过的内容直接跳过**。
     *
     * <p>自动上传没有人在等它——它是"拷贝进目录就自动传"的顺手事。为它每首回一句
     * "开始上传 / 已排队"，等于让玩家为一次没按过的动作读两行字。
     *
     * <p>但它也不能替玩家做"复活被删内容"的决定：命中删除账本时只在上传页提示一句、不发包
     * （决策 AV：已删内容只有用户自己点才传）。
     */
    public static void startAuto(File file, String rawName) {
        submit(file, rawName, null, true, true, false);
    }

    /** 本服当前的单文件上限（字节）。界面用它提前标「不可上传」，别让人点了才被拒。 */
    public static long singleFileLimit() {
        return singleFileLimit;
    }


    /**
     * 收下一个任务：校验 → 占通道或排队 → **在点击这一瞬开始算哈希、比账本**。
     *
     * <p>校验都在这里做完，**不合格就不发包、不排队**（省得玩家等一圈才看到"名字不合法"）。
     * 校验与"占位"合在一处：队里的任务也要立刻算哈希，
     * 而"立刻算哈希"要求先有一个确定归属（占通道还是排队）的任务对象。
     */
    private static void submit(File file, String rawName, TrackId knownId, boolean quiet,
                               boolean auto, boolean confirmed) {
        if (file == null || !file.isFile()) {
            notify(quiet, GuiText.format("msg.explainstone.upload.not_found",
                file == null ? String.valueOf(rawName) : file.getAbsolutePath()));
            return;
        }
        String name = file.getName();
        // 与下发侧同一条规则：单层文件名、.ogg 结尾、不超过 128 字
        if (TrackNames.sanitize(name) == null) {
            notify(quiet, GuiText.format("msg.explainstone.upload.bad_name", name));
            return;
        }
        long size = file.length();
        if (size <= 0L) {
            notify(quiet, GuiText.format("msg.explainstone.upload.empty", name));
            return;
        }
        if (size > singleFileLimit) {
            notify(quiet, GuiText.format("msg.explainstone.upload.too_large", name,
                mib(singleFileLimit)));
            return;
        }
        boolean busy = job != null || !queue.isEmpty();
        // **同一首不排第二遍**：双击同一行、或界面点了之后自动上传又挑中它，
        // 都会走成"传完再传一遍"，然后在聊天栏里多出一条"已经有这份内容"。
        if (busy && inFlight(name)) {
            if (!quiet) {
                reply(GuiText.format("msg.explainstone.upload.busy", blocker()));
            }
            return;
        }
        if (busy) {
            UploadQuota.Verdict verdict = admit(size);
            if (verdict != UploadQuota.Verdict.FITS) {
                // **排不下必须说**：界面上没有别的地方能说清"这一首没进队列"
                notify(quiet, verdict == UploadQuota.Verdict.BYTES
                    ? GuiText.format("msg.explainstone.upload.queue_bytes", name,
                        mib(UploadQuota.PER_PLAYER_BYTES))
                    : GuiText.format("msg.explainstone.upload.queue_tracks", name,
                        String.valueOf(UploadQuota.PER_PLAYER_TRACKS)));
                Log.info("upload queue refused name=" + name + " size=" + size + " reason="
                    + (verdict == UploadQuota.Verdict.BYTES ? "quota-bytes" : "quota-tracks")
                    + " queued=" + queue.size() + " held_bytes=" + sessionBytes
                    + " held_tracks=" + sessionTracks);
                return;
            }
        }
        final Job fresh = new Job(file, name, size, quiet, auto);
        fresh.confirmed = confirmed;
        // 手动传过的文件从自动上传的候选里划掉（键 = 名字+大小+mtime，见 AutoUploader）
        AutoUploader.markHandled(file);
        fresh.chunkCount = ChunkPlan.chunkCount(size, ChunkPlan.CHUNK_BYTES);
        fresh.lastTick = tick;
        if (busy) {
            // 正在传一首（或两队之间的空档）：不插队，这一首排到队尾（决策 AX）
            String blocker = blocker();
            queue.addLast(fresh);
            if (!quiet) {
                reply(GuiText.format("msg.explainstone.upload.queued", name,
                    String.valueOf(queue.size()), blocker));
            }
            Log.debug("upload queued name=" + name + " size=" + size
                + " position=" + queue.size());
        } else {
            job = fresh;
        }
        // **上传前按 Ogg 页结构看一眼**（与投放口/认领同一口径，见 logic/AdmissionRules）：扩展名是 .ogg、
        // 内容却不是（最常见的是 mp3 改名，或只在开头塞了 `OggS` 的垃圾），服务端收齐后会拒收。
        // 这里**不阻断**（玩家可能就是想在服务端那边拿个明确的"不收"），
        // 但必须当场说一句，别让他等十几秒才看到失败。
        // 放在任务建立之后：探测的回调要按任务存活判断，取消 / 换服之后不能再往界面写提示（G9-C3）。
        // 探测读 8KB 页头放后台线程：主线程读会把"点一下上传"变成磁盘等待。
        checkOggAsync(fresh);
        // **账本检查在点击那一刻开始**：哪怕这一首排着队、几分钟后才发片，哈希与"删过没有"
        // 也在这里就做——确认框问的是"你刚点的这首"，不是"轮到的那首"。
        prepare(fresh, knownId);
    }

    /**
     * 起一次"算身份 + 查账本"。**不管这任务占没占通道**都在点击那一刻调。
     *
     * @param knownId 已经算过的哈希（自动上传在后台算过），非空时直接进下一步
     */
    private static void prepare(final Job fresh, TrackId knownId) {
        if (knownId != null) {
            // 自动上传已经算过哈希（用于核删除账本）：不必再读一遍整个文件
            fresh.id = knownId;
            onChecked(fresh);
            return;
        }
        // 不打"正在计算标识"：上传只给三条消息（开始 / 上传中 / 完成），
        // 哈希 32MB 也就几百毫秒，多一句只会把三条冲成四条
        // 哈希走后台：32MB 在主线程要卡一帧多，而这一瞬间玩家还在等"开始传了吗"
        try {
            ClientThreads.execute(HASHER, new Runnable() {
                @Override
                public void run() {
                    if (fresh.hashCancelled || fresh.hashEpoch != hashSessionEpoch) {
                        // 还没轮到就已经取消 / 换服：不读慢盘，也不回主线程
                        return;
                    }
                    fresh.hashStarted = true;
                    fresh.hashStartedAtMs = System.nanoTime() / 1000000L;
                    final TrackId id;
                    try {
                        id = Hasher.sha1Of(fresh.file, new Hasher.Cancellation() {
                            @Override
                            public boolean isCancelled() {
                                return fresh.hashCancelled || fresh.hashEpoch != hashSessionEpoch;
                            }
                        });
                    } catch (IOException e) {
                        if (fresh.hashCancelled || fresh.hashEpoch != hashSessionEpoch) {
                            // 取消导致的提前停手不是读盘失败；任务已作废，不再报错
                            return;
                        }
                        ClientThreads.postToMain(new Runnable() {
                            @Override
                            public void run() {
                                // 期间玩家可能取消 / 断线 / 换服：这个任务已经不作数了
                                if (isLive(fresh)) {
                                    fail(fresh, GuiText.format("msg.explainstone.upload.read_failed",
                                        String.valueOf(e.getMessage())));
                                }
                            }
                        });
                        return;
                    }
                    // 哈希在后台算，**比对回主线程做**：`DeletedMirror` 的读路径无锁（写时复制），
                    // 一次查表是纳秒级；放在这里判反而更准——账本在这几百毫秒里可能刚被推送换过
                    ClientThreads.postToMain(new Runnable() {
                        @Override
                        public void run() {
                            if (!isLive(fresh)) {
                                return;
                            }
                            fresh.id = id;
                            onChecked(fresh);
                        }
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            // 关停中：这个任务也不会再有机会发片了，直接摘掉
            if (isLive(fresh)) {
                fail(fresh, GuiText.format("msg.explainstone.upload.read_failed",
                    String.valueOf(e.getMessage())));
            }
        }
    }

    /**
     * 身份与账本都有了之后：要么去问玩家（删过的），要么标记"可以问服务端收不收"。
     *
     * <p>队里的任务也走这里：标记成 {@link #PHASE_READY} 就停在那里，轮到它时 {@link #activate}
     * 替它去问服务端——**不重新算哈希、也不重新比账本**（那是点击那一刻的结论）。
     */
    private static void onChecked(Job fresh) {
        if (!fresh.confirmed && DeletedMirror.contains(fresh.id)) {
            askConfirm(fresh, false);
            return;
        }
        fresh.phase = PHASE_READY;
        if (fresh == job) {
            requestAccept(fresh);
        }
    }

    /** 这个任务还作数吗：占着通道，或还排在队里。断线 / 取消 / 超时之后都不是。 */
    private static boolean isLive(Job target) {
        return target == job || queue.contains(target);
    }

    /** 当前卡着的是哪首（回话里用）：正在占通道的优先，其次是队头。 */
    private static String blocker() {
        return job != null ? job.name : (queue.isEmpty() ? "?" : queue.peekFirst().name);
    }

    /** 这个名字是不是已经在通道里 / 队里了。 */
    private static boolean inFlight(String name) {
        return (job != null && name.equals(job.name)) || indexInQueue(name) >= 0;
    }

    /**
     * 玩家确认过「传回去」：把客户端账本那一条**当场**抹掉（乐观更新，幂等）。
     *
     * <p>两处调：{@link #answerConfirm}（点按钮的那一刻，排在队里的那首也算）与
     * {@link #requestAccept}（命令通道 / 服务端回 `NEED_CONFIRM` 之后重发的那一刻）。
     * 抹早了不怕：失败时 {@link #fail} 会强制拉一份，服务端下一版账本也会整份覆盖回来。
     */
    private static void forgetDeleted(Job fresh) {
        if (!fresh.confirmed || fresh.id == null) {
            return;
        }
        DeletedMirror.forget(fresh.id);
    }

    /**
     * "服务端删过这首"：**先问，再传**。
     *
     * <p>三条路各有各的问法，因为能打断人的方式不同：
     * <ul>
     *   <li>自动上传 → **静默跳过**：不弹框、不写状态行，连一句"已跳过"都不留。
     *       自动通道是"玩家拷了歌就走"的路径，他不在这条消息前面，提示只会变成噪音；
     *       要传回就自己去上传页手动点那一行，那里的提示本来就够。</li>
     *   <li>命令 → 聊天栏给出可点的"确认上传"（玩家正在聊天栏里，答案应该在同一个地方）；</li>
     *   <li>界面 → 弹一个确认框（玩家正看着这一页）。</li>
     * </ul>
     *
     * @param fromServer 服务端回的 {@code NEED_CONFIRM}（本地镜像过期了）；文案不同，但处理相同
     */
    private static void askConfirm(Job fresh, boolean fromServer) {
        if (!isLive(fresh)) {
            return;
        }
        if (fresh.auto) {
            // 自动通道不替玩家做"复活"的决定（决策 AV），也不通知任何人：只留一行日志
            cancelSilently(fresh, "deleted-auto");
            return;
        }
        if (!fresh.quiet) {
            // 命令通道：聊天栏给一条带按钮的话，然后把这次任务收掉（不占队列、不超时占位）
            replyDeletedPrompt(fresh.name);
            detach(fresh);
            closeQuietly(fresh);
            Log.info("upload needs confirm name=" + fresh.name
                + " id=" + (fresh.id == null ? "-" : fresh.id.shortHex())
                + " via=chat" + (fromServer ? " server" : ""));
            return;
        }
        // 界面通道：等玩家在确认框里回答（ClientSetup 每 tick 看 confirmName()）。
        // **队里的那首也进这张表**：问的是"你刚点的这首"，与它有没有轮到发片无关
        fresh.phase = PHASE_WAIT_CONFIRM;
        fresh.confirmShown = false;
        fresh.lastTick = tick;
        confirmQueue.addLast(fresh);
        Log.info("upload needs confirm name=" + fresh.name
            + " id=" + (fresh.id == null ? "-" : fresh.id.shortHex())
            + " via=dialog" + (fromServer ? " server" : ""));
    }

    /**
     * 问服务端收不收（带"我已确认"标记：服务端据此跳过账本拦截）。
     *
     * <p>玩家确认过的那一首在这里**乐观抹掉客户端账本那条**：服务端收下后必定抹掉它，而等下一份
     * 推送（最多 10 秒）才更新的话，这段时间里再点同一首还会被问一遍。抹早了也不怕——失败时
     * {@link #fail} 会重新要一份账本，服务端下一版推送也会整份覆盖。
     */
    private static void requestAccept(Job fresh) {
        if (job != fresh) {
            return;
        }
        // 命令通道（`/es upload … confirm`）与服务端回 NEED_CONFIRM 之后的那条路也在这里抹；
        // 界面确认早已在回答那一刻抹过了（见 answerConfirm），这里再抹一次是幂等的
        forgetDeleted(fresh);
        fresh.phase = PHASE_WAIT_ACCEPT;
        fresh.lastTick = tick;
        ModNetwork.sendToServer(new PacketUploadQuery(fresh.id, fresh.name, fresh.size,
            fresh.confirmed, fresh.token));
        Log.debug("upload query name=" + fresh.name
            + " id=" + (fresh.id == null ? "-" : fresh.id.shortHex())
            + " bytes=" + fresh.size + " confirmed=" + fresh.confirmed
            + " token=" + fresh.token
            + " via=" + (fresh.auto ? "auto" : (fresh.quiet ? "gui" : "cmd")));
    }

    /**
     * 命令通道的确认提示：一句说明 + 一个可点的「确认上传」。
     *
     * <p>可点只在名字里没有空格时给：点击执行的是 `/es upload &lt;名字&gt; confirm`，
     * 名字带空格会被解析成另一个文件名。带空格时只留文字说明，让人自己敲。
     */
    private static void replyDeletedPrompt(String name) {
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.player == null) {
            return;
        }
        TextComponentString text = new TextComponentString(
            Explainstone.CHAT_PREFIX + GuiText.format("msg.explainstone.upload.deleted_confirm", name));
        if (name.indexOf(' ') < 0) {
            TextComponentString yes = new TextComponentString(
                GuiText.format("msg.explainstone.upload.deleted_confirm_yes"));
            yes.getStyle().setColor(TextFormatting.AQUA);
            yes.getStyle().setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND,
                "/es upload " + name + " confirm"));
            text.appendSibling(new TextComponentString(" "));
            text.appendSibling(yes);
        }
        minecraft.player.sendMessage(text);
    }

    /**
     * 队列还能不能再收一首：**都传完之后不超个人配额**。
     *
     * <p>账怎么算：本会话已传成功的（入服前传过多少客户端不知道，起手按 0）+ 队里已经排着的 + 这一首。
     * 服务端报过真实用量之后（{@link #noteServerUsage}）就以服务端为准。
     */
    private static UploadQuota.Verdict admit(long size) {
        long heldBytes = sessionBytes;
        int heldTracks = sessionTracks;
        // 正在占通道的那一首也要算：只算"传成功的 + 队里的"会漏掉它
        if (job != null) {
            heldBytes += job.size;
            heldTracks++;
        }
        for (Job next : queue) {
            heldBytes += next.size;
            heldTracks++;
        }
        return UploadQuota.admit(heldBytes, heldTracks, size);
    }

    /** 队里有没有这个名字（有就返回从 0 数的位置，没有返回 -1）。 */
    private static int indexInQueue(String name) {
        int index = 0;
        for (Job next : queue) {
            if (next.name.equals(name)) {
                return index;
            }
            index++;
        }
        return -1;
    }

    /**
     * 服务端报的真实用量，**以它为准**：入服前传过多少、中途管理员删过没有，只有服务端知道。
     * 负数表示这次没给这一项（例如 {@code QUOTA_BYTES} 只说字节、不说首数）。
     */
    private static void noteServerUsage(long usedBytes, int usedTracks) {
        if (usedBytes >= 0L) {
            sessionBytes = usedBytes;
        }
        if (usedTracks >= 0) {
            sessionTracks = usedTracks;
        }
    }

    /**
     * 按刚知道的用量，把队里已经放不下的那几首摘掉（放得下的保留原顺序）。
     *
     * <p>不摘的话它们会挨个被服务端拒收——一次配额失败变成 N 次，玩家得读 N 条一模一样的失败。
     */
    private static int pruneQueue() {
        if (queue.isEmpty()) {
            return 0;
        }
        // 判定在 UploadQuota.keepable（贪心：放不下的跳过，后面更小的仍可能留下；
        // 用"放到第一首放不下就截断"会把一首大文件后面的全挤掉）
        Job[] all = queue.toArray(new Job[queue.size()]);
        long[] sizes = new long[all.length];
        for (int i = 0; i < all.length; i++) {
            sizes[i] = all[i].size;
        }
        long heldBytes = sessionBytes;
        int heldTracks = sessionTracks;
        // 与 admit 同一口径：正在通道里的那一首也占着配额（见 UploadQuota.keepable 的 held 参数）
        if (job != null) {
            heldBytes += job.size;
            heldTracks++;
        }
        int[] keepIndex = UploadQuota.keepable(sizes, heldBytes, heldTracks);
        if (keepIndex.length == all.length) {
            return 0;
        }
        List<Job> keep = new ArrayList<Job>(keepIndex.length);
        int cursor = 0;
        for (int i = 0; i < all.length; i++) {
            if (cursor < keepIndex.length && keepIndex[cursor] == i) {
                keep.add(all[i]);
                cursor++;
            } else {
                // 被摘掉的任务如果还在等确认，必须同步从 confirmQueue 里摘掉：
                // 否则确认框会对着一个已经不在队里的任务弹出来（回答也只会静默落空）
                detach(all[i]);
                Log.info("upload queue dropped name=" + all[i].name + " size=" + all[i].size
                    + " reason=quota");
            }
        }
        int dropped = all.length - keep.size();
        queue.clear();
        queue.addAll(keep);
        return dropped;
    }

    /** 摘完把结果告诉玩家（不摘就什么也不说，免得每次失败都补一句废话）。 */
    private static void reportPruned(boolean quiet) {
        int dropped = pruneQueue();
        if (dropped > 0) {
            notify(quiet, GuiText.format("msg.explainstone.upload.queue_pruned",
                String.valueOf(dropped)));
            Log.info("upload queue pruned count=" + dropped + " left=" + queue.size());
        }
    }

    /**
     * 队头的确认超时了吗：只看**已上屏**的队头；超时就把它摘下、让下一首重新计时，并把它返回。
     *
     * <p>摘下来与报文案分开（返回给 {@link #tick()} 去取消），这样"什么时候算超时"可以脱离
     * 界面文案单测——判据只有 {@link Job#confirmShown} 与 {@code tick - lastTick}。
     */
    static Job takeTimedOutConfirm() {
        Job waiting = confirmQueue.peekFirst();
        if (waiting == null || !waiting.confirmShown || tick - waiting.lastTick <= CONFIRM_TICKS) {
            return null;
        }
        confirmQueue.pollFirst();
        waiting.confirmShown = false;
        armConfirmHead();
        return waiting;
    }

    /** 发片阶段超时判据：距上一次真实进展（收到一块 / 发出一块）超过 {@link #TIMEOUT_TICKS}。 */
    static boolean sendingTimedOut(long nowTick, long lastProgressTick) {
        return nowTick - lastProgressTick > TIMEOUT_TICKS;
    }

    /**
     * 哈希是否执行超时（G9-C5）：未开始执行（还在 HASHER 单线程队列里排队）永远不算超时；
     * 开始执行后只按执行耗时（单调毫秒）判，不把排队时间算进去。
     */
    static boolean hashTimedOut(boolean hashStarted, long hashStartedAtMs, long nowMs) {
        return hashStarted && nowMs - hashStartedAtMs > HASH_EXEC_TIMEOUT_MS;
    }

    /** 主线程取走后台读交回的结果（{@link #tick()} 开头调；单测可直接调）。 */
    static void drainReadResults() {
        ReadResult next;
        while ((next = READ_RESULTS.poll()) != null) {
            onChunkRead(next.target, next.chunk);
        }
    }

    /** 客户端每 tick 调一次（挂在 {@link SpeakerPlayback#tick()} 之后）。 */
    public static void tick() {
        tick++;
        // 后台读交回的分片在 tick 开头统一取走
        drainReadResults();
        // 待答的可能是**队里**那一首（点击即检查）：它不占通道，所以超时得在这里判，
        // 不能只挂在当前任务上——不然一个没人回答的确认框会让整条队列永远等下去。
        // 只对**已上屏**的队头计时：还没弹过框（玩家开着背包/聊天）时不计时。
        Job waiting = takeTimedOutConfirm();
        if (waiting != null) {
            cancel(waiting, GuiText.format("msg.explainstone.upload.deleted_canceled",
                waiting.name));
        }
        Job current = job;
        if (current == null) {
            // 上一首收尾了：把队头拿出来接上（同一 tick 内接上，界面不留空档）
            Job next = queue.pollFirst();
            if (next != null) {
                job = next;
                activate(next);
            }
            return;
        }
        UploadPhases.Step step = UploadPhases.stepOf(current.phase);
        if (step == UploadPhases.Step.WAIT_HASH) {
            // 哈希还在后台排队或执行：排队等待不计时（批量点十首时队头哈希可能排很久），
            // 只有真正开始执行后超过执行上限才按卡死收掉（G9-C5）
            if (hashTimedOut(current.hashStarted, current.hashStartedAtMs,
                System.nanoTime() / 1000000L)) {
                fail(current, GuiText.format("msg.explainstone.upload.timeout"));
            }
            return;
        }
        if (step == UploadPhases.Step.NONE) {
            // 等确认时**不按 10 秒判死**：确认框是给人读的（见 CONFIRM_TICKS）；超时在上面统一处理
            return;
        }
        if (step == UploadPhases.Step.ASK_ACCEPT) {
            // 理论上 activate() 已经问过了；这里兜一次，不让任务停在"可以问却没问"的状态
            requestAccept(current);
            return;
        }
        if (step == UploadPhases.Step.PUMP) {
            // 发片阶段的服务端对每一片都不回话：进度只能由本端的**真实进展**刷新
            // （收到一块读结果 / 发出一块），所以这里不无条件刷新 lastTick——
            // 否则读线程卡死或发不出去时永远判不出超时
            if (sendingTimedOut(tick, current.lastTick)) {
                fail(current, GuiText.format("msg.explainstone.upload.timeout"));
                return;
            }
            for (int i = 0; i < CHUNKS_PER_TICK; i++) {
                if (!sendReady(current)) {
                    break;
                }
            }
            // 本 tick 发掉几块后补足后台预读窗口（没发掉也会因总账不变而立刻返回）
            pumpReads(current);
            return;
        }
        // 等回话（受理 / 收尾，以及未知相位的兜底）
        if (UploadPhases.hasIdleTimeout(step) && tick - current.lastTick > TIMEOUT_TICKS) {
            fail(current, GuiText.format("msg.explainstone.upload.timeout"));
        }
    }

    /**
     * 队头刚被取出来、占了通道：按它在排队期间**已经做完的检查**接着走，不重新算哈希。
     *
     * <p>三种情况：检查完了（{@link #PHASE_READY}）→ 现在问服务端；还在等玩家回答 → 确认框已经在
     * 队列里，什么都不做；哈希还没回来 → 等后台线程的回调（回调里 `fresh == job`，会自己接着走）。
     */
    private static void activate(Job next) {
        next.lastTick = tick;
        if (next.phase == PHASE_READY) {
            requestAccept(next);
        }
    }

    /** 服务端的回话（客户端线程）。 */
    public static void onReply(PacketUploadReply message) {
        Job current = job;
        if (current == null) {
            // 迟到的回执：上一次上传已经收尾/失败，忽略即可
            return;
        }
        int token = message.token();
        if (UploadPhases.isStaleReply(token, current.token)) {
            // **不是这一首的回话**：上一首超时之后才到的受理/收尾/拒绝。
            // 照旧套上去的话，`DONE` 会把这一首记成"传成功"（其实一片都没发），
            // `NAME_TAKEN` / `TOO_LARGE` 会拿上一首的理由把它判死。丢掉它，
            // 并且**不要碰 lastTick**——那句回话根本不是在说这一首。
            Log.debug("upload reply for stale job code=" + message.code() + " token=" + token
                + " current=" + current.token + " name=" + current.name);
            return;
        }
        current.lastTick = tick;
        switch (message.code()) {
            case PacketUploadReply.ACCEPT:
                // 句柄不在这里主线程打开：分片读取交给后台 IO 线程，下一 tick 起按就绪的块发
                current.phase = PHASE_SENDING;
                current.lastTick = tick;
                pumpReads(current);
                return;
            case PacketUploadReply.DONE:
                finish(current);
                return;
            case PacketUploadReply.DUPLICATE:
                fail(current, GuiText.format("msg.explainstone.upload.duplicate", message.text()));
                return;
            case PacketUploadReply.DUPLICATE_OTHER_NAME:
                fail(current, GuiText.format("msg.explainstone.upload.duplicate_other",
                    message.text()));
                return;
            case PacketUploadReply.NAME_TAKEN:
                fail(current, GuiText.format("msg.explainstone.upload.name_taken", message.text()));
                return;
            case PacketUploadReply.NEED_CONFIRM:
                // 本地镜像没过期时这边本该先问；能走到这里说明镜像落后了（刚被管理员删掉）。
                // 处理与本地命中相同：界面弹框 / 命令给按钮 / 自动跳过
                askConfirm(current, true);
                return;
            case PacketUploadReply.TOO_LARGE:
                // 服务端给的是**它自己的**单文件上限（可能小于 32 MiB，见 ServerSettings）；记下来，
                // 界面下次重排就直接标「不可上传」，不必再点一次挨一遍同样的拒绝
                if (message.firstNumber() > 0L) {
                    singleFileLimit = message.firstNumber();
                }
                fail(current, GuiText.format("msg.explainstone.upload.too_large", current.name,
                    mib(message.firstNumber())));
                return;
            case PacketUploadReply.EMPTY:
                fail(current, GuiText.format("msg.explainstone.upload.empty", current.name));
                return;
            case PacketUploadReply.STORE_FULL:
                // a = 已用 + 本次，b = 上限：这不是玩家自己的配额，删几首自己的歌也没用
                fail(current, GuiText.format("msg.explainstone.upload.store_full",
                    mib(message.firstNumber()), mib(message.secondNumber())));
                return;
            case PacketUploadReply.QUOTA_BYTES:
                // a = 已用 + 本次，b = 上限 → 已用 = a - 本次；顺带把队里放不下的摘掉
                noteServerUsage(Math.max(0L, message.firstNumber() - current.size), -1);
                fail(current, GuiText.format("msg.explainstone.upload.quota_bytes",
                    mib(message.firstNumber()), mib(message.secondNumber())));
                reportPruned(current.quiet);
                return;
            case PacketUploadReply.QUOTA_TRACKS:
                noteServerUsage(-1L, (int) Math.min(Integer.MAX_VALUE, Math.max(0L, message.firstNumber())));
                fail(current, GuiText.format("msg.explainstone.upload.quota_tracks",
                    String.valueOf(message.firstNumber()), String.valueOf(message.secondNumber())));
                reportPruned(current.quiet);
                return;
            case PacketUploadReply.BAD_NAME:
                fail(current, GuiText.format("msg.explainstone.upload.bad_name", current.name));
                return;
            case PacketUploadReply.HASH_MISMATCH:
                fail(current, GuiText.format("msg.explainstone.upload.hash_mismatch"));
                return;
            case PacketUploadReply.SHORT:
                fail(current, GuiText.format("msg.explainstone.upload.short",
                    String.valueOf(message.firstNumber()), String.valueOf(message.secondNumber())));
                return;
            case PacketUploadReply.NO_SESSION:
                fail(current, GuiText.format("msg.explainstone.upload.no_session"));
                return;
            case PacketUploadReply.IO_ERROR:
                fail(current, GuiText.format("msg.explainstone.upload.io_error"));
                return;
            case PacketUploadReply.NOT_OGG:
                fail(current, GuiText.format("msg.explainstone.upload.not_ogg", current.name));
                return;
            case PacketUploadReply.ABORTED:
            default:
                fail(current, GuiText.format("msg.explainstone.upload.aborted", message.text()));
        }
    }

    /**
     * **断开连接时作废全部上传任务**（正在传的那首 + 队列里所有的那几首）——这是上传**唯一的中断入口**。
     *
     * <p>界面上没有「取消」，命令里也没有：上传是玩家按一下就走开的事，多一个取消按钮只是多一个
     * 能按错的键。要停就断开连接（换世界 / 回主菜单 / 退游戏），本方法随之被
     * {@code ClientSetup.Ticker} 每 tick 调到（{@code world == null || player == null}）。
     *
     * <p>本端只关句柄——上传没有本地 `.part`（读的是 `music/` 原件，写的是服务端）。服务端那半截
     * `store/<id>.ogg.part` 由它自己的下线钩子删（{@code UploadStore.cancel}）。
     */
    public static void reset() {
        String canceled = null;
        for (Job next : queue) {
            next.hashCancelled = true;
            canceled = canceled == null ? next.name : canceled + "," + next.name;
        }
        if (job != null) {
            job.hashCancelled = true;
            canceled = canceled == null ? job.name : canceled + "," + job.name;
        }
        // 推进哈希代次：还在 HASHER 队列里的旧任务轮到时会直接跳过，不再读盘
        hashSessionEpoch++;
        queue.clear();
        if (job != null) {
            closeQuietly(job);
            job = null;
        }
        // 确认框还没回答就断线了：这些待答全部作废（下次进服重新走一遍检查）
        confirmQueue.clear();
        // 后台读交回的旧结果同样作废：它们指向已经丢弃的任务
        READ_RESULTS.clear();
        // 换了世界/退了服：本会话的用量估计作废，下次进来重新从 0 起算（服务端才是权威）
        sessionBytes = 0L;
        sessionTracks = 0;
        // 单文件上限也是**这台服务器**教给我的：不还原的话，在小上限服被拒一次之后，
        // 换到大上限服还会把本来能传的文件一直标成「不可上传」，而且再也不会被纠正
        singleFileLimit = TransferLimits.MAX_TRACK_BYTES;
        if (canceled != null) {
            // 日志字段名一律 ASCII（附录 C.34）；有这一行，E.5 的 H9 才能在客户端日志里对上
            Log.info("upload canceled on disconnect names=" + canceled);
        }
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 提交时异步看一眼是不是真 Ogg（与投放口 / 准入门槛同一口径）。
     *
     * <p>读 8KB（{@code logic/AdmissionRules}）放在后台线程，点击上传不在主线程做同步磁盘读；
     * 结论仍用同一句提示写回界面/聊天栏（{@code notify} 必须回主线程）。
     */
    private static void checkOggAsync(final Job target) {
        final File file = target.file;
        final String name = target.name;
        final long size = target.size;
        try {
            ClientThreads.execute(PROBE, new Runnable() {
                @Override
                public void run() {
                    // 判据只有一条（logic/AdmissionRules）：只有"确定认不出"才提醒；
                    // "读不到"是判不了，不该冤枉玩家说这是坏文件
                    AdmissionRules.Decision decision = AdmissionRules.probe(file);
                    if (decision != AdmissionRules.Decision.REJECT) {
                        if (decision == AdmissionRules.Decision.UNDECIDED) {
                            Log.debug("upload probe undecided name=" + name + " size=" + size);
                        }
                        return;
                    }
                    Log.warn("upload warn not-ogg name=" + name + " size=" + size
                        + " (upload continues, the server will reject it)");
                    ClientThreads.postToMain(new Runnable() {
                        @Override
                        public void run() {
                            // 期间可能已取消 / 断线 / 换服：旧任务的提示不能落到新会话的界面上
                            if (!isLive(target)) {
                                Log.debug("upload not-ogg hint dropped name=" + target.name);
                                return;
                            }
                            Uploader.notify(target.quiet,
                                GuiText.format("msg.explainstone.upload.not_ogg_hint", name));
                        }
                    });
                }
            });
        } catch (RejectedExecutionException ignored) {
            // 关停中：一句提示不值得阻塞退出
        }
    }

    /**
     * 发一块后台已读好的分片；返回 false = 这一轮该停下了（没块就绪 / 该转等收尾 / 出错）。
     *
     * <p>顺序与旧 {@code sendOne} 一致：先看是不是发完了（发 {@code DONE} 转等回执），再从队列取下一块。
     * 区别只在"块从哪来"——后台读好后排队，主线程不再自己做 seek/read。
     */
    private static boolean sendReady(Job current) {
        if (current.nextChunk >= current.chunkCount) {
            // 片发完了：显式收尾，等服务端复核 sha1 再登记
            current.phase = PHASE_WAIT_DONE;
            current.lastTick = tick;
            ModNetwork.sendToServer(new PacketUploadDone(current.id));
            return false;
        }
        if (current.ready.isEmpty()) {
            return false;
        }
        ReadChunk chunk = current.ready.pollFirst();
        if (chunk.error != null) {
            current.readFailed = true;
            fail(current, GuiText.format("msg.explainstone.upload.read_failed", chunk.error));
            return false;
        }
        if (chunk.index != current.nextChunk) {
            // 同线程顺序读理论上不会乱序；真出现就停下，绝不把片发到错的位置
            current.readFailed = true;
            fail(current, GuiText.format("msg.explainstone.upload.read_failed",
                "chunk " + chunk.index + " expected " + current.nextChunk));
            return false;
        }
        ModNetwork.sendToServer(new PacketUploadChunk(current.id, chunk.index, chunk.data));
        current.nextChunk++;
        current.lastTick = tick;
        // "上传中"只在日志里报一次，而且只对"不止一片"的文件报：聊天栏里界面已经显示「上传中」，
        // 单片的歌三条消息连着出只是噪音（附录 F 的「聊天栏 vs 日志」）
        if (!current.announcedUploading && current.nextChunk > 0 && current.chunkCount > 1) {
            current.announcedUploading = true;
            Log.debug("upload chunking name=" + current.name
                + " chunks=" + current.chunkCount + " bytes=" + current.size);
        }
        return true;
    }

    /** 给后台派读任务，保持"待发 + 在途"不超过 {@link #PREFETCH_CHUNKS} 块。 */
    private static void pumpReads(final Job current) {
        if (current.readerReleased || current.readFailed) {
            return;
        }
        while (current.ready.size() + current.buffered.size() + current.readsInFlight < PREFETCH_CHUNKS
            && current.readNext < current.chunkCount) {
            final int index = current.readNext++;
            final int length = ChunkPlan.chunkLength(index, current.size, ChunkPlan.CHUNK_BYTES);
            current.readsInFlight++;
            try {
                ClientThreads.execute(IO, new Runnable() {
                    @Override
                    public void run() {
                        readChunk(current, index, length);
                    }
                });
            } catch (RejectedExecutionException e) {
                current.readsInFlight--;
                current.readNext--;
                current.readFailed = true;
                fail(current, GuiText.format("msg.explainstone.upload.read_failed",
                    String.valueOf(e.getMessage())));
                return;
            }
        }
    }

    /** 只在 {@code explainstone-upload-io} 线程跑：打开句柄（懒打开）、定位、读一块，然后交回主线程。 */
    private static void readChunk(final Job target, final int index, final int length) {
        if (target.readerReleased) {
            return;
        }
        byte[] data = null;
        String error = null;
        try {
            if (target.ioIn == null) {
                target.ioIn = new RandomAccessFile(target.file, "r");
            }
            target.ioIn.seek(ChunkPlan.chunkStart(index, ChunkPlan.CHUNK_BYTES));
            data = new byte[length];
            target.ioIn.readFully(data);
        } catch (IOException e) {
            error = String.valueOf(e.getMessage());
        } catch (Throwable t) {
            // 任何失败都必须交回一份结果：不交的话 readsInFlight 永不归零、预读窗口卡死
            error = String.valueOf(t);
        }
        // 一律入队由主线程取走：不依赖 Minecraft 实例是否存在
        READ_RESULTS.add(new ReadResult(target, new ReadChunk(index, data, error)));
    }

    /** 主线程收下一块读结果：按索引排进待发队列；出错就整任务失败（走同一失败出口）。 */
    private static void onChunkRead(Job target, ReadChunk result) {
        if (job != target || target.readerReleased) {
            return;
        }
        target.readsInFlight--;
        if (target.readFailed) {
            return;
        }
        target.lastTick = tick;
        if (result.error != null) {
            target.readFailed = true;
            target.ready.clear();
            target.buffered.clear();
            fail(target, GuiText.format("msg.explainstone.upload.read_failed", result.error));
            return;
        }
        if (result.index == target.nextResult) {
            target.ready.addLast(result);
            target.nextResult++;
            while (true) {
                ReadChunk waiting = target.buffered.remove(Integer.valueOf(target.nextResult));
                if (waiting == null) {
                    break;
                }
                target.ready.addLast(waiting);
                target.nextResult++;
            }
        } else {
            target.buffered.put(Integer.valueOf(result.index), result);
        }
        pumpReads(target);
    }

    private static void finish(Job current) {
        closeQuietly(current);
        job = null;
        // 记进账：后面再排队时，"都传完不超配额"要把它算进去
        sessionBytes += current.size;
        sessionTracks++;
        // **成功不往聊天栏回话**：一次点十首就是十行，把别的回话全顶出屏幕。
        // 结果看得到的地方有三处：上传页的行状态、`latest.log` 的 `upload done`、服务端列表里多出来这一首。
        // 失败仍然回话（界面看不到原因），见 {@link #fail}。
        // 服务端已经登记并涨了版本：立刻要一份新列表，不然这条要等下一次广播
        ClientCatalog.requestRefresh();
        SpeakerPlayback.requestScan();
        Log.info("upload done name=" + current.name + " id="
            + (current.id == null ? "-" : current.id.shortHex()));
    }

    /**
     * 失败：从通道 / 队列 / 待答表里摘掉，关句柄，报原因。
     *
     * <p>如果这一首是玩家确认过"传回去"的，**账本那条已经在问服务端时乐观抹掉了**；服务端这次没收下，
     * 那条记录其实还在。这里补一次强制拉取，把真相换回来——不然客户端会一直以为"这首没被删过"，
     * 而服务端只在账本**变化**时才推送，不会主动纠正。
     */
    private static void fail(Job current, String reason) {
        detach(current);
        closeQuietly(current);
        notify(current.quiet, reason);
        Log.warn("upload failed name=" + current.name + " reason=" + reason);
        if (current.confirmed && current.id != null) {
            DeletedMirror.request(true);
        }
    }

    /**
     * **玩家自己放弃**（确认框里点了取消 / 自动通道命中删过的内容 / 确认超时）。
     *
     * <p>与 {@link #fail} 的区别只在日志级别与措辞：这不是故障，是"按预期没传"。
     * 队列不用管——{@link #tick()} 下一拍自然会把队头接上。
     */
    private static void cancel(Job current, String reason) {
        drop(current, reason);
        notify(current.quiet, reason);
    }

    /**
     * **静默取消**：把任务收掉，但只管日志，不往任何界面写字。
     *
     * <p>用在自动通道命中"服务端删过"的那一首上：玩家没有在这条任务前面等，一条"已跳过"
     * 只会在他下次打开上传页时突兀地挂在状态行上（而且看起来像出错了）。任务本身照样要摘干净，
     * 否则它会永远占着「等待上传」那一行。
     *
     * @param reason 日志用的原因码（ASCII，不影响界面文案）
     */
    private static void cancelSilently(Job current, String reason) {
        drop(current, reason);
    }

    /** 三个出口共用的收尾：摘表、关句柄、留一行日志。 */
    private static void drop(Job current, String reason) {
        detach(current);
        closeQuietly(current);
        Log.info("upload canceled name=" + current.name
            + " id=" + (current.id == null ? "-" : current.id.shortHex())
            + " reason=" + reason);
    }

    /**
     * 把这个任务从"占着通道 / 排在队里 / 等着回答"三张表里摘掉（可能在也可能不在某一张里）。
     *
     * <p>收成一个方法：三个出口（完成 / 失败 / 取消）各自摘一张表时总有一处会漏，漏掉的那个任务
     * 就永远留在队里占着「等待上传」，或者让确认框对着一个已经不存在的任务弹。
     */
    private static void detach(Job target) {
        // 任务一旦摘掉，排队的哈希轮到时应立刻停手（取消 / 失败 / 换服）
        target.hashCancelled = true;
        if (job == target) {
            job = null;
        }
        queue.remove(target);
        if (confirmQueue.remove(target)) {
            target.confirmShown = false;
            // 被摘掉的就是队头：队头换人了，新队头还没上屏（超时从弹框那一刻重算）
            armConfirmHead();
        }
    }

    /**
     * 收掉一个任务的读线程状态：置作废标记（在途/排队的读任务看到就放弃），并把句柄关闭
     * 排给后台 IO 线程——句柄只在 IO 线程里开关，主线程不碰磁盘。重复调用无害。
     */
    private static void closeQuietly(final Job current) {
        current.readerReleased = true;
        current.ready.clear();
        current.buffered.clear();
        try {
            ClientThreads.execute(IO, new Runnable() {
                @Override
                public void run() {
                    closeIo(current);
                }
            });
        } catch (RejectedExecutionException e) {
            // 关停中：执行器不再接任务，只能就地关（极少见）
            closeIo(current);
        }
    }

    private static void closeIo(Job target) {
        RandomAccessFile in = target.ioIn;
        target.ioIn = null;
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // 只读句柄，关不掉不影响结论
            }
        }
    }

    private static String mib(long bytes) {
        return String.format(Locale.ROOT, "%.1f", Double.valueOf(bytes / 1048576.0D));
    }

    /**
     * 消息的去处：{@code quiet} 走上传页的提示行，否则走聊天栏。
     *
     * <p>一条分流而不是两个调用点：失败原因有十几种，漏改一处就会重新开始刷屏。
     */
    private static void notify(boolean quiet, String text) {
        if (quiet) {
            UploadNotice.post(text);
            return;
        }
        reply(text);
    }

    private static void reply(String text) {
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.player != null) {
            minecraft.player.sendMessage(new TextComponentString(
                Explainstone.CHAT_PREFIX + text));
        }
    }
}
