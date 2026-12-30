package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;

/**
 * G9-C6：曲目来源一旦有服务端快照就只认快照——名单还没到（currentTrack() == null）
 * 时返回 null 等名单，不退回可能被 NBT 整份重置的方块实体；只有完全没有快照时才用 TE 兜底。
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
            SpeakerPlayback.trackFrom(waiting, "stale.ogg"));
    }

    @Test
    public void snapshotTracksWinOverTile() {
        ClientSpeakerCache.Snapshot waiting = snapshot(1);
        ClientSpeakerCache.Snapshot ready =
            waiting.withTracks(Arrays.asList("first.ogg", "second.ogg"));
        assertEquals("second.ogg", SpeakerPlayback.trackFrom(ready, "stale.ogg"));
    }

    @Test
    public void withoutSnapshotFallsBackToTile() {
        assertEquals("stale.ogg", SpeakerPlayback.trackFrom(null, "stale.ogg"));
        assertNull(SpeakerPlayback.trackFrom(null, null));
    }
}
