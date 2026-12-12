package com.ginka.explainstone.playback;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 时间轴的不变量。核心那条：**暂停多久都不丢进度，续播回到同一位置**。
 *
 * <p>暂停若等于停止（不能 seek），"暂停后再播回到曲首"就只能是规则（决策 M）；换成可 seek 的
 * 解码层之后它变成必须守住的行为，用测试钉住，不靠验收时人肉听。
 */
public class PlaybackTimelineTest {

    /** 一个"已经有世界时间"的时刻，避免和"锚点 0 = 缺失"的哨兵混淆。 */
    private static final long T0 = 10000L;

    private static PlaybackTimeline playing(long nowTick, long durationMs) {
        PlaybackTimeline timeline = new PlaybackTimeline(PlaybackTimeline.NO_START_DELAY);
        timeline.setDurationMs(durationMs);
        timeline.play(nowTick, PlaybackTimeline.NO_START_DELAY);
        return timeline;
    }

    @Test
    public void stoppedHasNoProgress() {
        PlaybackTimeline timeline = new PlaybackTimeline(PlaybackTimeline.NO_START_DELAY);
        assertEquals(PlaybackState.STOPPED, timeline.state());
        assertEquals(0L, timeline.elapsedAt(T0));
        assertEquals(0L, timeline.elapsedAt(T0 + 1000L));
    }

    @Test
    public void playingAdvancesFiftyMillisPerTick() {
        PlaybackTimeline timeline = playing(T0, 0L);
        assertEquals(0L, timeline.elapsedAt(T0));
        assertEquals(500L, timeline.elapsedAt(T0 + 10L));
        assertEquals(30_000L, timeline.elapsedAt(T0 + 600L));
    }

    /** 暂停：进度冻结在暂停那一刻，之后过多久都不变。 */
    @Test
    public void pauseFreezesProgress() {
        PlaybackTimeline timeline = playing(T0, 0L);
        timeline.pause(T0 + 120L); // 6 秒

        assertEquals(PlaybackState.PAUSED, timeline.state());
        assertEquals(6000L, timeline.elapsedAt(T0 + 120L));
        assertEquals(6000L, timeline.elapsedAt(T0 + 120L + 20_000L));
    }

    /** 续播：从暂停点继续，**不是**从头。 */
    @Test
    public void resumeContinuesFromPausePosition() {
        PlaybackTimeline timeline = playing(T0, 0L);
        timeline.pause(T0 + 120L);       // 6.000s
        long resumeAt = T0 + 5000L;
        timeline.play(resumeAt, PlaybackTimeline.NO_START_DELAY);         // 过了 4 分钟才点播放

        assertEquals(6000L, timeline.elapsedAt(resumeAt));
        assertEquals(7000L, timeline.elapsedAt(resumeAt + 20L)); // 再放 1 秒
    }

    /** 已在播时再点播放：幂等，锚点不动（否则每次点都像"重置进度"）。 */
    @Test
    public void playWhilePlayingIsIdempotent() {
        PlaybackTimeline timeline = playing(T0, 0L);
        long elapsed = timeline.elapsedAt(T0 + 100L);
        timeline.play(T0 + 100L, PlaybackTimeline.NO_START_DELAY);
        assertEquals(elapsed, timeline.elapsedAt(T0 + 100L));
        assertEquals(T0, timeline.anchorTick());
    }

    /** 停止：进度归零，但**列表位置不动**（回第一首是服务端动作的事）。 */
    @Test
    public void stopResetsProgressButKeepsIndex() {
        PlaybackTimeline timeline = playing(T0, 0L);
        timeline.selectTrack(3, T0, PlaybackTimeline.NO_START_DELAY);
        timeline.play(T0, PlaybackTimeline.NO_START_DELAY);
        timeline.pause(T0 + 100L);
        timeline.stop();

        assertEquals(PlaybackState.STOPPED, timeline.state());
        assertEquals(0L, timeline.elapsedAt(T0 + 100L));
        assertEquals(3, timeline.currentIndex());
        assertEquals(PlaybackTimeline.NO_ANCHOR, timeline.anchorTick());
    }

