package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.audio.AudioTrack;

import net.minecraft.util.math.BlockPos;

/**
 * Esc 恢复的多人口径：保留原有声源，把菜单停留的毫秒补进 {@code pendingSkipMs} 让驱动先追进度
 * 再出声；单人不补；还没打开完的组取消过期起播点；恢复时清掉旧的同步排期。
 */
public class SpeakerResumeTest {

    @Before
    public void setUp() {
        ClientSuspension.clear();
        syncMap("SYNC_NEXT_AT").clear();
        syncMap("SYNC_SENT_AT").clear();
        syncMap("SYNC_SEQ").clear();
    }

    @After
    public void tearDown() {
        ClientSuspension.clear();
        syncMap("SYNC_NEXT_AT").clear();
        syncMap("SYNC_SENT_AT").clear();
        syncMap("SYNC_SEQ").clear();
    }

    @Test
    public void resumeKeepsAudioSourceAndAddsMenuDurationAsSkip() throws Exception {
        BlockPos pos = new BlockPos(1, 64, 2);
        SourceGroup group = new SourceGroup(pos, "song.ogg");
        CountingTrack audio = new CountingTrack();
        group.audio = audio;
        group.pendingSkipMs = 300L;
        syncMap("SYNC_NEXT_AT").put(pos, Long.valueOf(900_000L));
        syncMap("SYNC_SENT_AT").put(pos, Long.valueOf(800_000L));
        syncMap("SYNC_SEQ").put(pos, Integer.valueOf(7));

        Map<BlockPos, SourceGroup> groups = new LinkedHashMap<BlockPos, SourceGroup>();
        groups.put(pos, group);
        SpeakerPlayback.resumeGroups(groups, Collections.singletonList(pos), 4500L);

        assertSame("恢复必须沿用原声源，不重建也不 dispose", audio, group.audio);
        assertEquals("恢复不能关闭声源", 0, audio.closeCalls);
        assertEquals("多人把菜单停留时长加到已有跳过量上", 4800L, group.pendingSkipMs);
        assertFalse("恢复后应清掉旧对账排期", syncMap("SYNC_NEXT_AT").containsKey(pos));
        assertFalse("恢复后应清掉旧对账回包序号", syncMap("SYNC_SEQ").containsKey(pos));
        assertFalse("恢复后应清掉旧对账发出时刻", syncMap("SYNC_SENT_AT").containsKey(pos));
    }

    @Test
    public void resumeInSingleplayerDoesNotSkip() {
        BlockPos pos = new BlockPos(3, 64, 4);
        SourceGroup group = new SourceGroup(pos, "song.ogg");
        CountingTrack audio = new CountingTrack();
        group.audio = audio;

        Map<BlockPos, SourceGroup> groups = new LinkedHashMap<BlockPos, SourceGroup>();
        groups.put(pos, group);
        SpeakerPlayback.resumeGroups(groups, Collections.singletonList(pos), 0L);

        assertSame(audio, group.audio);
        assertEquals("单人不补菜单时长（服务端时间轴跟着游戏暂停）", 0L, group.pendingSkipMs);
    }

    @Test
    public void resumeCancelsPendingOpenSoItReopensAtCurrentElapsed() {
        BlockPos pos = new BlockPos(5, 64, 6);
        SourceGroup group = new SourceGroup(pos, "song.ogg");
        PlaybackDriver.PendingOpen pending = new PlaybackDriver.PendingOpen();
        group.pendingOpen = pending;

        Map<BlockPos, SourceGroup> groups = new LinkedHashMap<BlockPos, SourceGroup>();
        groups.put(pos, group);
        SpeakerPlayback.resumeGroups(groups, Collections.singletonList(pos), 3000L);

        assertNull("过期的后台打开必须取消，下一 tick 按当前进度重开", group.pendingOpen);
        assertTrue("旧任务应标记取消", pending.cancelled);
        assertEquals("没有声源的组不走跳过追赶", 0L, group.pendingSkipMs);
    }

    @Test
    public void resumeIgnoresPositionsWithoutGroup() {
        BlockPos pos = new BlockPos(7, 64, 8);
        Map<BlockPos, SourceGroup> groups = new LinkedHashMap<BlockPos, SourceGroup>();
        SpeakerPlayback.resumeGroups(groups, Arrays.asList(pos), 5000L);
        assertTrue(groups.isEmpty());
    }

    @SuppressWarnings("unchecked")
    private static Map<BlockPos, Object> syncMap(String name) {
        try {
            Field stateField = SpeakerPlayback.class.getDeclaredField("STATE");
            stateField.setAccessible(true);
            Object state = stateField.get(null);
            Field field = state.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return (Map<BlockPos, Object>) field.get(state);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static final class CountingTrack implements AudioTrack {
        int closeCalls;

        @Override
        public void pump() {
        }

        @Override
        public void play() {
        }

        @Override
        public void pause() {
        }

        @Override
        public void setGain(float gain) {
        }

        @Override
        public void setPosition(double x, double y, double z) {
        }

        @Override
        public long positionMs() {
            return 1000L;
        }

        @Override
        public boolean isFinished() {
            return false;
        }

        @Override
        public long skipForward(long millis) {
            return 0L;
        }

        @Override
        public void close() {
            closeCalls++;
        }
    }
}
