package com.ginka.explainstone.playback;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 快照时钟：准备期不算已播。
 *
 * <p>这组用例防的是"每首歌开头被吞掉一段"：服务端起播留 1 秒准备时间，锚点在未来，
 * 而快照里的 elapsed 是 0。若把"发包到现在"整段都算进进度，客户端就会从第 1 秒开始播。
 */
public class SnapshotClockTest {

    /** 服务端在 tick 100 发包，锚点 120：准备期正好 1 秒。 */
    @Test
    public void startDelayIsAnchorMinusSend() {
        assertEquals(1000L, SnapshotClock.startDelayMs(120L, 100L, 40L));
    }

    /** 锚点就在发包时刻（已经在播）：没有准备期。 */
    @Test
    public void anchorInPastHasNoDelay() {
        assertEquals(0L, SnapshotClock.startDelayMs(100L, 100L, 40L));
        assertEquals(0L, SnapshotClock.startDelayMs(80L, 100L, 40L));
    }

    /** 旧包不带锚点 / 不带发包时刻：按"立刻起播"处理，不猜。 */
    @Test
    public void missingFieldsMeanNoDelay() {
        assertEquals(0L, SnapshotClock.startDelayMs(0L, 100L, 40L));
        assertEquals(0L, SnapshotClock.startDelayMs(120L, 0L, 40L));
    }

    /** 两端时钟差出几百 tick 时限幅，否则会算出几十秒的准备期。 */
    @Test
    public void delayIsCapped() {
        assertEquals(40L * 50L, SnapshotClock.startDelayMs(10_000L, 100L, 40L));
    }

    /** 准备期内：进度停在基准，一分一秒都不往前涨。 */
    @Test
    public void elapsedFrozenDuringStartDelay() {
        assertEquals(0L, SnapshotClock.elapsedMs(0L, 0L, 1000L));
        assertEquals(0L, SnapshotClock.elapsedMs(0L, 400L, 1000L));
        assertEquals(0L, SnapshotClock.elapsedMs(0L, 1000L, 1000L));
    }

    /** 跨过锚点那一刻从基准开始走，按下个 50ms 一格递增，不跳变。 */
    @Test
    public void elapsedStartsAtAnchor() {
        assertEquals(50L, SnapshotClock.elapsedMs(0L, 1050L, 1000L));
        assertEquals(500L, SnapshotClock.elapsedMs(0L, 1500L, 1000L));
    }

    /** 已经在播的快照（没有准备期）：收到多久就算多久，与旧行为一致。 */
    @Test
    public void noDelayCountsFromSend() {
        assertEquals(500L, SnapshotClock.elapsedMs(0L, 500L, 0L));
        assertEquals(12_500L, SnapshotClock.elapsedMs(12_000L, 500L, 0L));
    }

    /** 暂停后续播：基准不是 0，准备期内必须停在基准上（"从暂停点继续"不能倒回 0）。 */
    @Test
    public void resumeKeepsBaseDuringStartDelay() {
        assertEquals(30_000L, SnapshotClock.elapsedMs(30_000L, 600L, 1000L));
        assertEquals(30_400L, SnapshotClock.elapsedMs(30_000L, 1400L, 1000L));
    }

    /** 包在路上就过了锚点：扣完准备期仍有剩余，不能变成负数。 */
    @Test
    public void latePacketNeverGoesNegative() {
        assertEquals(0L, SnapshotClock.elapsedMs(0L, 0L, 1000L));
    }

    /** G9-I7：外来极值不能把饱和加法撑成负数。 */
    @Test
    public void elapsedSaturatesOnExtremeBase() {
        assertEquals(Long.MAX_VALUE, SnapshotClock.elapsedMs(Long.MAX_VALUE, 1L, 0L));
        assertEquals(Long.MAX_VALUE, SnapshotClock.elapsedMs(Long.MAX_VALUE - 10L, 50L, 0L));
        assertEquals(Long.MAX_VALUE - 5L,
            SnapshotClock.elapsedMs(Long.MAX_VALUE - 10L, 5L, 0L));
        assertEquals(Long.MAX_VALUE, SnapshotClock.elapsedMs(0L, Long.MAX_VALUE, 0L));
    }

