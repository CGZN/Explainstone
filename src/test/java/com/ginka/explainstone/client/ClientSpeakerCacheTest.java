package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;

/**
 * {@code ClientSpeakerCache.Snapshot} 的下标语义。
 *
 * <p>钉的是"快照先到、名单后到"这条**必然**路径：进世界 / 换维度时先收状态快照，再按版本号去拉名单，
 * 那一刻本地名单是空的。若把服务端给的 {@code current} 夹成 0 并就此记住，名单到齐后
 * {@code withTracks} 用这个 0 重算，就永远得到第 1 首——玩家听到的不是大家在听的那首，
 * 而 5 秒对账只校位置、不校曲目，纠正不了。
 */
public class ClientSpeakerCacheTest {

    private static ClientSpeakerCache.Snapshot snapshot(int current, List<String> tracks) {
        return new ClientSpeakerCache.Snapshot(PlaybackState.PLAYING, true, 1000L, 600000L,
            current, 100, 32, PlayMode.SEQUENCE, tracks, 10L, 10L, 0L, "");
    }

    @Test
    public void lateTracksKeepTheServedIndex() {
        ClientSpeakerCache.Snapshot early = snapshot(2, Collections.<String>emptyList());
        assertEquals("名单还没到时先按第 1 首显示", 0, early.current);
        assertNull(early.currentTrack());

        ClientSpeakerCache.Snapshot full =
            early.withTracks(Arrays.asList("a.ogg", "b.ogg", "c.ogg"));
        assertEquals("名单到齐后必须回到第 3 首，而不是第 1 首", 2, full.current);
        assertEquals("c.ogg", full.currentTrack());
    }

    @Test
    public void shrinkingListStillClamps() {
        ClientSpeakerCache.Snapshot early = snapshot(4,
            Arrays.asList("a.ogg", "b.ogg", "c.ogg", "d.ogg", "e.ogg"));
        ClientSpeakerCache.Snapshot shrunk = early.withTracks(Arrays.asList("a.ogg", "b.ogg"));
        assertEquals(1, shrunk.current);
        assertEquals("b.ogg", shrunk.currentTrack());
    }

    @Test
    public void emptyTracksResetToZero() {
        ClientSpeakerCache.Snapshot early = snapshot(3, Arrays.asList("a.ogg", "b.ogg"));
        ClientSpeakerCache.Snapshot emptied = early.withTracks(Collections.<String>emptyList());
        assertEquals(0, emptied.current);
        assertNull(emptied.currentTrack());
    }
}
