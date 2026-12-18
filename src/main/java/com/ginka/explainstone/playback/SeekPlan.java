package com.ginka.explainstone.playback;

/**
 * "要不要把声源挪到某个位置"的判定（决策 W 的对账分级）。
 *
 * <p>背景：服务端每 5 秒给一次权威进度，客户端每秒会收到很多次心跳级的数字变化。**每次都对账就
 * seek 一次，听感上是持续性的"咔"**——数字看着准了，实际更难听。
 * 所以把判定抽出来：
 *
 * <table>
 *   <tr><th>情况</th><th>动作</th></tr>
 *   <tr><td>目标在当前位置**之前**，且超前超过 {@code restartTolerance}（默认 2000ms）</td><td>{@code RESTART_AND_SKIP}（只能重开文件从头跳过）</td></tr>
 *   <tr><td>目标在当前位置**之前**，但超前 ≤ {@code restartTolerance}</td><td>{@code NONE}（只改界面数字）</td></tr>
 *   <tr><td>目标在之后，但差距 ≤ 容差（默认 750ms）</td><td>{@code NONE}（只改界面数字）</td></tr>
 *   <tr><td>目标在之后，差距 &gt; 容差</td><td>{@code SKIP_FORWARD}（解码丢弃）</td></tr>
 * </table>
 *
 * <p>纯逻辑，不碰 OpenAL——真正的 seek 由引擎执行，这里只回答"值不值得"。
 */
public final class SeekPlan {

    /** 默认容差 750ms：人耳能听出 100ms 级的不同步，但每隔几秒一次的 100ms 回归没人注意，而 seek 的代价是明显停顿。 */
    public static final long DEFAULT_TOLERANCE_MS = 750L;

    /** 解码速度的规划用常量（保守值，远低于实测）。
     *
     * <p>它只用来**估算**"跳 3 分钟要静音多久"（要量这个数），不参与播放决策。
     * PLAN §4.6 实测整曲解码约 690 倍实时、E.5 S8 记 500–600 倍；这里保留 20 倍只是保守估。
     */
    public static final int DECODE_SPEED_FACTOR = 20;

    /** 起播点离曲末小于这个距离时，改从 0 开始（见 {@link #restartTarget}）。 */
    public static final long TAIL_GUARD_MS = 500L;

    /**
     * 「本机超前」要超到这个数才值得重开声源。
     *
     * <p>超前没有廉价的修法：AL 的源不能倒退，唯一手段是关闭重开，代价是可听见的断点
     * （几百毫秒的静音 + 重新填缓冲）。所以这道门槛比 {@link #DEFAULT_TOLERANCE_MS} 高一个量级——
     * 宁可让玩家比服务端早一两秒，也不要每 5 秒断一次。
     *
     * <p>**这个偏差是结构性的**：本机位置取自 AL 已播采样（跟真实时间走），目标位置按客户端 tick
     * 累加（20 tick/秒，卡一下就走慢）。服务端过载时客户端 tick 更容易掉，超前会更明显——
     * 这正是"服务器忙的时候尤其频繁中断"的来源。
     */
    public static final long RESTART_TOLERANCE_MS = 2000L;

    public enum Action {
        /** 不动声源。 */
        NONE,
        /** 当前源继续，向前解码丢弃 {@code skipMs}。 */
        SKIP_FORWARD,
        /** 目标在当前之前：必须重开文件，再解码丢弃 {@code skipMs}。 */
        RESTART_AND_SKIP
    }

    private final Action action;
    private final long targetMs;
    private final long skipMs;

    private SeekPlan(Action action, long targetMs, long skipMs) {
        this.action = action;
        this.targetMs = targetMs;
        this.skipMs = skipMs;
    }

    public static SeekPlan decide(long enginePositionMs, long targetMs) {
        return decide(enginePositionMs, targetMs, DEFAULT_TOLERANCE_MS, RESTART_TOLERANCE_MS);
    }

    public static SeekPlan decide(long enginePositionMs, long targetMs, long toleranceMs) {
        return decide(enginePositionMs, targetMs, toleranceMs, RESTART_TOLERANCE_MS);
    }

    /**
     * 结尾保护区：目标离曲末不到 500ms 时，干脆从头开始。
     *
     * <p><b>为什么需要它</b>：建源时给的起播位置若落在曲末，源建出来立刻播完，之后没有任何东西
     * 会重建它，于是就静音到玩家手动改列表为止（改列表会让组被回收重建）——症状是"第一次点播放
     * 没声音，去列表里取消再勾选一下就有了"。
     *
     * <p>与其纠缠"那个位置是怎么算错的"，不如先立一条规则：**如果起播点已经在结尾附近，
     * 从头播比从结尾播更有用**。差 500ms 的位置对齐远不如"有声音"重要。
     *
     * @param targetMs   想从哪里开始
     * @param durationMs 曲目时长；0/负数表示未知，此时原样返回
     */
    public static long restartTarget(long targetMs, long durationMs) {
        long safe = Math.max(0L, targetMs);
        if (durationMs > 0L && safe >= durationMs - TAIL_GUARD_MS) {
            return 0L;
        }
        return safe;
    }

    /**
     * @param enginePositionMs 本设备声源现在的位置（听到哪了）
     * @param targetMs         服务端认为应该在哪
     * @param toleranceMs      允许不动的偏差；<=0 表示"必须精确"
     */
    public static SeekPlan decide(long enginePositionMs, long targetMs, long toleranceMs,
                                  long restartToleranceMs) {
        long safeTarget = Math.max(0L, targetMs);
        long safeEngine = Math.max(0L, enginePositionMs);
        long tolerance = Math.max(0L, toleranceMs);
        long restartTolerance = Math.max(0L, restartToleranceMs);

        // diff > 0：本机落后（要往前追）；diff < 0：本机超前（只能靠重开往回拉）
        long diff = safeTarget - safeEngine;
        if (Math.abs(diff) <= tolerance) {
            return new SeekPlan(Action.NONE, safeTarget, 0L);
        }
        if (diff > 0L) {
            return new SeekPlan(Action.SKIP_FORWARD, safeTarget, diff);
        }
        // 超前：重开的代价是一次可听见的断点，所以门槛远高于容差。
        // 没有这道判断的话，「本机比服务端早 9ms」也会整源重开——
        // 每 5 秒一次，听感就是"播放频繁中断"（S1）。
        if (-diff <= restartTolerance) {
            return new SeekPlan(Action.NONE, safeTarget, 0L);
        }
        return new SeekPlan(Action.RESTART_AND_SKIP, safeTarget, safeTarget);
    }

    public Action action() {
        return action;
    }

    public long targetMs() {
        return targetMs;
    }

    /** 需要解码丢弃多少毫秒的音频。 */
    public long skipMs() {
        return skipMs;
    }

    public boolean isSeekNeeded() {
        return action != Action.NONE;
    }

    /** 估算这次 seek 会让声音停顿多久（毫秒）。
     *
     *  <p>**界面还没接这条提示**（目前只有单测在用）：真要接的时候，判据是
     *  {@link #isNoticeable()}，别在界面里另算一遍。 */
    public long estimatedSkipMillis() {
        if (skipMs <= 0L) {
            return 0L;
        }
        return skipMs / DECODE_SPEED_FACTOR;
    }

    /** 估算停顿超过这个阈值，界面就该给个提示，而不是安静地等。 */
    public boolean isNoticeable() {
        return estimatedSkipMillis() > 200L;
    }

    @Override
    public String toString() {
        return "SeekPlan{" + action + ", target=" + targetMs + "ms, skip=" + skipMs + "ms}";
    }
}
