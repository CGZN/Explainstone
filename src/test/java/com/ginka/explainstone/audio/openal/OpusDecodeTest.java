package com.ginka.explainstone.audio.openal;

import com.ginka.explainstone.media.Codec;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;

import org.junit.Assume;
import org.junit.Test;

import com.ginka.explainstone.audio.PcmPlaybackScale;
import com.ginka.explainstone.audio.PcmSoftClip;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.audio.TruePeakSource;
import com.ginka.explainstone.audio.PeakScanner;
import com.ginka.explainstone.audio.TrackAnalysis;
import com.ginka.explainstone.testutil.TestAudioSamples;
import com.ginka.explainstone.audio.jcraft.jogg.Packet;
import com.ginka.explainstone.audio.jcraft.jogg.Page;
import com.ginka.explainstone.audio.jcraft.jogg.StreamState;
import com.ginka.explainstone.audio.jcraft.jogg.SyncState;

import org.concentus.OpusDecoder;

/**
 * 用**真实 Opus 文件**验证解码链。默认样本是仓库内置的 6.5 秒 Opus 夹具
 * （{@link TestAudioSamples#opus()}，5.8 KB 的自生成正弦波，见该类注释的 ffmpeg 命令），
 * 所以**默认套件不再跳过**这组用例。
 *
 * <p>想验证某个外部文件时仍可指定（{@code EXPLAINSTONE_TEST_OPUS_MS} 是 ffprobe 的毫秒基准，
 * 不设则按内置夹具的 6506ms；外部文件不配基准时只跳过"外部时长对拍"那一条）：
 * <pre>
 *   EXPLAINSTONE_TEST_OPUS="C:/Temp/opus-stereo.ogg" \
 *   EXPLAINSTONE_TEST_OPUS_MS=60006 \
 *     gradle test --tests "com.ginka.explainstone.audio.openal.OpusDecodeTest" --offline
 * </pre>
 *
 * <p>核心那条是 {@link #decodedBytesMatchGranule()}：它同时钉住 **pre_skip 丢弃**与
 * **末页 granule 裁尾**两个算术——两者任一做错，字节数就对不上 granule，而这是唯一能在
 * 没有耳朵的情况下判定的方式。{@code _MS} 是可选的外部基准（ffprobe 的时长），设了就比。
 */
public class OpusDecodeTest {

    private static final String ENV = "EXPLAINSTONE_TEST_OPUS";
    private static final String ENV_MS = "EXPLAINSTONE_TEST_OPUS_MS";

    private File sample() {
        return TestAudioSamples.opus();
    }

    @Test
    public void recognizesOpusContainer() throws Exception {
        File file = sample();
        OggFile ogg = OggFile.open(file);
        assertEquals(Codec.OPUS, ogg.codec());
        assertEquals("Opus 的解码输出恒为 48k", 48000, ogg.sampleRate());
        assertTrue("声道数应在 1..2", ogg.channels() == 1 || ogg.channels() == 2);
    }

    @Test
    public void decodedBytesMatchGranule() throws Exception {
        File file = sample();
        OggFile ogg = OggFile.open(file);
        PcmSource source = ogg.newStream();
        try {
            assertTrue("应当是 Opus 解码流", source instanceof OpusPcmSource);
            long totalSamples = ((OpusPcmSource) source).totalSamples();
            assertTrue("末页 granule 应当可用", totalSamples > 0L);

            long bytes = drain(source);
            int frameBytes = source.channels() * 2;
            assertEquals("字节数应等于 (granule - pre_skip) × 帧宽：多出来是尾没裁，少了是 pre_skip 丢过头",
                totalSamples * frameBytes, bytes);
        } finally {
            source.close();
        }
    }

