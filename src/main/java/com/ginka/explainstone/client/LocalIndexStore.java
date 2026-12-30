package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.ginka.explainstone.logic.LocalAudioIndex;
import com.ginka.explainstone.logic.LocalIndexCodec;
import com.ginka.explainstone.logic.WriteSchedule;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

/**
 * 本地音频索引的异步存储层（决策 DO 第 2 批）：首次读盘与后续全量写盘都在固定单线程上串行执行。
 *
 * <p><b>为什么读盘也放后台</b>：索引文件在客户端启动路径上，主线程 / GUI 不碰它的 IO（U47-C7）。
 * 构造后立刻向 {@code explainstone-local-index-write} 投递读盘任务；读完之前 {@link #isReady()}
 * 为 false，调用方必须先等它变 true 再读写快照。
 *
 * <p><b>读写规则</b>：
 * <ul>
 *   <li>文件不存在或 0 字节：空索引、可写；</li>
 *   <li>版本行是当前 {@code v=1}：加载并允许写回；坏行单条忽略（由编解码计数并记一次日志）；</li>
 *   <li>版本号缺失或大于 1：只读运行，{@link #requestWrite(LocalAudioIndex)} 返回 false，
 *       绝不覆盖原文件；</li>
 *   <li>读盘失败：按只读运行，保留原文件不动。</li>
 * </ul>
 *
 * <p><b>合并写与重试</b>：每次 {@link #requestWrite(LocalAudioIndex)} 只在主线程拍一份独立快照，
 * 写盘推迟到「静默 {@value #DEBOUNCE_MS}ms」或「首次变脏后最多 {@value #MAX_WAIT_MS}ms」中先到者；
 * 等待期间多次提交合并为一次全量写，真正编码与落盘在写线程上完成。落盘先写同目录
 * {@code <文件名>.tmp} 再原子替换。失败时临时文件删掉、旧文件保持完整，并在
 * {@value #RETRY_MS}ms 后重试（重试使用当时最新的快照）。
 *
 * <p><b>容量</b>：加载时由 {@link LocalIndexCodec} 按名字序截断到最多 4096 个文件身份、按活动顺序
 * 淘汰到最多 32 个作用域；写入的快照来自已受上限约束的 {@link LocalAudioIndex}。
 *
 * <p>时钟与写盘入口可注入（单测用假时钟 + 手动调度器 + 假写盘验证重试/保留旧文件，不靠
 * {@code Thread.sleep} 轮询）。本类不引用任何 Minecraft 类型。
 */
public final class LocalIndexStore {

    /** 静默多久后写盘（毫秒）。 */
    public static final long DEBOUNCE_MS = 500L;

    /** 从首次变脏起最长等待（毫秒）；持续有变化也必须在此前写一次。 */
    public static final long MAX_WAIT_MS = 2000L;

    /** 写失败后隔多久重试（毫秒）。 */
    public static final long RETRY_MS = 5000L;

    /** 单线程名（决策 DO 固定）。 */
    public static final String THREAD_NAME = "explainstone-local-index-write";

    /** 可注入时钟：返回单调递增的毫秒时刻（生产用墙钟，单测用假时钟）。 */
    public interface Clock {
        long nowMs();
    }

    /**
     * 可注入写盘入口：把完整字节写到目标文件。默认实现先写同目录临时文件再原子替换；
     * 单测可注入失败实现来验证「旧文件完整 + 临时文件清理 + 重试」。
     */
    public interface WriteEntry {
        void write(File target, File temp, byte[] bytes) throws IOException;
    }

    /**
     * 首次读盘完成后的回调（在写线程上执行，且在 {@link #isReady()} 变 true 之后）。
     * 只把加载结果交回给内存索引层，避免主线程等待磁盘；不在回调里抛异常影响写线程。
     */
    public interface LoadListener {
        void onLoaded(LocalIndexStore store);
    }

    /** 投递口子（单测注入手动调度器；生产用固定命名的单线程定时执行器）。 */
    interface Scheduler {
        void schedule(Runnable task, long delayMs);
    }

    private static final Clock SYSTEM_CLOCK = new Clock() {
        @Override
        public long nowMs() {
            return System.currentTimeMillis();
        }
    };

