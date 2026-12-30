package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.audio.AudioTrack;

import net.minecraft.util.math.BlockPos;

/**
 * Esc 挂起的集合口径：已建声源的组要暂停并记进 {@link ClientSuspension}；
 * 还在后台打开中（没有声源、但有 {@code pendingOpen}）的组同样要记——恢复时要为它补发状态请求并取消过期打开。
 */
public class SpeakerSuspendTest {

    @Before
    public void setUp() {
        ClientSuspension.clear();
    }

    @After
    public void tearDown() {
        ClientSuspension.clear();
    }

    @Test
    public void suspendGroupsCoversPlayingAndPendingOpenButNotIdleGroups() {
        BlockPos playingPos = new BlockPos(1, 64, 2);
        BlockPos pendingPos = new BlockPos(3, 64, 4);
        BlockPos idlePos = new BlockPos(5, 64, 6);

        SourceGroup playing = new SourceGroup(playingPos, "playing.ogg");
        CountingTrack playingTrack = new CountingTrack();
        playing.audio = playingTrack;

        SourceGroup pending = new SourceGroup(pendingPos, "pending.ogg");
        pending.pendingOpen = new PlaybackDriver.PendingOpen();

        SourceGroup idle = new SourceGroup(idlePos, "idle.ogg");

        Map<BlockPos, SourceGroup> groups = new LinkedHashMap<BlockPos, SourceGroup>();
        groups.put(playingPos, playing);
        groups.put(pendingPos, pending);
        groups.put(idlePos, idle);

        SpeakerPlayback.suspendGroups(groups);

        assertEquals("已有声源的组暂停一次", 1, playingTrack.pauseCalls);
        assertTrue("在播组应记进挂起集合", ClientSuspension.isSuspended(playingPos));
        assertTrue("后台打开中的组也应记进挂起集合", ClientSuspension.isSuspended(pendingPos));
        assertFalse("没有声源也没有在途任务的组不应进挂起集合", ClientSuspension.isSuspended(idlePos));
        assertEquals(2, ClientSuspension.size());
    }

    private static final class CountingTrack implements AudioTrack {
        int pauseCalls;

        @Override
        public void pump() {
        }

        @Override
        public void play() {
        }

        @Override
        public void pause() {
            pauseCalls++;
        }

        @Override
        public void setGain(float gain) {
        }

        @Override
        public void setPosition(double x, double y, double z) {
        }

        @Override
        public long positionMs() {
            return 0L;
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
        }
    }
}