    @Test
    public void outputMatchesIndependentDecodeFloatAndSoftClip() throws Exception {
        File file = sample();
        PcmSource source = OggFile.open(file).newStream();
        try {
            assertTrue("应当是 Opus 解码流", source instanceof OpusPcmSource);
            OpusPcmSource opus = (OpusPcmSource) source;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[16 * 1024];
            while (true) {
                int read = source.read(buffer);
                if (read < 0) {
                    break;
                }
                md.update(buffer, 0, read);
            }
            byte[] actual = md.digest();
            assertTrue("OpusPcmSource 应实现 TruePeakSource", opus instanceof TruePeakSource);
            assertTrue("OpusPcmSource 应实现 PcmPlaybackScale", opus instanceof PcmPlaybackScale);
            assertEquals("Opus 固定余量为 4", 4.0F, ((PcmPlaybackScale) opus).playbackScale(), 0.0F);
            float actualTruePeak = ((TruePeakSource) opus).truePeak();
            ExpectedOutput expected = expectedOutput(file, opus.channels(), opus.preSkip(),
                opus.totalSamples());
            assertArrayEquals("输出应等于独立 decodeFloat + 固定余量 + PcmSoftClip 的结果", expected.digest, actual);
            assertEquals("truePeak 应等于独立解码的量化前浮点峰值", expected.truePeak,
                actualTruePeak, 1.0e-6f);
        } finally {
            source.close();
        }
    }

    @Test
    public void durationMatchesExternalReference() throws Exception {
        File file = sample();
        String expected = System.getenv(ENV_MS);
        long expectedMs;
        if (expected != null && !expected.isEmpty()) {
            expectedMs = Long.parseLong(expected.trim());
        } else if (!TestAudioSamples.isExternal(ENV)) {
            // 内置夹具自己带确定时长（ffprobe 6.5065 秒 → 6506ms），默认套件照跑
            expectedMs = TestAudioSamples.BUNDLED_OPUS_MS;
        } else {
            Assume.assumeTrue("外部文件未配 " + ENV_MS + "，跳过外部时长对拍", false);
            return;
        }

        PcmSource source = OggFile.open(file).newStream();
        long actualMs;
        try {
            long bytes = drain(source);
            actualMs = bytes * 1000L / (2L * source.channels() * source.sampleRate());
        } finally {
            source.close();
        }
        assertEquals("时长应与 ffprobe 对得上（100ms 容差）", expectedMs, actualMs, 100L);
    }

    @Test
    public void peakScanMatchesStreamingDuration() throws Exception {
        File file = sample();
        PcmSource source = OggFile.open(file).newStream();
        long streamedMs;
        try {
            long bytes = drain(source);
            streamedMs = bytes * 1000L / (2L * source.channels() * source.sampleRate());
        } finally {
            source.close();
        }

        TrackAnalysis analysis = PeakScanner.scan(OggFile.open(file).newStream());
        assertEquals("两条路径应给出同样时长", streamedMs, analysis.durationMs, 120L);
        assertTrue("真实峰值应为有限正数（允许 >1）",
            analysis.peak > 0f && Float.isFinite(analysis.peak));
    }

    @Test
    public void producerYieldsChunksAfterSeek() throws Exception {
        File file = sample();
        ChunkProducer producer = new ChunkProducer(OggFile.open(file).newStream(), 5000L);
        try {
            byte[] chunk = null;
            long deadline = System.currentTimeMillis() + 20_000L;
            while (chunk == null && System.currentTimeMillis() < deadline) {
                chunk = producer.poll();
                if (chunk == null) {
                    Thread.sleep(10L);
                }
            }
            assertNotNull("seek 到 5 秒后仍应有数据（Opus 的 seek = 解码丢弃）", chunk);
            assertTrue("块长度不应为 0", chunk.length > 0);
        } finally {
            producer.close();
        }
    }

    /**
     * 独立对拍用的期望摘要：只用 jogg + Concentus decodeFloat + 固定余量（{@link OpusPcmSource#PLAYBACK_SCALE}）+ {@link PcmSoftClip}，
     * 按 pre-skip 与末页 granule 裁剪后算出 16 位小端输出的 SHA-256。
     */
    private static final class ExpectedOutput {
        final byte[] digest;
        final float truePeak;