    @Test
    public void selectTrackResetsProgressAndDuration() {
        PlaybackTimeline timeline = playing(T0, 200_000L);
        timeline.play(T0 + 500L, PlaybackTimeline.NO_START_DELAY);
        timeline.selectTrack(2, T0 + 600L, PlaybackTimeline.NO_START_DELAY);

        assertEquals(2, timeline.currentIndex());
        assertEquals(0L, timeline.elapsedAt(T0 + 600L));
        assertEquals(0L, timeline.durationMs());
    }

    @Test
    public void seekToWhilePlayingKeepsAdvancing() {
        PlaybackTimeline timeline = playing(T0, 200_000L);
        timeline.seekTo(83_000L, T0 + 400L);

        assertEquals(83_000L, timeline.elapsedAt(T0 + 400L));
        assertEquals(84_000L, timeline.elapsedAt(T0 + 420L));
    }

    @Test
    public void seekToWhilePausedStaysFrozen() {
        PlaybackTimeline timeline = playing(T0, 200_000L);
        timeline.pause(T0 + 100L);
        timeline.seekTo(45_000L, T0 + 200L);
        assertEquals(45_000L, timeline.elapsedAt(T0 + 900L));
    }

    /** 服务器时间回拨 / 客户端时钟被拽：返回 0，不出现负进度。 */
    @Test
    public void backwardClockClampsToZero() {
        PlaybackTimeline timeline = playing(T0, 0L);
        assertEquals(0L, timeline.elapsedAt(T0 - 500L));
    }

    /** 进度不能超过时长（进度条越界）。 */
    @Test
    public void elapsedNeverExceedsDuration() {
        PlaybackTimeline timeline = playing(T0, 10_000L);
        assertEquals(10_000L, timeline.elapsedAt(T0 + 1000L));
        assertTrue(timeline.isFinishedAt(T0 + 1000L));
    }

    @Test
    public void finishedOnlyWhenPlayingAndDurationKnown() {
        PlaybackTimeline unknown = playing(T0, 0L);
        assertFalse(unknown.isFinishedAt(T0 + 100_000L));

        PlaybackTimeline paused = playing(T0, 10_000L);
        paused.pause(T0 + 300L);
        assertFalse(paused.isFinishedAt(T0 + 100_000L));
    }

    @Test
    public void advanceMovesToNextTrackFromZero() {
        PlaybackTimeline timeline = playing(T0, 10_000L);
        assertTrue(timeline.advance(T0 + 300L, 3, false));
        assertEquals(1, timeline.currentIndex());
        assertEquals(0L, timeline.elapsedAt(T0 + 300L));
        assertEquals(0L, timeline.durationMs());
    }

    @Test
    public void advanceAtEndStops() {
        PlaybackTimeline timeline = playing(T0, 10_000L);
        timeline.selectTrack(2, T0, PlaybackTimeline.NO_START_DELAY);
        timeline.play(T0 + 10L, PlaybackTimeline.NO_START_DELAY);
        assertFalse(timeline.advance(T0 + 400L, 3, false));
        assertEquals(PlaybackState.STOPPED, timeline.state());
        assertEquals(2, timeline.currentIndex());
    }

    @Test
    public void repeatOneStaysOnSameTrack() {
        PlaybackTimeline timeline = playing(T0, 10_000L);
        timeline.selectTrack(1, T0, PlaybackTimeline.NO_START_DELAY);
        timeline.play(T0 + 10L, PlaybackTimeline.NO_START_DELAY);
        assertTrue(timeline.advance(T0 + 400L, 3, true));
        assertEquals(1, timeline.currentIndex());
        assertEquals(0L, timeline.elapsedAt(T0 + 400L));
    }

