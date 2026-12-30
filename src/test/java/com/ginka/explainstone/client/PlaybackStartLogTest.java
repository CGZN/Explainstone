package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.audio.TrackAnalysis;
import com.ginka.explainstone.logic.GainBudget;
import com.ginka.explainstone.util.Log;

import net.minecraft.util.math.BlockPos;

/**
 * 批次 C：V107 需要的 `playback start` 日志行在首次实际播放时打一次，
 * 带 ASCII 字段 `name=` / `truePeak=` / `gain=`，且与 GainBudget 的乘积口径一致。
 */
public class PlaybackStartLogTest {

    private File file;
    private final List<String> lines = new ArrayList<String>();

    @Before
    public void setUp() throws Exception {
        file = File.createTempFile("explainstone-playback-log", ".ogg");
        lines.clear();
        Log.setSinkForTest(new Log.Sink() {
            @Override
            public void log(String level, String message, Throwable error) {
                lines.add(level + "|" + message);
            }
        });
    }

    @After
    public void tearDown() {
        Log.clearSinkForTest();
        if (file != null) {
            file.delete();
        }
    }

    @Test
    public void logsInfoLineOnceWithTruePeakAndGainWhenPlaybackStarts() throws Exception {
        float gain = GainBudget.gains(new double[] {1.0}, new float[] {3.048f}, 1f, 1f)[0];
        assertTrue("GainBudget 应让 truePeak * gain 不超过 1",
            (double) gain * 3.048f <= 1.0D);

        SourceGroup group = new SourceGroup(new BlockPos(1, 64, 2), "over.ogg");
        group.file = file;
        group.reported = true;
        FakeTrack track = new FakeTrack();
        AudioBackend backend = new FixedBackend(track);
        try {
            PlaybackDriver.drive(backend, group, gain, false, 1000L);
            assertEquals("分析未到位时不应打出 playback start", 0, countPlaybackStarts());

            group.analysis = TrackAnalysis.of(5000L, 3.048f);
            PlaybackDriver.drive(backend, group, gain, false, 1050L);
            String line = findInfoStartingWith("playback start ");
            assertEquals("playback start name=over.ogg truePeak=3.048 gain=" + gain, line);

            PlaybackDriver.drive(backend, group, gain * 0.5f, false, 1100L);
            assertEquals("同一声源只打一次 playback start", 1, countPlaybackStarts());
        } finally {
            group.dispose();
        }
    }

    private int countPlaybackStarts() {
        int count = 0;
        for (String raw : lines) {
            if (raw.startsWith("info|playback start ")) {
                count++;
            }
        }
        return count;
    }

    private String findInfoStartingWith(String prefix) {
        for (String raw : lines) {
            if (raw.startsWith("info|" + prefix)) {
                return raw.substring("info|".length());
            }
        }
        throw new AssertionError("缺少 info 日志行，前缀=" + prefix + "；实际=" + lines);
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

    private static final class FakeTrack implements AudioTrack {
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
