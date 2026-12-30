package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 对账包年龄（毫秒）只用本设备往返时间估（不再拿客户端 world tick 减服务端 serverTick）：
 * 防两端 tick 偏移被限幅成 +20 tick（+1000ms），让首次对账把歌曲跳掉一段。
 */
public class SpeakerPlaybackSyncAgeTest {

    @Test
    public void sameInstantRoundTripHasNoAge() {
        assertEquals(0L, SpeakerPlayback.syncAgeMs(100L, 100L));
    }

    @Test
    public void halfRoundTripRoundsUpToWholeMillisecond() {
        assertEquals(1L, SpeakerPlayback.syncAgeMs(100L, 101L));
        assertEquals(1L, SpeakerPlayback.syncAgeMs(100L, 102L));
        assertEquals(2L, SpeakerPlayback.syncAgeMs(100L, 103L));
        assertEquals(2L, SpeakerPlayback.syncAgeMs(100L, 104L));
    }

    @Test
    public void halfOfLongerRoundTrip() {
        assertEquals(5L, SpeakerPlayback.syncAgeMs(100L, 110L));
        assertEquals(25L, SpeakerPlayback.syncAgeMs(100L, 150L));
    }

    @Test
    public void ageIsClampedToOneThousandMilliseconds() {
        assertEquals(1000L, SpeakerPlayback.syncAgeMs(0L, 2000L));
        assertEquals(1000L, SpeakerPlayback.syncAgeMs(0L, 1999L));
        assertEquals(999L, SpeakerPlayback.syncAgeMs(0L, 1998L));
        assertEquals(1000L, SpeakerPlayback.syncAgeMs(0L, 1_000_000L));
    }

    @Test
    public void backwardsClockIsTreatedAsZero() {
        assertEquals(0L, SpeakerPlayback.syncAgeMs(120L, 100L));
        assertEquals(0L, SpeakerPlayback.syncAgeMs(Long.MAX_VALUE, Long.MIN_VALUE));
    }

    @Test
    public void extremeRoundTripIsClamped() {
        assertEquals(1000L, SpeakerPlayback.syncAgeMs(0L, Long.MAX_VALUE));
    }
}