    @Test
    public void advanceOnStoppedDoesNothing() {
        PlaybackTimeline timeline = new PlaybackTimeline(PlaybackTimeline.NO_START_DELAY);
        assertFalse(timeline.advance(T0, 3, true));
        assertEquals(0, timeline.currentIndex());
    }

    /** 对账：状态一致时**不碰进度**（纠偏另算），状态不同才跟随。 */
    @Test
    public void followStateOnlyActsOnRealChanges() {
        PlaybackTimeline timeline = playing(T0, 200_000L);
        long before = timeline.elapsedAt(T0 + 200L);

        assertFalse(timeline.followState(PlaybackState.PLAYING, 999_999L, T0 + 200L));
        assertEquals(before, timeline.elapsedAt(T0 + 200L));

        assertTrue(timeline.followState(PlaybackState.PAUSED, 42_000L, T0 + 240L));
        assertEquals(PlaybackState.PAUSED, timeline.state());
        assertEquals(42_000L, timeline.elapsedAt(T0 + 5000L));
    }

    @Test
    public void followStateBackToPlayingUsesServerElapsed() {
        PlaybackTimeline timeline = playing(T0, 200_000L);
        timeline.followState(PlaybackState.PAUSED, 42_000L, T0 + 100L);
        timeline.followState(PlaybackState.PLAYING, 42_000L, T0 + 200L);

        assertEquals(42_000L, timeline.elapsedAt(T0 + 200L));
        assertEquals(43_000L, timeline.elapsedAt(T0 + 220L));
    }

    @Test
    public void snapshotCapturesMoment() {
        PlaybackTimeline timeline = playing(T0, 0L);
        timeline.selectTrack(1, T0, PlaybackTimeline.NO_START_DELAY);
        timeline.setDurationMs(200_000L); // 换歌后时长要重新拿到（selectTrack 会清成未知）
        PlaybackTimeline.Snapshot snapshot = timeline.snapshot(T0 + 20L);

        assertEquals(PlaybackState.PLAYING, snapshot.state);
        assertEquals(1, snapshot.currentIndex);
        assertEquals(1000L, snapshot.elapsedMs);
        assertEquals(200_000L, snapshot.durationMs);
    }

    /**
     * 恢复时进度超过已知时长 → 归零。
     *
     * <p>删掉一首再塞一首时，方块可能把上一首的进度带过来，新歌一开口就是 1:00。
     * 服务端在来源上作废进度（列表变更），这里再兜一次结果：**从结尾起播等于没声音**。
     */
    @Test
    public void restoreDropsProgressBeyondDuration() {
        PlaybackTimeline timeline = PlaybackTimeline.restore(
            PlaybackState.PLAYING, 0, 120_000L, T0, 60_000L);
        assertEquals(0L, timeline.baseElapsedMs());
    }

    /** 进度在时长之内则原样保留——这条不能误伤"正常续播"。 */
    @Test
    public void restoreKeepsProgressWithinDuration() {
        PlaybackTimeline timeline = PlaybackTimeline.restore(
            PlaybackState.PAUSED, 3, 42_000L, 0L, 240_000L);
        assertEquals(42_000L, timeline.baseElapsedMs());
        assertEquals(3, timeline.currentIndex());
        assertEquals(240_000L, timeline.durationMs());
    }

    /** 时长未知（0）时不猜：进度按原样保留，交给起播时的结尾保护区去处理。 */
    @Test
    public void restoreKeepsProgressWhenDurationUnknown() {
        PlaybackTimeline timeline = PlaybackTimeline.restore(
            PlaybackState.PLAYING, 0, 120_000L, T0, 0L);
        assertEquals(120_000L, timeline.baseElapsedMs());
    }