    /** 还要等多久：收到时减去包年龄，之后按期递减，过了锚点归 0。 */
    @Test
    public void untilStartCountsDown() {
        assertEquals(1000L, SnapshotClock.untilStartMs(1000L, 0L));
        assertEquals(600L, SnapshotClock.untilStartMs(1000L, 400L));
        assertEquals(0L, SnapshotClock.untilStartMs(1000L, 1000L));
        assertEquals(0L, SnapshotClock.untilStartMs(1000L, 5000L));
        assertEquals(0L, SnapshotClock.untilStartMs(0L, 0L));
    }

    /** 两个量必须互补：等到 0 的那一刻，进度刚好是基准。同一条时间轴，不能各算一套。 */
    @Test
    public void waitAndElapsedAgreeAtAnchor() {
        long startDelay = SnapshotClock.startDelayMs(120L, 100L, 40L);
        long sinceSend = 400L;
        assertEquals(600L, SnapshotClock.untilStartMs(startDelay, sinceSend));
        assertEquals(0L, SnapshotClock.elapsedMs(0L, sinceSend, startDelay));
        assertEquals(0L, SnapshotClock.untilStartMs(startDelay, sinceSend + 600L));
        assertEquals(0L, SnapshotClock.elapsedMs(0L, sinceSend + 600L, startDelay));
    }

    /** 距发包时长 = 收到后停留的单调毫秒 + 接收时算好的包年龄。 */
    @Test
    public void sinceSendAddsWaitAndPacketAge() {
        assertEquals(2250L, SnapshotClock.sinceSendMs(3000L, 1000L, 250L));
        assertEquals(250L, SnapshotClock.sinceSendMs(1000L, 1000L, 250L));
        assertEquals(0L, SnapshotClock.sinceSendMs(1000L, 1000L, 0L));
    }

    /** 单调时钟倒退或同一刻：停留时长按 0，包年龄仍照算。 */
    @Test
    public void sinceSendClampsBackwardsClock() {
        assertEquals(250L, SnapshotClock.sinceSendMs(900L, 1000L, 250L));
        assertEquals(0L, SnapshotClock.sinceSendMs(1000L, 1000L, 0L));
    }

    /** 负的包年龄按 0；毫秒差值不再量化成 50ms 整数倍。 */
    @Test
    public void sinceSendKeepsMillisecondResolution() {
        assertEquals(1L, SnapshotClock.sinceSendMs(1001L, 1000L, 0L));
        assertEquals(999L, SnapshotClock.sinceSendMs(1999L, 1000L, 0L));
        assertEquals(1000L, SnapshotClock.sinceSendMs(2000L, 1000L, 0L));
        assertEquals(1000L, SnapshotClock.sinceSendMs(2000L, 1000L, -500L));
    }

    /** 毫秒加法饱和：极大值不能溢出成负数。 */
    @Test
    public void sinceSendSaturatesOnExtremeValues() {
        assertEquals(Long.MAX_VALUE, SnapshotClock.sinceSendMs(Long.MAX_VALUE, 0L, 10L));
        assertEquals(Long.MAX_VALUE, SnapshotClock.sinceSendMs(Long.MAX_VALUE, Long.MIN_VALUE, 0L));
        assertEquals(Long.MAX_VALUE, SnapshotClock.sinceSendMs(1L, 0L, Long.MAX_VALUE));
        assertEquals(Long.MAX_VALUE, SnapshotClock.sinceSendMs(10L, 0L, Long.MAX_VALUE - 10L));
        assertEquals(Long.MAX_VALUE - 1L, SnapshotClock.sinceSendMs(10L, 0L, Long.MAX_VALUE - 11L));
    }

    /** 准备期在毫秒刻度上的边界：差 1 毫秒不吞不吐，跨过锚点才走 1 毫秒。 */
    @Test
    public void startBoundaryAtMillisecondResolution() {
        long startDelay = 1700L;
        assertEquals(0L, SnapshotClock.elapsedMs(0L, 1699L, startDelay));
        assertEquals(1L, SnapshotClock.untilStartMs(startDelay, 1699L));
        assertEquals(0L, SnapshotClock.elapsedMs(0L, 1700L, startDelay));
        assertEquals(0L, SnapshotClock.untilStartMs(startDelay, 1700L));
        assertEquals(1L, SnapshotClock.elapsedMs(0L, 1701L, startDelay));
        assertEquals(0L, SnapshotClock.untilStartMs(startDelay, 1701L));
    }
}