    /** 默认写盘：先写 {@code target + ".tmp"}，再原子替换（不支持原子改名时退回普通覆盖）。 */
    static final WriteEntry ATOMIC_WRITE = new WriteEntry() {
        @Override
        public void write(File target, File temp, byte[] bytes) throws IOException {
            createParent(target);
            try {
                Files.write(temp.toPath(), bytes);
                try {
                    Files.move(temp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicFailed) {
                    Files.move(temp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                temp.delete();
                throw e;
            }
        }
    };

    private final File file;
    private final File tempFile;
    private final Clock clock;
    private final WriteEntry writer;
    private final Scheduler scheduler;
    private final LoadListener loadListener;
    /** 仅生产默认调度器持有；注入手动调度器时为 null。 */
    private final ScheduledExecutorService executor;
    private final Object lock = new Object();

    private volatile boolean ready;
    private volatile boolean writable;
    /** 最新快照：只在锁内整体替换，对象本身之后不再修改；读方拿独立副本。 */
    private volatile LocalAudioIndex snapshot = new LocalAudioIndex();

    private boolean closed;
    private final WriteSchedule schedule = new WriteSchedule(DEBOUNCE_MS, MAX_WAIT_MS);
    private boolean writing;
    private boolean wakeScheduled;
    private LocalAudioIndex pendingSnapshot;
    private LocalAudioIndex inFlightSnapshot;
    private long requestSeq;
    private long inFlightSeq;

    /** 生产入口：异步读盘，随后按需防抖写盘。 */
    public LocalIndexStore(File file) {
        this(file, SYSTEM_CLOCK, ATOMIC_WRITE, null, null);
    }

    /** 带加载完成回调的生产入口（{@code LocalMusicIndex} 异步接管首份快照）。 */
    LocalIndexStore(File file, LoadListener loadListener) {
        this(file, SYSTEM_CLOCK, ATOMIC_WRITE, null, loadListener);
    }

    /**
     * 注入入口（包内可见）：传入手动调度器时所有读/写任务由测试逐项推进；传 {@code null}
     * 调度器使用生产单线程执行器。
     */
    LocalIndexStore(File file, Clock clock, WriteEntry writer, Scheduler scheduler) {
        this(file, clock, writer, scheduler, null);
    }

    /** 同时注入调度与加载回调的包内入口（单测与 {@code LocalMusicIndex} 共用）。 */
    LocalIndexStore(File file, Clock clock, WriteEntry writer, Scheduler scheduler,
                    LoadListener loadListener) {
        if (file == null) {
            throw new IllegalArgumentException("file is null");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock is null");
        }
        if (writer == null) {
            throw new IllegalArgumentException("writer is null");
        }
        this.file = file;
        this.tempFile = new File(file.getPath() + ".tmp");
        this.clock = clock;
        this.writer = writer;
        this.loadListener = loadListener;
        if (scheduler == null) {
            final ScheduledExecutorService created = Executors.newSingleThreadScheduledExecutor(
                Threads.named(THREAD_NAME));
            this.executor = created;
            this.scheduler = new Scheduler() {
                @Override
                public void schedule(Runnable task, long delayMs) {
                    created.schedule(task, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
                }
            };
        } else {
            this.executor = null;
            this.scheduler = scheduler;
        }
        this.scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                load();
            }
        }, 0L);
    }

    /** 索引文件（调用方只用来展示路径，读写由本类负责）。 */
    public File file() {
        return file;
    }

    /** 首次读盘是否完成（完成之前不得读写快照）。 */
    public boolean isReady() {
        return ready;
    }

    /** 是否允许写回；未知版本 / 缺失版本 / 读盘失败时为 false（只读运行）。 */
    public boolean isWritable() {
        return writable;
    }

    /** 当前索引的独立只读快照（修改返回对象不影响存储层）。 */
    public LocalAudioIndex snapshot() {
        return snapshot.copy();
    }

    /**
     * 提交一份新快照并请求落盘。只在已就绪且可写时接受；内部拍独立副本，调用方随后修改原对象
     * 不会影响待写内容。写盘按 500ms 防抖 / 最长 2000ms 合并，失败按 5000ms 重试。
     *
     * @return 接受并已排入写盘计划时 true；未就绪 / 只读 / 已关闭时 false
     */
    public boolean requestWrite(LocalAudioIndex index) {
        if (index == null || !ready || !writable) {
            return false;
        }
        LocalAudioIndex copy = index.copy();
        synchronized (lock) {
            if (closed || !ready || !writable) {
                return false;
            }
            long now = clock.nowMs();
            // 空闲时（含刚开始写、schedule 已被 take），或正在写的快照还没被新提交顶替时，算新一轮变化
            boolean newCycle = !schedule.isPending()
                || (writing && pendingSnapshot == inFlightSnapshot);
            if (newCycle) {
                schedule.take();
                schedule.touch(now);
            } else if (!schedule.isRetrying()) {
                // 失败重试等待期内新提交只更新快照，不改重试截止（不提前也不推后重试时刻）
                schedule.touch(now);
            }
            pendingSnapshot = copy;
            requestSeq++;
            snapshot = copy;
            if (!writing && !wakeScheduled) {
                scheduleWakeLocked(schedule.remaining(now));
            }
            return true;
        }
    }

    /** 关闭默认写线程（测试或未来退出时用）；已排队的写任务不再执行。 */
    public void shutdown() {
        synchronized (lock) {
            closed = true;
            schedule.take();
            wakeScheduled = false;
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ 读盘

    private void load() {
        LocalAudioIndex loaded = new LocalAudioIndex();
        boolean nextWritable = false;
        try {
            if (!file.exists()) {
                nextWritable = true;
            } else if (!file.isFile()) {
                Log.error("local index is not a regular file file=" + file.getAbsolutePath());
            } else if (file.length() == 0L) {
                // 0 字节按空索引可写（不是损坏）
                nextWritable = true;
            } else {
                byte[] bytes = Files.readAllBytes(file.toPath());
                LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(bytes);
                loaded = decoded.index;
                if (decoded.badLines > 0 || decoded.unknownOps > 0
                    || decoded.droppedFiles > 0 || decoded.droppedRelations > 0) {
                    Log.warn("local index rows skipped bad=" + decoded.badLines
                        + " unknownOps=" + decoded.unknownOps
                        + " droppedFiles=" + decoded.droppedFiles
                        + " droppedRelations=" + decoded.droppedRelations
                        + " file=" + file.getAbsolutePath());
                }
                if (decoded.version == LocalIndexCodec.VERSION) {
                    nextWritable = true;
                } else {
                    Log.warn("local index read-only version=" + decoded.version
                        + " expected=" + LocalIndexCodec.VERSION
                        + " file=" + file.getAbsolutePath());
                }
            }
        } catch (IOException e) {
            Log.error("local index read failed file=" + file.getAbsolutePath(), e);
            loaded = new LocalAudioIndex();
            nextWritable = false;
        } catch (RuntimeException e) {
            Log.error("local index decode failed file=" + file.getAbsolutePath(), e);
            loaded = new LocalAudioIndex();
            nextWritable = false;
        }
        boolean notify = false;
        synchronized (lock) {
            if (closed) {
                return;
            }
            snapshot = loaded;
            writable = nextWritable;
            ready = true;
            notify = loadListener != null;
        }
        if (notify) {
            // 回调在锁外执行：回调方可能调用 snapshot()/requestWrite()，不能与读盘锁互相嵌套
            try {
                loadListener.onLoaded(this);
            } catch (RuntimeException e) {
                Log.error("local index load listener failed file=" + file.getAbsolutePath(), e);
            }
        }
    }

    // ------------------------------------------------------------------ 写盘调度

    private void scheduleIfNeededLocked(long now) {
        if (!schedule.isPending() || writing || wakeScheduled || closed) {
            return;
        }
        scheduleWakeLocked(schedule.remaining(now));
    }

    private void scheduleWakeLocked(long delayMs) {
        if (closed || wakeScheduled) {
            return;
        }
        wakeScheduled = true;
        try {
            scheduler.schedule(new Runnable() {
                @Override
                public void run() {
                    onWake();
                }
            }, Math.max(0L, delayMs));
        } catch (RuntimeException e) {
            wakeScheduled = false;
            Log.warn("local index write schedule failed file=" + file.getAbsolutePath(), e);
        }
    }

    private void onWake() {
        LocalAudioIndex toWrite;
        long seq;
        synchronized (lock) {
            wakeScheduled = false;
            if (closed || !schedule.isPending() || writing) {
                return;
            }
            long now = clock.nowMs();
            long remaining = schedule.remaining(now);
            if (remaining > 0L) {
                // 任务提前醒了（时钟精度 / 被新的变化推后）：按当前截止时刻再排一次
                scheduleWakeLocked(remaining);
                return;
            }
            schedule.take();
            toWrite = pendingSnapshot;
            inFlightSnapshot = toWrite;
            inFlightSeq = requestSeq;
            seq = inFlightSeq;
            writing = true;
        }

        boolean ok = false;
        Throwable failure = null;
        try {
            byte[] bytes = LocalIndexCodec.encodeToString(toWrite).getBytes(StandardCharsets.UTF_8);
            writer.write(file, tempFile, bytes);
            ok = true;
        } catch (IOException e) {
            failure = e;
        } catch (RuntimeException e) {
            failure = e;
        }
        if (!ok) {
            deleteTempQuietly();
            Log.warn("local index write failed, retry in " + RETRY_MS + "ms file="
                + file.getAbsolutePath(), failure);
        }

        synchronized (lock) {
            writing = false;
            inFlightSnapshot = null;
            if (closed) {
                return;
            }
            long now = clock.nowMs();
            if (ok) {
                if (requestSeq == seq) {
                    schedule.take();
                    pendingSnapshot = null;
                } else {
                    // 写盘期间来了新提交：schedule 已按新一轮防抖 / 限最长等待排好
                    scheduleIfNeededLocked(now);
                }
            } else {
                schedule.retry(now, RETRY_MS);
                scheduleIfNeededLocked(now);
            }
        }
    }

    private void deleteTempQuietly() {
        if (tempFile.exists() && !tempFile.delete()) {
            Log.warn("local index temp cleanup failed file=" + tempFile.getAbsolutePath());
        }
    }

    private static void createParent(File file) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create dir: " + parent);
        }
    }
}
