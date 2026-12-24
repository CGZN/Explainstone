package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 对账包年龄只用本设备往返时间估（不再拿客户端 world tick 减服务端 serverTick）：
 * 防两端 tick 偏移被限幅成 +20 tick（+1000ms），让首次对账把歌曲跳掉一段。
 */
public class SpeakerPlaybackSyncAgeTest {

    @Test
    public void sameTickRoundTripHasNoAge() {
        assertEquals(0L, SpeakerPlayback.syncAgeTicks(100L, 100L));
    }

    @Test
    public void halfRoundTripRoundsUpToWholeTick() {
        assertEquals(1L, SpeakerPlayback.syncAgeTicks(100L, 101L));
        assertEquals(1L, SpeakerPlayback.syncAgeTicks(100L, 102L));
    }

    @Test
    public void halfOfLongerRoundTrip() {
        assertEquals(5L, SpeakerPlayback.syncAgeTicks(100L, 110L));
    }

    @Test
    public void ageIsClampedToTwentyTicks() {
        assertEquals(20L, SpeakerPlayback.syncAgeTicks(0L, 1000L));
    }

    @Test
    public void backwardsClockIsTreatedAsZero() {
        assertEquals(0L, SpeakerPlayback.syncAgeTicks(120L, 100L));
    }
}
