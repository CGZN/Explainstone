package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import com.ginka.explainstone.audio.AsyncAudioBackend;
import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.PreparedAudio;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketSpeakerAction;
import com.ginka.explainstone.playback.SeekPlan;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

/**
 * 驱动一路声源：对账追赶、建源、曲末自愈、失败归因。
 *
 * <p>{@code SpeakerPlayback} 只回答"这一 tick 有哪几组、各自多响"，
 * **"怎么让这一组出声"全在这里**：对账追赶、建源、曲末自愈、失败归因。
 *
 * <p>它**不持有播放调度状态**：音频后端与"是否挂起"都从参数进来，也不保存按曲目 / 方块区分的
 * 静态表（唯一的静态成员是投递后台读盘任务的 {@link #OPENER} 队列）。打开失败的冷却（按文件指纹 +
 * {@code RetryBackoff} 退避）记在 {@link SourceGroup} 上。
 *
 * <p>线程：{@link #drive} 只在客户端主线程调用（{@code SpeakerPlayback.tick}）。后台打开时
 * 只有读盘 / 解容器的 {@link AsyncAudioBackend#prepareTrack} 在 {@code explainstone-open}
 * 单线程里跑，建声源（{@link PreparedAudio#openTrack}）仍回主线程。
 */
final class PlaybackDriver {

    /**
     * 曲末自愈的宽限期（tick）。
     *
     * <p>正常情况下服务端 10 tick 内就会换歌；超过 2 秒还"本地已放完、服务端仍在播"，说明
     * 曲目时长对不上（服务端拿不到时长就不会推进），此时从头重来一次，别让方块静音到玩家手动改列表。
     */
    private static final int FINISHED_GRACE_TICKS = 40;

    /**
     * 后台打开任务的看门狗时限（毫秒）：**从后台线程真正开始 prepare 起算**，不含排队等待。
     *
     * <p>准备卡在挂起的网络盘 / 超长准备里时，这一组不能永远停在"打开中"：超过时限就取消任务、
     * 写阻断原因并按打开失败进入冷却；排队中的任务看到取消标记会直接跳过读盘。
     */
    static final long OPEN_TIMEOUT_MS = 10_000L;

    /**
     * 排队等待上限（毫秒）：队头卡死或准备极慢时，排在后面的组不能无限等。
     * 超过这个时间还没轮到执行就取消并按打开失败冷却（明确降级，避免反复重投堆队列）。
     */
    static final long QUEUE_TIMEOUT_MS = 30_000L;

    /** 在途后台打开批次上限（排队 + 执行中）：防止队头卡住时单线程队列无界堆积。 */
    static final int MAX_PENDING_OPENS = 16;

    /**
     * 后台读盘/解容器（{@link AsyncAudioBackend#prepareTrack}）：单线程串行，避免多个方块同时
     * 建源时把磁盘打满；同一个文件（路径 + 大小 + 修改时间）的打开请求合并成一个批次，
     * 结果由 {@link PendingOpen} 交回主线程，再在 {@link #drive} 里建 AL 声源。
     */
    private static final ExecutorService OPENER = Threads.single("explainstone-open");

    /** 在途批次表与计数（客户端主线程与后台线程共用）。 */
    private static final Object OPEN_LOCK = new Object();
    private static final Map<String, OpenBatch> OPEN_BATCHES = new HashMap<String, OpenBatch>();
    private static int outstandingBatches;

    /** 一次后台 prepare 批次：同文件的多个等待者共用一次读盘 / 解容器。 */
    private static final class OpenBatch {
        final String key;
        final File file;
        final List<PendingOpen> waiters = new ArrayList<PendingOpen>();
        volatile boolean started;

        OpenBatch(String key, File file) {
            this.key = key;
            this.file = file;
        }
    }

