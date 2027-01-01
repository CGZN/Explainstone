package com.ginka.explainstone.client;

import java.io.File;

import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.TrackAnalysis;
import com.ginka.explainstone.logic.LocalPlayability;
import com.ginka.explainstone.logic.RetryBackoff;
import com.ginka.explainstone.playback.PlaybackClock;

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
     * 本机这一路流的代次：每次新建组、换曲重建、单曲循环 / 曲末自愈重来时推进。
     *
     * <p>本机轴（{@link LocalPlayability}）的结论按 {@code (track, generation)} 归属：
     * 旧代次留下的失败记录不能算到新代次头上，否则换歌或重来后仍会显示"打不开"。
     */
    long generation;
    /**
     * 最近一次打开失败的**结构化原因**（受限枚举，不是自由文本）；null = 没失败过（或已经好了）。
     * 只在当前代次且文件指纹未变时通过 {@link #openFailure()} 读出。
     */
    private LocalPlayability.Failure openFailure;
    private long openFailureGeneration = -1L;
    private String openFailureKey;
    boolean reported;
    /** 本组当前这路声源是否已打过 `playback start` 日志（每次建源后首次实际播放打一次）。 */
    boolean playbackLogged;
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
     * 冷却判定用的文件指纹缓存（AUD-C2-3）：每 tick 都调 {@link #openCoolingDown} 时，
     * 同一秒内复用上次 stat 的指纹，避免失败组每 tick 2 次 {@code length()/lastModified()}。
     * 调用方给的 {@code nowMs} 倒退（单测假时钟）时不复用、强制重取，保证"换文件立即失效"可断言。
     */
    private String openCoolKey;
    private long openCoolAtMs;
    /** 指纹缓存有效期（毫秒）。 */
    private static final long OPEN_COOL_KEY_TTL_MS = 1000L;

    /**
     * 对账判了 {@code RESTART_AND_SKIP} 之后记下的"该从哪起播"（毫秒）。
     *
     * <p>不能只写 {@link #elapsedMs}：{@link SpeakerPlayback#tickGroups} 每 tick 都用快照的时钟
     * 重算 elapsed，会把刚写进去的目标冲掉。这里记到建源真正消费掉为止；期间按经过的 tick 往前补。
     */
    private boolean hasPendingSeek;
    private long pendingSeekMs;
    private long pendingSeekAtMs;

    TrackAnalysis analysis;
    /**
     * 当前 {@link #analysis} 对应的分析键（曲名 + 文件指纹，见 {@link TrackAnalysisCache#keyFor}）。
     * 文件被替换 / 换服同名时键变了，旧摘要必须丢掉重取（G9-C4）。
     */
    String analysisKey;
    AudioTrack audio;
    /** 后台读盘/解容器中的打开任务（由 {@link PlaybackDriver} 写入，主线程消费）。 */
    volatile PlaybackDriver.PendingOpen pendingOpen;

    /** 本机代次计数：全进程单调递增，跨组 / 跨会话都不会撞号。 */
    private static long NEXT_GENERATION;

    private static synchronized long nextGeneration() {
        return ++NEXT_GENERATION;
    }

    SourceGroup(BlockPos pos, String track) {
        this.pos = pos;
        this.track = track;
        this.file = TrackFiles.fileOf(track);
        this.generation = nextGeneration();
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
        restart(PlaybackClock.nowMs());
    }

    /** 同 {@link #restart()}，但由调用方给出当前单调毫秒（单测可喂假时钟）。 */
    void restart(long nowMs) {
        dispose();
        // 重来一次属于新代次：上一代次的打开失败（及冷却）不能继续算在这一代头上
        generation = nextGeneration();
        clearOpenFailure();
        openFailKey = null;
        openFailures = 0;
        openRetryAtMs = 0L;
        openCoolKey = null;
        openCoolAtMs = 0L;
        elapsedMs = 0L;
        requestSeek(0L, nowMs);
    }

    // ------------------------------------------------------------------ 打开失败冷却

    /** 现在是不是还在"打开失败"的冷却里（同一份文件、未到重试时刻）。 */
    boolean openCoolingDown(long nowMs) {
        if (openFailKey == null) {
            return false;
        }
        String key;
        if (openCoolKey != null && nowMs >= openCoolAtMs
            && nowMs - openCoolAtMs < OPEN_COOL_KEY_TTL_MS) {
            key = openCoolKey;
        } else {
            key = fileKey();
            openCoolKey = key;
            openCoolAtMs = nowMs;
        }
        if (!openFailKey.equals(key)) {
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
        openCoolKey = key;
        openCoolAtMs = nowMs;
        openFailures++;
        openRetryAtMs = nowMs + RetryBackoff.delayTicks(openFailures) * 50L;
    }

    /** 记一次结构化的打开失败（绑定当前代次与文件指纹）；调用方同时仍调用 {@link #noteOpenFailed} 进入冷却。 */
    void noteOpenFailure(LocalPlayability.Failure failure) {
        if (failure == null) {
            return;
        }
        openFailure = failure;
        openFailureGeneration = generation;
        openFailureKey = fileKey();
    }

    /**
     * 当前代次仍然成立的失败原因；没失败过、换过代次、或文件指纹变了（被替换 / 删除 / 补全）
     * 都返回 null，并把已失效的记录清掉。
     */
    LocalPlayability.Failure openFailure() {
        if (openFailure == null) {
            return null;
        }
        if (openFailureGeneration != generation || !fileKey().equals(openFailureKey)) {
            clearOpenFailure();
            return null;
        }
        return openFailure;
    }

    private void clearOpenFailure() {
        openFailure = null;
        openFailureGeneration = -1L;
        openFailureKey = null;
    }

    /** 打开成功：把冷却记录清掉，之前那条"打不开"的失败也不再成立。 */
    void noteOpenSucceeded() {
        openFailKey = null;
        openFailures = 0;
        openRetryAtMs = 0L;
        openCoolKey = null;
        openCoolAtMs = 0L;
        clearOpenFailure();
    }

    /** 文件指纹：路径 + 大小 + 修改时间。文件被替换 / 补全后指纹变化，冷却随之失效。 */
    private String fileKey() {
        if (file == null) {
            return "";
        }
        return file.getAbsolutePath() + "|" + file.length() + "|" + file.lastModified();
    }

    // ------------------------------------------------------------------ 对账 RESTART 的起播目标

    /** 记下对账判出的起播目标（{@code nowMs} 为当时的单调毫秒；之后按经过的毫秒自动往前补）。 */
    void requestSeek(long targetMs, long nowMs) {
        hasPendingSeek = true;
        pendingSeekMs = Math.max(0L, targetMs);
        pendingSeekAtMs = nowMs;
        pendingSkipMs = 0L;
    }

    /** 建源成功：这个目标已经被 {@link PlaybackDriver#open} 消费掉了。 */
    void consumePendingSeek() {
        hasPendingSeek = false;
        pendingSeekMs = 0L;
        pendingSeekAtMs = 0L;
    }

    /** 是否还有没被建源消费掉的对账起播目标（单测 / 诊断用）。 */
    boolean hasPendingSeek() {
        return hasPendingSeek;
    }

    /**
     * 这一 tick 用来建源的"已播毫秒"：有未消费的对账目标就按它算（外加经过的单调毫秒），
     * 否则按快照时钟算出来的数。
     */
    long effectiveElapsedMs(long snapshotElapsedMs, long nowMs) {
        if (!hasPendingSeek) {
            return snapshotElapsedMs;
        }
        long drift = nowMs <= pendingSeekAtMs ? 0L : nowMs - pendingSeekAtMs;
        if (drift < 0L) {
            drift = Long.MAX_VALUE;
        }
        return drift > Long.MAX_VALUE - pendingSeekMs ? Long.MAX_VALUE : pendingSeekMs + drift;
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
        playbackLogged = false;
    }
}
