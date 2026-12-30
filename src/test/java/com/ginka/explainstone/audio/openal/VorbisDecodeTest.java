package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;

import org.junit.Test;

import com.ginka.explainstone.audio.PcmPlaybackScale;
import com.ginka.explainstone.audio.PcmSoftClip;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.audio.PeakScanner;
import com.ginka.explainstone.audio.TrackAnalysis;
import com.ginka.explainstone.audio.TruePeakSource;
import com.ginka.explainstone.audio.jcraft.jogg.Packet;
import com.ginka.explainstone.audio.jcraft.jogg.Page;
import com.ginka.explainstone.audio.jcraft.jogg.StreamState;
import com.ginka.explainstone.audio.jcraft.jogg.SyncState;
import com.ginka.explainstone.audio.jcraft.jorbis.Block;
import com.ginka.explainstone.audio.jcraft.jorbis.Comment;
import com.ginka.explainstone.audio.jcraft.jorbis.DspState;
import com.ginka.explainstone.audio.jcraft.jorbis.Info;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggDuration;
import com.ginka.explainstone.testutil.TestAudioSamples;

/**
 * 过幅 Vorbis 解码链（批次 D）：固定余量 4 + {@link PcmSoftClip} + 量化前真峰值。
 *
 * <p>默认样本是仓库内置的过幅夹具 {@code sample-vorbis-over.ogg}（由 {@code sample-vorbis.ogg}
 * 经 ffmpeg {@code volume=27dB} 重编码生成，真峰值约 2.9，>1），环境变量
 * {@code EXPLAINSTONE_TEST_VORBIS_OVER} 可指向外部过幅文件。
 *
 * <p>核心用例 {@link #outputMatchesIndependentDecodeFloatAndSoftClip()} 用独立的重定位 JOrbis 0.0.17
 * 解码 + 同一固定余量 + {@link PcmSoftClip} 算 SHA-256 与真峰值，逐字节对拍 {@link VorbisPcmSource}，
 * 同时确认过幅素材在 16 位里没有满幅平台（{@code at32767 / at-32768 = 0}）。
 */
public class VorbisDecodeTest {

    @Test
    public void overRangeFixtureImplementsHeadroomAndTruePeak() throws Exception {
        File file = TestAudioSamples.vorbisOver();
        OggFile ogg = OggFile.open(file);
        assertEquals(Codec.VORBIS, ogg.codec());
        PcmSource source = ogg.newStream();
        try {
            assertTrue("应当是 Vorbis 解码流", source instanceof VorbisPcmSource);
            assertTrue("VorbisPcmSource 应实现 TruePeakSource", source instanceof TruePeakSource);
            assertTrue("VorbisPcmSource 应实现 PcmPlaybackScale", source instanceof PcmPlaybackScale);
            assertEquals("Vorbis 固定余量为 4", 4.0F, ((PcmPlaybackScale) source).playbackScale(), 0.0F);
            assertEquals("Vorbis 与 Opus 共用共享余量常量",
                PcmPlaybackScale.HEADROOM_SCALE, VorbisPcmSource.PLAYBACK_SCALE, 0.0F);
            assertEquals("共享余量常量为 4", 4.0F, PcmPlaybackScale.HEADROOM_SCALE, 0.0F);
            long bytes = drain(source);
            assertTrue("应当解出音频数据", bytes > 0L);
            int frameBytes = source.channels() * 2;
            assertEquals("字节数应是帧宽的整数倍", 0L, bytes % frameBytes);
            float truePeak = ((TruePeakSource) source).truePeak();
            assertTrue("过幅夹具的量化前真峰值应大于 1（实际 " + truePeak + "）", truePeak > 1.0F);
            assertTrue("过幅夹具真峰值应仍在 4 倍余量线性区内（<3.8，实际 " + truePeak + "）",
                truePeak < 3.8F);
        } finally {
            source.close();
        }
    }