    /** 一次后台打开任务：主线程投出，后台线程填结果，主线程下一次 {@link #drive} 取走。 */
    static final class PendingOpen {
        /** 投出任务的时刻（{@link #drive} 的单调时钟毫秒）：排队等待超时从这时算。 */
        long requestedAtMs;
        /** 主线程第一次观察到批次真正开始执行的时刻：执行超时从这时算（不含排队等待）。 */
        long runningSinceMs;
        /**
         * 投出这次后台准备的那一 tick 定下的起播点（毫秒）。
         *
         * <p>后台读盘 / 解容器（Opus 打开时要扫整份文件算末页 granule）跨过的 tick 里
         * {@code group.elapsedMs} 仍按本设备时钟前进，但这段准备时间没有出声：完成时按它建源，
         * 曲目从决定打开的位置起播，不会把开头几十到几百毫秒当成"已播"跳过。
         */
        long startMs;
        /** 已被作废（换歌 / 断线 / 重来 / 增益归零 / 超时）：排队中的任务看到它就跳过读盘。 */
        volatile boolean cancelled;
        boolean done;
        PreparedAudio prepared;
        Throwable error;
        OpenBatch batch;
    }

    /** 共享准备结果的引用计数包装：所有等待者都作废 / 放弃后才真正 discard 一次。 */
    private static final class SharedPrepared implements PreparedAudio {
        private final PreparedAudio delegate;
        private int refs;

        SharedPrepared(PreparedAudio delegate, int refs) {
            this.delegate = delegate;
            this.refs = refs;
        }

        @Override
        public AudioTrack openTrack(long startMs) throws IOException {
            return delegate.openTrack(startMs);
        }

        @Override
        public void discard() {
            boolean last = false;
            synchronized (this) {
                if (refs > 0 && --refs == 0) {
                    last = true;
                }
            }
            if (last) {
                delegate.discard();
            }
        }
    }

    private PlaybackDriver() {
    }

    /** 作废一个还没建声源的后台打开任务（换歌 / 断线 / 重来 / 超时）：置取消标记并丢弃已备好的结果。 */
    static void cancelPendingOpen(SourceGroup group) {
        PendingOpen pending = group.pendingOpen;
        group.pendingOpen = null;
        if (pending == null) {
            return;
        }
        pending.cancelled = true;
        synchronized (pending) {
            if (pending.prepared != null) {
                pending.prepared.discard();
                pending.prepared = null;
            }
        }
        OpenBatch batch = pending.batch;
        if (batch != null) {
            synchronized (OPEN_LOCK) {
                if (batch.waiters.remove(pending) && batch.waiters.isEmpty()
                    && OPEN_BATCHES.get(batch.key) == batch) {
                    // 已开始的批次仍留在单线程队列里占着在途名额，等它跑到时看到空等待者直接跳过
                    OPEN_BATCHES.remove(batch.key);
                }
            }
        }
    }

    /** 让这个方块的那一路流在音频层里跑起来，并跟上当前增益与位置。 */
    static void drive(AudioBackend backend, SourceGroup group, float gain, boolean suspended) {
        drive(backend, group, gain, suspended, System.nanoTime() / 1000000L);
    }