    /**
     * 决策 BI ②：起播留 1.7 秒准备时间（34 tick）。
     *
     * <p>延迟期内进度停在起点（界面不该画出负进度），锚点到了才按 50ms/tick 前进。
     * 没有这条，各客户端"收到快照就开始播"，解码慢的那台永远落后，服务端一判曲末就把它切掉。
     *
     * <p>断言按 {@link PlaybackTimeline#START_DELAY_TICKS} 推，不写死 20：这一档是调出来的
     * （1 秒 → 1.7 秒），写死数字的话每次调档都要改三处测试。
     */
    @Test
    public void startDelayHoldsProgressUntilAnchor() {
        int delay = PlaybackTimeline.START_DELAY_TICKS;
        PlaybackTimeline timeline = new PlaybackTimeline();
        timeline.play(T0);
        assertEquals(0L, timeline.elapsedAt(T0));
        assertEquals(0L, timeline.elapsedAt(T0 + delay - 1L));
        assertEquals(0L, timeline.elapsedAt(T0 + delay));
        assertEquals(500L, timeline.elapsedAt(T0 + delay + 10L));
    }

    /** 换歌同样要等：锚点是"新歌开始"的时刻，不是"服务端决定换歌"的时刻。 */
    @Test
    public void advanceAlsoWaitsForAnchor() {
        int delay = PlaybackTimeline.START_DELAY_TICKS;
        PlaybackTimeline timeline = new PlaybackTimeline();
        timeline.setDurationMs(1000L);
        timeline.play(T0);
        assertTrue(timeline.advance(T0 + 21L, 3, false));
        assertEquals(1, timeline.currentIndex());
        // 锚点 = T0 + 21 + delay
        assertEquals(0L, timeline.elapsedAt(T0 + 21L + delay - 1L));
        assertEquals(500L, timeline.elapsedAt(T0 + 21L + delay + 10L));
    }

    /** 延迟期内暂停：进度仍是 0，续播要重新等满一档准备期，而不是"暂停一下就跳过准备期"。 */
    @Test
    public void pauseDuringStartDelayKeepsZero() {
        int delay = PlaybackTimeline.START_DELAY_TICKS;
        PlaybackTimeline timeline = new PlaybackTimeline();
        timeline.play(T0);
        timeline.pause(T0 + 5L);
        assertEquals(PlaybackState.PAUSED, timeline.state());
        assertEquals(0L, timeline.elapsedAt(T0 + 100L));
        timeline.play(T0 + 200L);
        assertEquals(0L, timeline.elapsedAt(T0 + 200L + delay - 1L));
        assertEquals(500L, timeline.elapsedAt(T0 + 200L + delay + 10L));
    }

    /** 三态的 byte 值要稳定：NBT 与网络包都按 ordinal 走。 */
    @Test
    public void stateOrdinalsAreStable() {        assertEquals(PlaybackState.STOPPED, PlaybackState.byOrdinal(0));
        assertEquals(PlaybackState.PLAYING, PlaybackState.byOrdinal(1));
        assertEquals(PlaybackState.PAUSED, PlaybackState.byOrdinal(2));
        assertEquals(PlaybackState.STOPPED, PlaybackState.byOrdinal(7));
        assertEquals(PlaybackState.STOPPED, PlaybackState.byOrdinal(-1));
        assertTrue(PlaybackState.PLAYING.isAudible());
        assertFalse(PlaybackState.PAUSED.isAudible());
        assertTrue(PlaybackState.PAUSED.hasProgress());
        assertFalse(PlaybackState.STOPPED.hasProgress());
    }

    @Test
    public void playingWithoutAnchorDegradesToStopped() {
        // 手改 / 损坏的存档：State=PLAYING 但 Anchor=0。放行的话 elapsedAt 会拿
        // "当前世界时间 - 0" 算出一个必然超过时长的值，一进世界就判曲末换歌。
        PlaybackTimeline restored = PlaybackTimeline.restore(PlaybackState.PLAYING, 2, 5000L, 0L, 60000L);
        assertEquals(PlaybackState.STOPPED, restored.state());
        assertEquals(0L, restored.elapsedAt(123456L));
        assertFalse(restored.isFinishedAt(123456L));
    }
}
