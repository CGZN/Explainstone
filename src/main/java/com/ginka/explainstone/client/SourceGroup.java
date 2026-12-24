package com.ginka.explainstone.client;

import java.io.File;

import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.TrackAnalysis;
import com.ginka.explainstone.logic.RetryBackoff;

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
    /** 本组最近一次在 tickGroups 里被刷新时的世界 tick：restart() 记下一 tick 起点用它（G9-C7）。 */
    long lastWorldTick;
    /** 起播锚点还没到（准备期）：声源可以提前建好，但还不能出声（决策 BI ②）。 */
    boolean awaitingStart;
    /** 建源时的起播点（毫秒）：真实位置 = startOffsetMs + 音频流的已播位置。 */
    long startOffsetMs;
    /** 还差多少毫秒要从流里解码丢弃（对账判定"落后太多"时用，决策 W 要求不重建声源）。 */
    long pendingSkipMs;
    /** 服务端给的曲目时长（0 = 还不知道）。起播的结尾保护区优先用它，本地还没扫出来也能兜住。 */
    long serverDurationMs;
    boolean repeatOne;
    float gain;
    String blockedReason;
    /**
     * 最近一次"打不开音频文件"的原因（人类可读）；null = 没失败过（或已经好了）。
     *
     * <p>界面上的"正在播放"说的是**服务端**在不在播；本设备为什么不出声是另一回事。
     * 这个字段就是后者的答案：有了它，{@code /es status} 才不会把"打不开"说成"正在起播"，
     * 玩家也有一条能直接看到的提示，不必去翻日志。
     */
    String openFailureReason;
    boolean reported;
    /** 已经"放完但服务端还在播"的连续 tick 数。 */
    int finishedTicks;
    /** 本组是否已经因为"放完却还在播"重来过一次（防死循环）。 */
    boolean restartedOnce;

    /**
     * 打开失败的冷却（见 {@link PlaybackDriver#drive}）：按**文件指纹**（路径 + 大小 + 修改时间）
     * 记，文件被换掉就立刻重试；同一份文件则按 {@link RetryBackoff} 逐次拉长间隔。
     *
     * <p>没有这道冷却时，一份不可播的文件（多声道 Opus、被截断的缓存……）会让客户端每 tick
     * 重读整个文件（≤32 MiB）并重新解头——每秒约 20 次。
     */
    private String openFailKey;
    private int openFailures;
    private long openRetryAtMs;

    /**
     * 对账判了 {@code RESTART_AND_SKIP} 之后记下的"该从哪起播"（毫秒）。
     *
     * <p>不能只写 {@link #elapsedMs}：{@link SpeakerPlayback#tickGroups} 每 tick 都用快照的时钟
     * 重算 elapsed，会把刚写进去的目标冲掉。这里记到建源真正消费掉为止；期间按经过的 tick 往前补。
     */
    private boolean hasPendingSeek;
    private long pendingSeekMs;
    private long pendingSeekAtTick;

    TrackAnalysis analysis;
    /**
     * 当前 {@link #analysis} 对应的分析键（曲名 + 文件指纹，见 {@link TrackAnalysisCache#keyFor}）。
     * 文件被替换 / 换服同名时键变了，旧摘要必须丢掉重取（G9-C4）。
     */
    String analysisKey;
    AudioTrack audio;
    /** 后台读盘/解容器中的打开任务（由 {@link PlaybackDriver} 写入，主线程消费）。 */
    volatile PlaybackDriver.PendingOpen pendingOpen;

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

    /**
     * 单曲循环 / 曲末自愈：整路流重建，比自己 seek 更干净（缓冲区里不会有旧数据）。
     *
     * <p>下一 tick 必须从 0 起播且不能被快照里的旧进度覆盖：这里记一个对账目标 0（从下一 tick 起算），
     * 否则 tickGroups 会用快照重算 elapsed，时长未知时重开会直接落到曲末立即结束（G9-C7）。
     */
    void restart() {
        dispose();
        elapsedMs = 0L;
        requestSeek(0L, lastWorldTick + 1L);
    }

    // ------------------------------------------------------------------ 打开失败冷却

    /** 现在是不是还在"打开失败"的冷却里（同一份文件、未到重试时刻）。 */
    boolean openCoolingDown(long nowMs) {
        if (openFailKey == null || !openFailKey.equals(fileKey())) {
            return false;
        }
        return nowMs < openRetryAtMs;
    }

    /** 记一次打开失败：同一份文件连续失败就逐次拉长下次重试的间隔。 */
    void noteOpenFailed(long nowMs) {
        String key = fileKey();
        if (!key.equals(openFailKey)) {
            openFailKey = key;
            openFailures = 0;
        }
        openFailures++;
        openRetryAtMs = nowMs + RetryBackoff.delayTicks(openFailures) * 50L;
    }

    /** 打开成功：把冷却记录清掉，之前那条"打不开"的理由也不再成立。 */
    void noteOpenSucceeded() {
        openFailKey = null;
        openFailures = 0;
        openRetryAtMs = 0L;
        openFailureReason = null;
    }

    /** 文件指纹：路径 + 大小 + 修改时间。文件被替换 / 补全后指纹变化，冷却随之失效。 */
    private String fileKey() {
        if (file == null) {
            return "";
        }
        return file.getAbsolutePath() + "|" + file.length() + "|" + file.lastModified();
    }

    // ------------------------------------------------------------------ 对账 RESTART 的起播目标

    /** 记下对账判出的起播目标（{@code nowTick} 为当时的世界 tick；之后每过一 tick 自动往前补）。 */
    void requestSeek(long targetMs, long nowTick) {
        hasPendingSeek = true;
        pendingSeekMs = Math.max(0L, targetMs);
        pendingSeekAtTick = nowTick;
        pendingSkipMs = 0L;
    }

    /** 建源成功：这个目标已经被 {@link PlaybackDriver#open} 消费掉了。 */
    void consumePendingSeek() {
        hasPendingSeek = false;
        pendingSeekMs = 0L;
        pendingSeekAtTick = 0L;
    }

    /** 是否还有没被建源消费掉的对账起播目标（单测 / 诊断用）。 */
    boolean hasPendingSeek() {
        return hasPendingSeek;
    }

    /**
     * 这一 tick 用来建源的"已播毫秒"：有未消费的对账目标就按它算（外加经过的 tick），
     * 否则按快照时钟算出来的数。
     */
    long effectiveElapsedMs(long snapshotElapsedMs, long nowTick) {
        if (!hasPendingSeek) {
            return snapshotElapsedMs;
        }
        long drift = Math.max(0L, nowTick - pendingSeekAtTick) * 50L;
        return pendingSeekMs + drift;
    }

    float peak() {
        return analysis == null ? 1.0F : analysis.peak;
    }

    long durationMs() {
        return analysis == null ? 0L : analysis.durationMs;
    }

    void dispose() {
        PlaybackDriver.cancelPendingOpen(this);
        if (audio != null) {
            audio.close();
            audio = null;
        }
        blockedReason = null;
    }
}
