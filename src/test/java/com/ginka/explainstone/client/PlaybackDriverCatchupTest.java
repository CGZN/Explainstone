package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;

import org.junit.Test;

import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.PcmSource;

import net.minecraft.util.math.BlockPos;

/**
 * G9-C1：对账追赶（{@code pendingSkipMs}）没丢完之前，这一 tick 只能继续丢弃，
 * 不能 {@code pump()} 把本应丢弃的块入队，也不能 {@code play()} 启动声源。
 */
public class PlaybackDriverCatchupTest {

    @Test
    public void pendingSkipRemainingReturnsBeforePumpAndPlay() throws Exception {
        File file = File.createTempFile("explainstone-catchup", ".ogg");
        try {
            SourceGroup group = new SourceGroup(new BlockPos(1, 64, 2), "skip.ogg");
            group.file = file;
            ScriptedTrack track = new ScriptedTrack();
            track.remaining = 200L;
            group.audio = track;
            group.pendingSkipMs = 500L;
            AudioBackend backend = new NopBackend();

            PlaybackDriver.drive(backend, group, 0.8f, false, 1000L);

            assertEquals("应先尝试解码丢弃", 1, track.skipCalls);
            assertEquals("还没丢完的余量要留着下一 tick 继续", 200L, group.pendingSkipMs);
            assertEquals("追赶期间不能 pump 入队", 0, track.pumpCalls);
            assertEquals("追赶期间不能 setGain / 启动声源", 0, track.setGainCalls);
            assertEquals("追赶期间不能 setPosition", 0, track.setPositionCalls);
            assertEquals("追赶期间不能 play", 0, track.playCalls);

            track.remaining = 0L;
            PlaybackDriver.drive(backend, group, 0.8f, false, 1050L);

            assertEquals("丢完余量归零", 0L, group.pendingSkipMs);
            assertEquals("丢完之后才 pump", 1, track.pumpCalls);
            assertEquals(1, track.setGainCalls);
            assertEquals(1, track.setPositionCalls);
            assertEquals("丢完之后才 play", 1, track.playCalls);
            assertEquals(0.8f, track.lastGain, 1.0E-6f);
        } finally {
            file.delete();
        }
    }

    @Test
    public void awaitingStartPreparesSourceButDoesNotPlayUntilAnchor() throws Exception {
        File file = File.createTempFile("explainstone-await", ".ogg");
        try {
            SourceGroup group = new SourceGroup(new BlockPos(1, 64, 2), "start.ogg");
            group.file = file;
            ScriptedTrack track = new ScriptedTrack();
            AudioBackend backend = new FixedBackend(track);

            PlaybackDriver.drive(backend, group, 0.8f, true, 1000L);

            assertEquals("准备期应提前打开并泵缓冲（open 内一次 + 本 tick 再泵）", 2, track.pumpCalls);
            assertEquals("准备期不能 play", 0, track.playCalls);
            assertEquals(0.8f, track.lastGain, 1.0E-6f);

            PlaybackDriver.drive(backend, group, 0.8f, false, 1050L);
            assertEquals("锚点到了才出声", 1, track.playCalls);
        } finally {
            file.delete();
        }
    }

    private static final class FixedBackend implements AudioBackend {
        private final AudioTrack track;

        FixedBackend(AudioTrack track) {
            this.track = track;
        }

        @Override
        public PcmSource openPcm(File file) throws IOException {
            throw new IOException("unused");
        }

        @Override
        public AudioTrack openTrack(File file, long startMs) throws IOException {
            return track;
        }
    }

    private static final class ScriptedTrack implements AudioTrack {
        long remaining;
        int skipCalls;
        int pumpCalls;
        int playCalls;
        int setGainCalls;
        int setPositionCalls;
        float lastGain;

        @Override
        public void pump() {
            pumpCalls++;
        }

        @Override
        public void play() {
            playCalls++;
        }

        @Override
        public void pause() {
        }

        @Override
        public void setGain(float gain) {
            setGainCalls++;
            lastGain = gain;
        }

        @Override
        public void setPosition(double x, double y, double z) {
            setPositionCalls++;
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
            skipCalls++;
            return remaining;
        }

        @Override
        public void close() {
        }
    }

    private static final class NopBackend implements AudioBackend {
        @Override
        public PcmSource openPcm(File file) throws IOException {
            throw new IOException("unused");
        }

        @Override
        public AudioTrack openTrack(File file, long startMs) throws IOException {
            throw new IOException("unused");
        }
    }
}