    @Test
    public void outputMatchesIndependentDecodeFloatAndSoftClip() throws Exception {
        File file = TestAudioSamples.vorbisOver();
        PcmSource source = OggFile.open(file).newStream();
        try {
            assertTrue("应当是 Vorbis 解码流", source instanceof VorbisPcmSource);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[16 * 1024];
            byte[] paired = new byte[2];
            int maxAbs = 0;
            int at32767 = 0;
            int atMin = 0;
            while (true) {
                int read = source.read(buffer);
                if (read < 0) {
                    break;
                }
                md.update(buffer, 0, read);
                for (int i = 0; i + 1 < read; i += 2) {
                    paired[0] = buffer[i];
                    paired[1] = buffer[i + 1];
                    int value = (short) ((paired[0] & 0xFF) | (paired[1] << 8));
                    int abs = value < 0 ? -value : value;
                    if (abs > maxAbs) {
                        maxAbs = abs;
                    }
                    if (value == 32767) {
                        at32767++;
                    } else if (value == -32768) {
                        atMin++;
                    }
                }
            }
            byte[] actual = md.digest();
            float actualTruePeak = ((TruePeakSource) source).truePeak();
            ExpectedOutput expected = expectedOutput(file);
            assertArrayEquals("输出应等于独立 JOrbis 0.0.17 解码 + 固定余量 + PcmSoftClip 的结果",
                expected.digest, actual);
            assertEquals("truePeak 应等于独立解码的量化前浮点峰值", expected.truePeak,
                actualTruePeak, 1.0e-6f);
            assertEquals("最大绝对 PCM 值应与独立解码一致", expected.maxAbs, maxAbs);
            assertEquals("过幅素材不应在 +32767 形成满幅平台", 0, at32767);
            assertEquals("过幅素材不应在 -32768 形成满幅平台", 0, atMin);
            assertTrue("满幅统计最大值应低于 32767（实际 " + maxAbs + "）", maxAbs < 32767);
        } finally {
            source.close();
        }
    }

    @Test
    public void headroomKeepsOverRangeLinearAndUnsaturated() {
        assertEquals("原始 1.0 经 4 倍余量落到 0.25 满幅", 8192, pcmOf(1.0F));
        assertEquals("原始 2.0 落到 0.5 满幅", 16384, pcmOf(2.0F));
        int previous = Integer.MIN_VALUE;
        for (int i = 100; i <= 380; i++) {
            int pcm = pcmOf(i * 0.01F);
            assertTrue("1.0..3.8 区间不得出现满幅平台", pcm > -32767 && pcm < 32767);
            assertTrue("1.0..3.8 区间应逐点严格递增（无削平）", pcm > previous);
            previous = pcm;
        }
        int inside = pcmOf(3.8F);
        int extreme = pcmOf(8.0F);
        assertTrue("超过余量线性区仍被软限幅压住，不超过满幅", extreme > inside && extreme <= 32767);
        int negative = pcmOf(-8.0F);
        assertTrue("负向同样有界", negative < -inside && negative >= -32768);
    }

    @Test
    public void peakScanReportsVorbisTruePeakAndMatchesStreaming() throws Exception {
        File file = TestAudioSamples.vorbisOver();
        float streamedPeak;
        long streamedMs;
        PcmSource source = OggFile.open(file).newStream();
        try {
            assertTrue(source instanceof TruePeakSource);
            byte[] buffer = new byte[16 * 1024];
            long bytes = 0L;
            while (true) {
                int read = source.read(buffer);
                if (read < 0) {
                    break;
                }
                bytes += read;
            }
            streamedPeak = ((TruePeakSource) source).truePeak();
            streamedMs = bytes * 1000L / (2L * source.channels() * source.sampleRate());
            assertTrue("过幅夹具的真实峰值应大于 1.0", streamedPeak > 1.0F);
        } finally {
            source.close();
        }
        TrackAnalysis analysis = PeakScanner.scan(OggFile.open(file).newStream());
        assertEquals("PeakScanner 应取 Vorbis 量化前真峰值", streamedPeak, analysis.peak, 1.0e-6f);
        assertEquals("两条路径应给出同样时长", streamedMs, analysis.durationMs, 120L);
    }

    @Test
    public void durationMatchesHeaderAndBundledReference() throws Exception {
        File file = TestAudioSamples.vorbisOver();
        long headerMs = OggDuration.durationMsOf(file);
        PcmSource source = OggFile.open(file).newStream();
        long decodedMs;
        try {
            long bytes = drain(source);
            decodedMs = bytes * 1000L / (2L * source.channels() * source.sampleRate());
        } finally {
            source.close();
        }
        assertEquals("页头时长应与真实解码时长一致（100ms 容差）", decodedMs, headerMs, 100L);
        if (!TestAudioSamples.isExternal(TestAudioSamples.ENV_VORBIS_OVER)) {
            assertEquals("过幅夹具时长应等于源夹具的 6.5 秒", TestAudioSamples.BUNDLED_VORBIS_OVER_MS,
                decodedMs, 100L);
        }
    }

