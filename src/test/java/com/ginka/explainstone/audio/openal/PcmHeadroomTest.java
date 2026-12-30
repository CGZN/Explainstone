package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.ginka.explainstone.audio.PcmPlaybackScale;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.logic.GainBudget;

/**
 * 固定 PCM 余量（{@link PcmPlaybackScale}）与播放侧增益还原的口径。
 *
 * <p>V107 实测：素材真实峰值 3.011、GainBudget 给出 0.332，但旧的 5% 拐点软限幅在量化前就把
 * 过幅样本压成满幅平台，降低 AL 增益也救不回来。现在解码侧先除以 4 写 16 位 PCM（3 倍过幅仍线性），
 * 播放侧在 AL 增益上乘回 4，线性幅度 = 原始浮点 × GainBudget 增益。
 */
public class PcmHeadroomTest {

    private static int pcmOf(float raw) {
        byte[] out = new byte[2];
        OpusPcmSource.writeRawSample16(out, 0, raw);
        return (short) (((out[1] & 0xFF) << 8) | (out[0] & 0xFF));
    }

    @Test
    public void fixedHeadroomKeepsOverRangeLinearAndUnsaturated() {
        assertEquals("共享余量常量为 4", 4.0F, PcmPlaybackScale.HEADROOM_SCALE, 0.0F);
        assertEquals("Opus 固定余量引用共享常量", PcmPlaybackScale.HEADROOM_SCALE, OpusPcmSource.PLAYBACK_SCALE, 0.0F);
        assertEquals("Vorbis 固定余量引用共享常量", PcmPlaybackScale.HEADROOM_SCALE, VorbisPcmSource.PLAYBACK_SCALE, 0.0F);
        assertEquals("原始 1.0 经 4 倍余量落到 0.25 满幅", 8192, pcmOf(1.0F));
        assertEquals("原始 2.0 落到 0.5 满幅", 16384, pcmOf(2.0F));
        int peak = pcmOf(3.0113587F);
        assertEquals("V107 真实峰值 3.011 应是 24669，而不是满幅", 24669, peak);
        int edge = pcmOf(3.8F);
        assertTrue("3.8 仍在软拐点之前，低于满幅", edge < 32767);

        int previous = Integer.MIN_VALUE;
        for (int i = 100; i <= 380; i++) {
            int pcm = pcmOf(i * 0.01F);
            assertTrue("1.0..3.8 区间不得出现满幅平台", pcm > -32767 && pcm < 32767);
            assertTrue("1.0..3.8 区间应逐点严格递增（无削平）", pcm > previous);
            previous = pcm;
        }
    }

    @Test
    public void softClipStillBoundsExtremeOverRange() {
        int inside = pcmOf(3.8F);
        int extreme = pcmOf(8.0F);
        assertTrue("超过余量上限仍被软限幅压住，不超过满幅", extreme > inside && extreme <= 32767);
        int negative = pcmOf(-8.0F);
        assertTrue("负向同样有界", negative < -inside && negative >= -32768);
    }

    @Test
    public void headroomAndGainBudgetRestoreUnityPeakWithoutFlatTop() {
        float truePeak = 3.0113587F;
        float[] gains = GainBudget.gains(new double[] {1.0D}, new float[] {truePeak}, 1.0F, 1.0F);
        float gain = gains[0];
        assertTrue("truePeak * gain 不超过 1.0", (double) gain * truePeak <= 1.0D);

        int pcm = pcmOf(truePeak);
        assertTrue("PCM 量化后不触顶", pcm < 32767);
        double alGain = OpenAlTrack.scaledAlGain(gain, OpusPcmSource.PLAYBACK_SCALE);
        assertEquals("AL 增益还原 4 倍余量", gain * 4.0F, (float) alGain, 0.0F);
        double restored = (pcm / 32768.0D) * alGain;
        assertEquals("还原后的峰值约等于 1.0（量化误差内）", 1.0D, restored, 1.0e-4D);
        assertTrue("还原后不得超过 1.0（线性、不削平）", restored <= 1.0D + 1.0e-4D);
    }

    @Test
    public void vorbisAndOpusQuantizeIdenticallyForSameRawSamples() {
        float[] samples = {0f, 0.5f, 1.0f, 2.0f, 3.0113587f, 3.8f, 8.0f, -0.5f, -8.0f};
        for (float raw : samples) {
            byte[] opus = new byte[2];
            byte[] vorbis = new byte[2];
            OpusPcmSource.writeRawSample16(opus, 0, raw);
            VorbisPcmSource.writeRawSample16(vorbis, 0, raw);
            assertEquals("Vorbis 与 Opus 对同一原始样本应得到相同 16 位 PCM（raw=" + raw + "）",
                (short) (((opus[1] & 0xFF) << 8) | (opus[0] & 0xFF)),
                (short) (((vorbis[1] & 0xFF) << 8) | (vorbis[0] & 0xFF)));
        }
    }

    @Test
    public void playbackScaleFallbackAndSanitization() {
        PcmSource plain = new PlainSource();
        assertEquals("未实现接口按 1.0", 1.0F, OpenAlTrack.playbackScaleOf(plain), 0.0F);
        assertEquals("实现接口取声明值", 4.0F,
            OpenAlTrack.playbackScaleOf(new ScaledSource(4.0F)), 0.0F);
        assertEquals("NaN 按 1.0 兜底", 1.0F,
            OpenAlTrack.playbackScaleOf(new ScaledSource(Float.NaN)), 0.0F);
        assertEquals("小于 1 的缩放按 1.0 兜底", 1.0F,
            OpenAlTrack.playbackScaleOf(new ScaledSource(0.5F)), 0.0F);
    }

    @Test
    public void scaledAlGainPreservesLogicalZeroAndCap() {
        assertEquals(0.0F, OpenAlTrack.scaledAlGain(0.0F, 4.0F), 0.0F);
        assertEquals(4.0F, OpenAlTrack.scaledAlGain(1.0F, 4.0F), 0.0F);
        assertEquals("逻辑上限 8 乘余量 4 得 AL 32", 32.0F, OpenAlTrack.scaledAlGain(8.0F, 4.0F), 0.0F);
    }

    /** 未实现 PcmPlaybackScale 的最小解码源。 */
    private static class PlainSource implements PcmSource {
        @Override
        public int channels() {
            return 1;
        }

        @Override
        public int sampleRate() {
            return 48000;
        }

        @Override
        public int read(byte[] out) {
            return -1;
        }

        @Override
        public void close() {
        }
    }

    /** 实现 PcmPlaybackScale 的最小解码源，用来验证缩放解析与兜底。 */
    private static final class ScaledSource extends PlainSource implements PcmPlaybackScale {
        private final float scale;

        ScaledSource(float scale) {
            this.scale = scale;
        }

        @Override
        public float playbackScale() {
            return scale;
        }
    }
}
