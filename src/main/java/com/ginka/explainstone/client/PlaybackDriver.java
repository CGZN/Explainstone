package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import com.ginka.explainstone.audio.AsyncAudioBackend;
import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.PreparedAudio;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketSpeakerAction;
import com.ginka.explainstone.playback.SeekPlan;
import com.ginka.explainstone.util.Log;

/**
 * 驱动一路声源：对账追赶、建源、曲末自愈、失败归因。
 *
 * <p>原来这些方法住在 {@code SpeakerPlayback} 里（{@code drive} / {@code open} / {@code blocked}
 * / {@code reportDurationIfNeeded} / {@code durationMsOf}），与"扫方块、分组、算增益、发状态包"
 * 混在一个类。搬出来之后，{@code SpeakerPlayback} 只回答"这一 tick 有哪几组、各自多响"，
 * **"怎么让这一组出声"全在这里**。
 *
 * <p>它是**无状态**的：音频后端与"是否挂起"都从参数进来，不读任何静态字段。所以它不持有
 * 播放调度的状态，也不需要单例——这也是能整块搬走的前提。打开失败的冷却（按文件指纹 +
 * {@code RetryBackoff} 退避）记在 {@link SourceGroup} 上，本类不另存静态表。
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
     * 后台读盘/解容器（{@link AsyncAudioBackend#prepareTrack}）：单线程串行，避免多个方块同时
     * 建源时把磁盘打满；结果由 {@link PendingOpen} 交回主线程，再在 {@link #drive} 里建 AL 声源。
     */
    private static final ExecutorService OPENER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "explainstone-open");
        thread.setDaemon(true);
        return thread;
    });

    /** 一次后台打开任务：主线程投出，后台线程填结果，主线程下一次 {@link #drive} 取走。 */
    static final class PendingOpen {
        /**
         * 投出这个任务的那一 tick 算好的起播点（毫秒）：后台读盘 / 解容器要花退几十到几百毫秒，
         * 期间 {@code group.elapsedMs} 仍在按本设备时钟前进。若等完成后再算，这段准备时间会被当成
         * "已经播过"而从开头跳过（Opus 尤其明显：打开时要扫整份文件算末页 granule）。
         * 与旧同步打开同口径——在"决定开这一路"的时刻定起点，准备本身不吞开头。
         */
        long startMs;
        boolean done;
        PreparedAudio prepared;
        Throwable error;
    }

    private PlaybackDriver() {
    }

    /** 作废一个还没建声源的后台打开任务（换歌 / 断线 / 重来）：已备好的结果在这里丢弃。 */
    static void cancelPendingOpen(SourceGroup group) {
        PendingOpen pending = group.pendingOpen;
        group.pendingOpen = null;
        if (pending == null) {
            return;
        }
        synchronized (pending) {
            if (pending.prepared != null) {
                pending.prepared.discard();
                pending.prepared = null;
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
                // 音量为 0 就不建源：建了也只是白占 AL 资源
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
        PreparedAudio prepared;
        Throwable error;
        long startMs;
        synchronized (pending) {
            if (!pending.done) {
                return false;
            }
            if (group.pendingOpen != pending) {
                return false;
            }
            group.pendingOpen = null;
            prepared = pending.prepared;
            pending.prepared = null;
            error = pending.error;
            startMs = pending.startMs;
        }
        if (error != null) {
            gateOpenFailure(group, error);
            group.noteOpenFailed(nowMs);
            return false;
        }
        if (prepared == null) {
            blocked(group, "音频打开结果为空");
            group.dispose();
            group.noteOpenFailed(nowMs);
            return false;
        }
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

    /** 把后台 prepare 抛出的失败按原来的两类口径落到阻断原因 / 缓存怀疑 / 冷却。 */
    private static void gateOpenFailure(SourceGroup group, Throwable error) {
        if (error instanceof IOException) {
            blocked(group, "打不开音频文件：" + describe((Exception) error));
            if (error instanceof AudioException && ((AudioException) error).isCorrupt()) {
                CacheVerifier.suspect(group.track, group.file);
            }
        } else {
            blocked(group, "创建音频源失败：" + error);
        }
        group.dispose();
    }

    /** 后台 prepare：读盘、解容器（不含任何 AL 调用），完成后把结果交给主线程。 */
    private static void requestOpen(final AsyncAudioBackend backend, final SourceGroup group,
                                    long nowMs) {
        final PendingOpen pending = new PendingOpen();
        // 起点在投出任务这一 tick 就定死：后台 prepare 耗时（读盘 / Opus 扫整份文件 granule）
        // 不该被算进"已播"，否则建源时从更靠后的位置起播，开头被吞几十到几百毫秒。
        pending.startMs = startTargetOf(group);
        group.pendingOpen = pending;
        final File file = group.file;
        try {
            OPENER.execute(new Runnable() {
                @Override
                public void run() {
                    PreparedAudio prepared = null;
                    Throwable error = null;
                    try {
                        prepared = backend.prepareTrack(file);
                    } catch (Throwable t) {
                        error = t;
                    }
                    synchronized (pending) {
                        if (group.pendingOpen != pending) {
                            // 期间换歌 / 断线 / 重来：结果作废，已分配的内存直接还给 GC
                            if (prepared != null) {
                                prepared.discard();
                            }
                            return;
                        }
                        pending.prepared = prepared;
                        pending.error = error;
                        pending.done = true;
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            // 关停中：按打开失败处理（走冷却，不每 tick 重投）
            group.pendingOpen = null;
            group.noteOpenFailed(nowMs);
        }
    }

    /**
     * 用后台备好的数据在主线程建一路声源，并 seek 到"这一组已经播了多少"。
     *
     * @param startMs 投出后台任务那一 tick 定下的起播点（见 {@link PendingOpen#startMs}）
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
        } catch (IOException e) {
            blocked(group, "打不开音频文件：" + describe(e));
            if (e instanceof AudioException && ((AudioException) e).isCorrupt()) {
                CacheVerifier.suspect(group.track, group.file);
            }
            group.dispose();
            return false;
        } catch (RuntimeException e) {
            blocked(group, "创建音频源失败：" + e);
            group.dispose();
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
        } catch (IOException e) {
            blocked(group, "打不开音频文件：" + describe(e));
            // 打不开的若是缓存文件，说明盘上那份已不是它该有的内容（决策 AQ）。
            // 只有"内容解不开"才去怀疑文件；"这一版不支持"或读盘失败都不能删玩家的歌。
            if (e instanceof AudioException && ((AudioException) e).isCorrupt()) {
                CacheVerifier.suspect(group.track, group.file);
            }
            group.dispose();
            return false;
        } catch (RuntimeException e) {
            // 声卡一侧彻底崩了时不要把客户端拖崩
            blocked(group, "创建音频源失败：" + e);
            group.dispose();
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
