package com.ginka.explainstone.client;

import java.io.File;

import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.TrackAnalysis;

import net.minecraft.util.math.BlockPos;

/**
 * 一个在播方块自己那一路流：位置、进度、对账都只归它。
 *
 * <p>原来叫 {@code SpeakerPlayback.Group}，是私有的内部类。提出来（S3）是为了让
 * {@code PlaybackDriver} 能接管"驱动 / 对账 / 追赶"，而不必把整个播放调度类的静态状态
 * 一起搬走。**字段与行为一字未改**，可见性从私有变成包级。
 *
 * <p>为什么必须一块一个：同曲的两块若共享一路流，任一方的对账都会把另一方的位置一起拽走，
 * 表现是"进度反复跳变"。
 */
final class SourceGroup {

    final BlockPos pos;
    final String track;
    /** 音频文件；**可以为 null（后到）**：多人下这首是刚下载回来的，组可能比文件先存在。 */
    File file;
    /** 本块的振幅（音量² × 距离衰减），算跨组增益预算用。 */
    float amplitude;

    long elapsedMs;
    /** 建源时的起播点（毫秒）：真实位置 = startOffsetMs + 音频流的已播位置。 */
    long startOffsetMs;
    /** 还差多少毫秒要从流里解码丢弃（对账判定"落后太多"时用，决策 W 要求不重建声源）。 */
    long pendingSkipMs;
    /** 服务端给的曲目时长（0 = 还不知道）。起播的结尾保护区优先用它，本地还没扫出来也能兜住。 */
    long serverDurationMs;
    boolean repeatOne;
    float gain;
    String blockedReason;
    boolean reported;
    /** 已经"放完但服务端还在播"的连续 tick 数。 */
    int finishedTicks;
    /** 本组是否已经因为"放完却还在播"重来过一次（防死循环）。 */
    boolean restartedOnce;

    TrackAnalysis analysis;
    AudioTrack audio;

    SourceGroup(BlockPos pos, String track) {
        this.pos = pos;
        this.track = track;
        this.file = TrackFiles.fileOf(track);
    }

    /** 真实播放位置（毫秒）：起播点 + 音频流自己走过多远（含跳过的部分）。 */
    long enginePositionMs() {
        long inTrack = audio == null ? 0L : audio.positionMs();
        return startOffsetMs + Math.max(0L, inTrack);
    }

    boolean isFinished() {
        return audio != null && audio.isFinished();
    }

    /** 单曲循环：整路流重建，比自己 seek 更干净（缓冲区里不会有旧数据）。 */
    void restart() {
        dispose();
        elapsedMs = 0L;
    }

    float peak() {
        return analysis == null ? 1.0F : analysis.peak;
    }

    long durationMs() {
        return analysis == null ? 0L : analysis.durationMs;
    }

    void dispose() {
        if (audio != null) {
            audio.close();
            audio = null;
        }
        blockedReason = null;
    }
}
