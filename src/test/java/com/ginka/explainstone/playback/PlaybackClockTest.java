package com.ginka.explainstone.playback;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 单调时钟入口：只增不回退，且取自 {@link System#nanoTime()} 的毫秒刻度。
 */
public class PlaybackClockTest {

    /** 连续读取不得回退。 */
    @Test
    public void nowMsIsNonDecreasing() {
        long previous = PlaybackClock.nowMs();
        for (int i = 0; i < 1000; i++) {
            long current = PlaybackClock.nowMs();
            assertTrue("单调时钟回退了：" + previous + " -> " + current, current >= previous);
            previous = current;
        }
    }

    /** 读数落在调用前后两次 nanoTime 刻度的毫秒区间内。 */
    @Test
    public void nowMsTracksNanoTimeMillis() {
        long before = System.nanoTime() / 1_000_000L;
        long value = PlaybackClock.nowMs();
        long after = System.nanoTime() / 1_000_000L;
        assertTrue("时钟读数早于调用前：" + value + " < " + before, value >= before);
        assertTrue("时钟读数晚于调用后：" + value + " > " + after, value <= after);
    }

    /** 时间真的往前走时读数随之增加（不是常量也不是墙钟）。 */
    @Test
    public void nowMsAdvances() {
        long first = PlaybackClock.nowMs();
        long deadline = System.nanoTime() + 1_000_000_000L;
        while (System.nanoTime() < deadline && PlaybackClock.nowMs() <= first) {
            // 等毫秒刻度跳一格，最多等 1 秒
        }
        assertTrue("时钟读数没有前进", PlaybackClock.nowMs() > first);
    }
}