    private static int pcmOf(float raw) {
        byte[] out = new byte[2];
        VorbisPcmSource.writeRawSample16(out, 0, raw);
        return (short) (((out[1] & 0xFF) << 8) | (out[0] & 0xFF));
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

    private static final class ExpectedOutput {
        final byte[] digest;
        final float truePeak;
        final int maxAbs;

        ExpectedOutput(byte[] digest, float truePeak, int maxAbs) {
            this.digest = digest;
            this.truePeak = truePeak;
            this.maxAbs = maxAbs;
        }
    }

    /**
     * 独立对拍用的期望摘要：只用重定位后的 JOrbis 0.0.17 + 固定余量（{@link VorbisPcmSource#PLAYBACK_SCALE}）
     * + {@link PcmSoftClip}，按与 {@link VorbisPcmSource} 相同的头部消费与逐包合成顺序算出
     * 16 位小端输出的 SHA-256、量化前浮点峰值与最大绝对 PCM 值。
     */
    private static ExpectedOutput expectedOutput(File file) throws Exception {
        byte[] data = Files.readAllBytes(file.toPath());
        SyncState sync = new SyncState();
        StreamState stream = new StreamState();
        Page page = new Page();
        Packet packet = new Packet();
        Info info = new Info();
        Comment comment = new Comment();
        sync.init();
        int offset = 0;
        int headerPackets = 0;
        boolean streamInited = false;
        while (headerPackets < 3) {
            if (sync.pageout(page) == 1) {
                if (!streamInited) {
                    stream.init(page.serialno());
                    streamInited = true;
                }
                stream.pagein(page);
                while (headerPackets < 3) {
                    if (stream.packetout(packet) == 0) {
                        break;
                    }
                    if (info.synthesis_headerin(comment, packet) < 0) {
                        throw new AssertionError("独立解码遇到不合法的 Vorbis 头部包");
                    }
                    headerPackets++;
                }
            } else {
                if (offset >= data.length) {
                    throw new AssertionError("独立解码头部包不足 3 个");
                }
                int index = sync.buffer(4096);
                int length = Math.min(4096, data.length - offset);
                System.arraycopy(data, offset, sync.data, index, length);
                offset += length;
                sync.wrote(length);
            }
        }
        DspState dsp = new DspState();
        Block block = new Block(dsp);
        dsp.synthesis_init(info);
        block.init(dsp);
        int channels = info.channels;
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] chunk = new byte[8192];
        int chunkLength = 0;
        float truePeak = 0f;
        int maxAbs = 0;
        boolean eos = false;
        while (true) {
            int result = stream.packetout(packet);
            if (result == 0) {
                if (sync.pageout(page) == 1) {
                    if (!streamInited) {
                        stream.init(page.serialno());
                        streamInited = true;
                    }
                    if (page.eos() != 0) {
                        eos = true;
                    }
                    stream.pagein(page);
                    continue;
                }
                if (eos || offset >= data.length) {
                    break;
                }
                int index = sync.buffer(4096);
                int length = Math.min(4096, data.length - offset);
                System.arraycopy(data, offset, sync.data, index, length);
                offset += length;
                sync.wrote(length);
                continue;
            }
            if (result < 0) {
                continue;
            }
            if (block.synthesis(packet) != 0) {
                continue;
            }
            dsp.synthesis_blockin(block);
            float[][][] pcm = new float[1][][];
            int[] pcmIndex = new int[channels];
            int samples;
            while ((samples = dsp.synthesis_pcmout(pcm, pcmIndex)) > 0) {
                for (int i = 0; i < samples; i++) {
                    for (int channelIndex = 0; channelIndex < channels; channelIndex++) {
                        float sample = pcm[0][channelIndex][pcmIndex[channelIndex] + i];
                        float magnitude = Math.abs(sample);
                        if (magnitude > truePeak) {
                            truePeak = magnitude;
                        }
                        int value = PcmSoftClip.encode16((double) (sample / VorbisPcmSource.PLAYBACK_SCALE));
                        int abs = value < 0 ? -value : value;
                        if (abs > maxAbs) {
                            maxAbs = abs;
                        }
                        if (chunkLength == chunk.length) {
                            md.update(chunk, 0, chunkLength);
                            chunkLength = 0;
                        }
                        chunk[chunkLength++] = (byte) (value & 0xFF);
                        chunk[chunkLength++] = (byte) ((value >> 8) & 0xFF);
                    }
                }
                dsp.synthesis_read(samples);
            }
        }
        if (chunkLength > 0) {
            md.update(chunk, 0, chunkLength);
        }
        return new ExpectedOutput(md.digest(), truePeak, maxAbs);
    }
}
