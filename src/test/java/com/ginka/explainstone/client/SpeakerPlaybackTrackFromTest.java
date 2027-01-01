package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;

/**
 * G9-C6 / AUD-G-3：曲目来源只认服务端快照——没有快照、或名单还没到（currentTrack() == null）
 * 都返回 null 等快照 / 名单；客户端方块实体的 tracks 恒为空，不作兜底。
 */
public class SpeakerPlaybackTrackFromTest {

    private static ClientSpeakerCache.Snapshot snapshot(int current) {
        return new ClientSpeakerCache.Snapshot(PlaybackState.PLAYING, true, 0L, 5000L,
            current, 80, 32, PlayMode.SEQUENCE, Collections.<String>emptyList(),
            0L, 0L, 0L, 0L, "Steve");
    }

    @Test
    public void snapshotWithoutTracksWaitsInsteadOfFallingBackToTile() {
        ClientSpeakerCache.Snapshot waiting = snapshot(0);
        assertNull("快照已到但名单未到：不能退回方块实体的旧曲目",
            SpeakerPlayback.trackFrom(waiting));
    }

    @Test
    public void snapshotTracksWinOverTile() {
        ClientSpeakerCache.Snapshot waiting = snapshot(1);
        ClientSpeakerCache.Snapshot ready =
            waiting.withTracks(Arrays.asList("first.ogg", "second.ogg"));
        assertEquals("second.ogg", SpeakerPlayback.trackFrom(ready));
    }

    @Test
    public void withoutSnapshotReturnsNullInsteadOfTileFallback() {
        // AUD-G-3：客户端方块实体的 tracks 恒为空（getUpdateTag 去掉 Tracks），
        // 拿 TE 兜底永远拿不到曲目；没有快照就返回 null 等快照到达。
        assertNull(SpeakerPlayback.trackFrom(null));
    }
}