        ExpectedOutput(byte[] digest, float truePeak) {
            this.digest = digest;
            this.truePeak = truePeak;
        }
    }

    private static ExpectedOutput expectedOutput(File file, int channels, int preSkip, long totalSamples)
            throws Exception {
        byte[] data = Files.readAllBytes(file.toPath());
        SyncState sync = new SyncState();
        StreamState stream = new StreamState();
        Page page = new Page();
        Packet packet = new Packet();
        sync.init();
        int offset = 0;
        boolean streamInited = false;
        boolean done = false;
        int headerPackets = 0;
        int preSkipRemaining = preSkip;
        long emittedFrames = 0L;
        float[] frame = null;
        OpusDecoder decoder = null;
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] out = new byte[8192];
        int outLength = 0;
        float truePeak = 0f;
        while (!done) {
            if (sync.pageout(page) == 1) {
                if (!streamInited) {
                    stream.init(page.serialno());
                    streamInited = true;
                }
                stream.pagein(page);
                while (!done) {
                    int result = stream.packetout(packet);
                    if (result == 0) {
                        break;
                    }
                    if (result < 0) {
                        continue;
                    }
                    if (headerPackets == 0) {
                        OpusHead head = OpusHead.parse(packet.packet_base, packet.packet, packet.bytes);
                        decoder = new OpusDecoder(OpusPcmSource.SAMPLE_RATE, head.channels());
                        frame = new float[OpusPcmSource.MAX_FRAME_SAMPLES * channels];
                        headerPackets = 1;
                        continue;
                    }
                    if (headerPackets == 1) {
                        headerPackets = 2;
                        continue;
                    }
                    if (packet.bytes <= 0) {
                        continue;
                    }
                    int samples = decoder.decodeFloat(packet.packet_base, packet.packet, packet.bytes,
                        frame, 0, OpusPcmSource.MAX_FRAME_SAMPLES, false);
                    if (samples <= 0) {
                        continue;
                    }
                    int startFrame = 0;
                    if (preSkipRemaining > 0) {
                        int drop = Math.min(preSkipRemaining, samples);
                        preSkipRemaining -= drop;
                        startFrame = drop;
                    }
                    int frames = samples - startFrame;
                    if (frames <= 0) {
                        continue;
                    }
                    if (totalSamples >= 0L) {
                        long left = totalSamples - emittedFrames;
                        if (left <= 0L) {
                            done = true;
                            break;
                        }
                        if (frames > left) {
                            frames = (int) left;
                        }
                    }
                    int sourceIndex = startFrame * channels;
                    for (int i = 0; i < frames * channels; i++) {
                        float raw = frame[sourceIndex + i];
                        float magnitude = Math.abs(raw);
                        if (magnitude > truePeak) {
                            truePeak = magnitude;
                        }
                        if (outLength == out.length) {
                            md.update(out, 0, outLength);
                            outLength = 0;
                        }
                        int pcm = PcmSoftClip.encode16(raw / OpusPcmSource.PLAYBACK_SCALE);
                        out[outLength++] = (byte) (pcm & 0xFF);
                        out[outLength++] = (byte) ((pcm >> 8) & 0xFF);
                    }
                    emittedFrames += frames;
                    if (totalSamples >= 0L && emittedFrames >= totalSamples) {
                        done = true;
                    }
                }
                if (done) {
                    break;
                }
                if (page.eos() != 0) {
                    break;
                }
                continue;
            }
            if (offset >= data.length) {
                break;
            }
            int index = sync.buffer(4096);
            int length = Math.min(4096, data.length - offset);
            System.arraycopy(data, offset, sync.data, index, length);
            offset += length;
            sync.wrote(length);
        }
        if (outLength > 0) {
            md.update(out, 0, outLength);
        }
        return new ExpectedOutput(md.digest(), truePeak);
    }

    private static long drain(PcmSource source) {
        byte[] buffer = new byte[16 * 1024];
        long bytes = 0L;
        while (true) {
            int read = source.read(buffer);
            if (read < 0) {
                return bytes;
            }
            bytes += read;
        }
    }
}