    /**
     * 同 {@link #drive(AudioBackend, SourceGroup, float, boolean)}，但由调用方给出现在时刻
     * （单调时钟毫秒）——打开失败的冷却要靠它判断，单测因此能喂假时钟。
     */
    static void drive(AudioBackend backend, SourceGroup group, float gain, boolean suspended,
                      long nowMs) {
        reportDurationIfNeeded(group);
        group.gain = gain;

        // 对账判定"落后太多"时先解码丢弃差额，而不是重建声源（决策 W）。
        // 丢不掉的部分（解码跟不上）留在 pendingSkipMs 里，下个 tick 继续。
        if (group.pendingSkipMs > 0L && group.audio != null) {
            group.pendingSkipMs = group.audio.skipForward(group.pendingSkipMs);
        }
        if (group.pendingSkipMs > 0L) {
            // 追赶还没丢完（解码跟不上 / 队列暂时为空）：这一 tick 只继续丢，不 pump 也不 play。
            // 否则 pump 会把本应丢弃的块重新入队并播出，多 tick 追赶期间会听到错位片段（G9-C1）。
            return;
        }

        // 文件可能是**后到的**（多人下这首刚从服务端下载下来）：每 tick 重查一次，
        // 下载完成就能直接出声，不必等换曲或重进世界。
        if (group.file == null) {
            group.file = TrackFiles.fileOf(group.track);
        }
        if (group.file == null) {
            blocked(group, "本设备没有当前音频文件");
            return;
        }

        if (group.audio == null) {
            if (gain <= 0f) {
                // 音量为 0 就不建源：建了也只是白占 AL 资源。
                // 在途的后台打开也要作废：备好的整文件音频没人用，恢复音量后会拿过期的起点去建源
                if (group.pendingOpen != null) {
                    cancelPendingOpen(group);
                }
                blocked(group, "增益为 0（方块音量或唱片机分类音量为 0）");
                return;
            }
            if (group.openCoolingDown(nowMs)) {
                // 同一份文件刚打开失败过：冷却期内别再每 tick 重读整文件 + 解头。
                // 文件被换掉（指纹变了）冷却立即失效。
                blocked(group, "上次打不开这份音频文件，冷却后再试");
                return;
            }
            if (backend instanceof AsyncAudioBackend) {
                if (!driveAsyncOpen((AsyncAudioBackend) backend, group, nowMs)) {
                    return;
                }
            } else {
                if (!open(backend, group)) {
                    group.noteOpenFailed(nowMs);
                    return;
                }
                group.noteOpenSucceeded();
            }
        }

        group.audio.pump();
        group.audio.setGain(gain);
        group.audio.setPosition(group.pos.getX() + 0.5D, group.pos.getY() + 0.5D,
            group.pos.getZ() + 0.5D);
        if (!suspended) {
            group.audio.play();
        }

        // 曲末：单曲循环就从头再来，否则等服务器换歌（决策 N）
        if (group.audio.isFinished()) {
            if (group.repeatOne) {
                group.restart();
                group.finishedTicks = 0;
                return;
            }
            group.finishedTicks++;
            if (group.finishedTicks > FINISHED_GRACE_TICKS && !group.restartedOnce) {
                // 服务端还在播、本设备却已经放完：多半是时长对不上。从头重来一次兜住，
                // 否则这里会一直静音到玩家去列表里点一下
                group.restartedOnce = true;
                group.finishedTicks = 0;
                Log.warn("曲目「" + group.track
                    + "」本设备已放完但服务端仍在播，从头重来一次");
                group.restart();
                return;
            }
            blocked(group, "本文件已播完，等待服务器换歌");
            return;
        }
        group.finishedTicks = 0;
    }

