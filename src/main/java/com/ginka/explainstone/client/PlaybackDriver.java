package com.ginka.explainstone.client;

import java.io.IOException;

import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.AudioException;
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
 * <p>线程：只在客户端主线程调用（{@code SpeakerPlayback.tick} 里）。
 */
final class PlaybackDriver {

    /**
     * 曲末自愈的宽限期（tick）。
     *
     * <p>正常情况下服务端 10 tick 内就会换歌；超过 2 秒还"本地已放完、服务端仍在播"，说明
     * 曲目时长对不上（服务端拿不到时长就不会推进），此时从头重来一次，别让方块静音到玩家手动改列表。
     */
    private static final int FINISHED_GRACE_TICKS = 40;

    private PlaybackDriver() {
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
            if (!open(backend, group)) {
                group.noteOpenFailed(nowMs);
                return;
            }
            group.noteOpenSucceeded();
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

    /** 开一路播放流，并 seek 到"这一组已经播了多少"。 */
    private static boolean open(AudioBackend backend, SourceGroup group) {
        long durationMs = durationMsOf(group);
        // 起播点落在曲末附近就从 0 开始（见 SeekPlan.restartTarget 的说明）。
        // 没有这条，一次算错的 elapsed 会让"建源即播完"，表现正好是"点了播放没声音"。
        long startMs = SeekPlan.restartTarget(group.elapsedMs, durationMs);
        if (startMs != group.elapsedMs) {
            Log.debug("曲目「" + group.track + "」起播点 "
                + group.elapsedMs + "ms 落在曲末（时长 " + durationMs + "ms），改从头播");
        }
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