    /**
     * 后台打开路径的推进：没有任务就投一个；任务没完成就继续等（不阻塞主线程）；
     * 完成了就在主线程用备好的数据建声源。
     *
     * @return true 表示这一 tick 已经建好声源，可以继续 pump/play；false 表示本次 drive 到此为止
     */
    private static boolean driveAsyncOpen(AsyncAudioBackend backend, SourceGroup group, long nowMs) {
        PendingOpen pending = group.pendingOpen;
        if (pending == null) {
            requestOpen(backend, group, nowMs);
            return false;
        }
        PreparedAudio prepared = null;
        Throwable error = null;
        long startMs = 0L;
        boolean timedOut = false;
        String timeoutReason = null;
        synchronized (pending) {
            if (!pending.done) {
                OpenBatch batch = pending.batch;
                if (batch != null && batch.started) {
                    // 看门狗从真正开始执行起算：排队再久也不算准备超时
                    if (pending.runningSinceMs == 0L) {
                        pending.runningSinceMs = nowMs;
                    }
                    if (nowMs - pending.runningSinceMs > OPEN_TIMEOUT_MS) {
                        timedOut = true;
                        timeoutReason = "音频打开超时";
                    } else {
                        return false;
                    }
                } else if (nowMs - pending.requestedAtMs > QUEUE_TIMEOUT_MS) {
                    timedOut = true;
                    timeoutReason = "后台打开排队超时";
                } else {
                    return false;
                }
            } else if (group.pendingOpen != pending) {
                return false;
            } else {
                group.pendingOpen = null;
                prepared = pending.prepared;
                pending.prepared = null;
                error = pending.error;
                startMs = pending.startMs;
            }
        }
        if (timedOut) {
            // 看门狗：准备卡住也不能让这一组永远停在"打开中"——取消任务并按打开失败冷却
            cancelPendingOpen(group);
            blocked(group, timeoutReason);
            group.noteOpenFailed(nowMs);
            return false;
        }
        if (error != null) {
            failOpen(group, error);
            group.noteOpenFailed(nowMs);
            return false;
        }
        if (prepared == null) {
            group.dispose();
            blocked(group, "音频打开结果为空");
            group.noteOpenFailed(nowMs);
            return false;
        }
        // 起播点在投出后台任务那一 tick 已定死：准备期间 elapsedMs 照常前进但没出声，
        // 按它起播才不会把开头几十到几百毫秒当成"已播"跳过。
        boolean opened = openPrepared(prepared, group, startMs);
        if (!opened) {
            prepared.discard();
            group.noteOpenFailed(nowMs);
            return false;
        }
        // 成功建源：声源自己持有解码数据，PreparedAudio 只是"打开前的准备结果"，用完即可失去引用
        group.noteOpenSucceeded();
        return true;
    }

    /**
     * 打开失败的统一出口（同步打开 / 后台准备 / 主线程建源共用）：写阻断原因、
     * 内容损坏才怀疑缓存文件、收掉这一组（顺带作废在途任务）。
     */
    private static void failOpen(SourceGroup group, Throwable error) {
        // 先收掉这一组（dispose 会清 blockedReason），再把原因写回去，别让失败原因记完就被抹掉
        group.dispose();
        if (error instanceof IOException) {
            String cause = describe((Exception) error);
            blocked(group, "打不开音频文件：" + cause);
            // 失败原因留在组上：界面上的"正在播放"说的是服务端，本设备为什么不出声是另一回事。
            // 没有它，这次失败就只剩日志里的一行 WARN，玩家在界面上看不出任何异样。
            group.openFailureReason = cause;
            // 打不开的若是缓存文件，说明盘上那份已不是它该有的内容（决策 AQ）。
            // 只有"内容解不开"才去怀疑文件；"这一版不支持"或读盘失败都不能删玩家的歌。
            if (error instanceof AudioException && ((AudioException) error).isCorrupt()) {
                CacheVerifier.suspect(group.track, group.file);
            }
        } else {
            // 声卡一侧彻底崩了时不要把客户端拖崩
            String cause = String.valueOf(error);
            blocked(group, "创建音频源失败：" + cause);
            group.openFailureReason = cause;
        }
    }

    /** 同文件去重键：路径 + 大小 + 修改时间（文件被替换后不与旧准备结果合并）。 */
    private static String openKeyOf(File file) {
        return file.getAbsolutePath() + "|" + file.length() + "|" + file.lastModified();
    }

    /** 在途批次的收尾记账（调用方持有 OPEN_LOCK）。 */
    private static void releaseBatchLocked(OpenBatch batch) {
        if (OPEN_BATCHES.get(batch.key) == batch) {
            OPEN_BATCHES.remove(batch.key);
        }
        outstandingBatches = Math.max(0, outstandingBatches - 1);
    }

    /** 后台 prepare 批次：读盘、解容器（不含任何 AL 调用），完成后把结果分给所有等待者。 */
    private static void runOpenBatch(final AsyncAudioBackend backend, final OpenBatch batch) {
        synchronized (OPEN_LOCK) {
            boolean anyLive = false;
            for (PendingOpen waiter : batch.waiters) {
                if (!waiter.cancelled) {
                    anyLive = true;
                    break;
                }
            }
            if (!anyLive) {
                // 等待者全取消了：不读盘，直接释放队列名额
                batch.waiters.clear();
                releaseBatchLocked(batch);
                return;
            }
            batch.started = true;
        }
        PreparedAudio prepared = null;
        Throwable error = null;
        try {
            prepared = backend.prepareTrack(batch.file);
        } catch (Exception e) {
            // 只把常规失败（IO / 运行时异常）当作打开失败；Error 不吞（不进入退避重试）
            error = e;
        }
        List<PendingOpen> waiters;
        synchronized (OPEN_LOCK) {
            waiters = new ArrayList<PendingOpen>(batch.waiters);
            batch.waiters.clear();
            releaseBatchLocked(batch);
        }
        int live = 0;
        for (PendingOpen waiter : waiters) {
            if (!waiter.cancelled) {
                live++;
            }
        }
        if (live == 0) {
            if (prepared != null) {
                prepared.discard();
            }
            if (error != null) {
                Log.warn("后台打开任务已作废，丢弃失败结果 文件「" + batch.file.getName() + "」",
                    error);
            } else if (prepared != null) {
                Log.debug("后台打开任务已作废，丢弃已备好的结果 文件「" + batch.file.getName() + "」");
            }
            return;
        }
        PreparedAudio shared = prepared == null ? null : new SharedPrepared(prepared, live);
        for (PendingOpen waiter : waiters) {
            synchronized (waiter) {
                if (waiter.cancelled || waiter.done) {
                    if (shared != null) {
                        shared.discard();
                    }
                    continue;
                }
                waiter.prepared = shared;
                waiter.error = error;
                waiter.done = true;
            }
        }
    }

    /** 后台 prepare：读盘、解容器（不含任何 AL 调用），完成后把结果交给主线程。 */
    private static void requestOpen(final AsyncAudioBackend backend, final SourceGroup group,
                                    long nowMs) {
        final PendingOpen pending = new PendingOpen();
        pending.requestedAtMs = nowMs;
        // 起点在投出任务这一 tick 就定死：后台 prepare 耗时（读盘 / Opus 扫整份文件 granule）
        // 不该被算进"已播"，否则建源时从更靠后的位置起播，开头被吞几十到几百毫秒。
        pending.startMs = startTargetOf(group);
        final File file = group.file;
        final String key = openKeyOf(file);
        final OpenBatch batch;
        synchronized (OPEN_LOCK) {
            OpenBatch existing = OPEN_BATCHES.get(key);
            if (existing != null) {
                // 同一个文件已经在准备：合并等待，不再多排一个后台任务
                existing.waiters.add(pending);
                pending.batch = existing;
                group.pendingOpen = pending;
                return;
            }
            if (outstandingBatches >= MAX_PENDING_OPENS) {
                // 队头卡住 / 慢盘积压：明确拒绝这一次打开并进入冷却，不再把队列越堆越长
                blocked(group, "后台打开排队已满（前一个任务可能卡住）");
                group.noteOpenFailed(nowMs);
                Log.warn("后台打开排队已满 batches=" + outstandingBatches
                    + " 曲目「" + group.track + "」");
                return;
            }
            batch = new OpenBatch(key, file);
            batch.waiters.add(pending);
            pending.batch = batch;
            OPEN_BATCHES.put(key, batch);
            outstandingBatches++;
            group.pendingOpen = pending;
        }
        try {
            ClientThreads.execute(OPENER, new Runnable() {
                @Override
                public void run() {
                    runOpenBatch(backend, batch);
                }
            });
        } catch (RejectedExecutionException e) {
            // 关停中：按打开失败处理（走冷却，不每 tick 重投）
            synchronized (OPEN_LOCK) {
                releaseBatchLocked(batch);
                batch.waiters.clear();
            }
            pending.cancelled = true;
            if (group.pendingOpen == pending) {
                group.pendingOpen = null;
            }
            group.noteOpenFailed(nowMs);
        }
    }

    /**
     * 用后台备好的数据在主线程建一路声源，并 seek 到"这一组已经播了多少"。
     *
     * @param startMs 投出后台任务那一 tick 定下的起播点（后台准备耗时不吞开头）
     */
    private static boolean openPrepared(PreparedAudio prepared, SourceGroup group, long startMs) {
        group.startOffsetMs = startMs;
        try {
            group.audio = prepared.openTrack(startMs);
            group.audio.pump();
            // 起播点已被这一路流消费（对账判的 RESTART 目标、或"曲末附近改从头播"的修正）
            group.consumePendingSeek();
            Log.debug("建源 曲目「" + group.track + "」from=" + startMs
                + "ms pos=" + group.pos);
            return true;
        } catch (IOException | RuntimeException e) {
            failOpen(group, e);
            return false;
        }
    }

    private static long startTargetOf(SourceGroup group) {
        long durationMs = durationMsOf(group);
        // 起播点落在曲末附近就从 0 开始（见 SeekPlan.restartTarget 的说明）。
        // 没有这条，一次算错的 elapsed 会让"建源即播完"，表现正好是"点了播放没声音"。
        long startMs = SeekPlan.restartTarget(group.elapsedMs, durationMs);
        if (startMs != group.elapsedMs) {
            Log.debug("曲目「" + group.track + "」起播点 "
                + group.elapsedMs + "ms 落在曲末（时长 " + durationMs + "ms），改从头播");
        }
        return startMs;
    }

    /** 开一路播放流，并 seek 到"这一组已经播了多少"（同步后端 / 测试假后端走这条路）。 */
    private static boolean open(AudioBackend backend, SourceGroup group) {
        long startMs = startTargetOf(group);
        group.startOffsetMs = startMs;
        try {
            group.audio = backend.openTrack(group.file, startMs);
            group.audio.pump();
            // 起播点已被这一路流消费（对账判的 RESTART 目标、或"曲末附近改从头播"的修正）
            group.consumePendingSeek();
            Log.debug("建源 曲目「" + group.track + "」from=" + startMs
                + "ms pos=" + group.pos);
            return true;
        } catch (IOException | RuntimeException e) {
            failOpen(group, e);
            return false;
        }
    }

    private static String describe(Exception e) {
        if (e instanceof AudioException) {
            return e.getMessage();
        }
        return e.toString();
    }

    /**
     * 记录并打印"这一组为什么不出声"。
     *
     * <p>只在原因**变化**时打一行。所以 reason 里**不要带随 tick 变化的数字**——
     * 把"晚加入 908 tick"写进原因文本，一首歌就能刷几百行。
     */
    private static void blocked(SourceGroup group, String reason) {
        if (reason.equals(group.blockedReason)) {
            return;
        }
        group.blockedReason = reason;
        Log.warn("曲目「" + group.track + "」本设备不出声：" + reason
            + "（gain=" + group.gain + " elapsed=" + group.elapsedMs
            + " pos=" + group.pos + "）");
    }

    /** 时长上报：服务端手上没有文件，曲末推进需要它（现由 index.ndjson 提供）。 */
    private static void reportDurationIfNeeded(SourceGroup group) {
        if (group.reported || group.analysis == null) {
            return;
        }
        int ticks = Math.round(group.analysis.seconds() * 20.0F);
        if (ticks <= 0) {
            return;
        }
        group.reported = true;
        ModNetwork.sendToServer(PacketSpeakerAction.duration(group.pos, ticks));
    }

    /** 这一组的曲目时长（毫秒）；还没扫到峰值/时长时返回 0（未知）。 */
    private static long durationMsOf(SourceGroup group) {
        // 服务端先知道（它收过上报），本地可能还没扫完；两者都只用来做"起播点是否落在曲末"的判断
        return group.serverDurationMs > 0L ? group.serverDurationMs : group.durationMs();
    }
}
