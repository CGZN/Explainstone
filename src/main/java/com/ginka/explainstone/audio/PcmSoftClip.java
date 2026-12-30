package com.ginka.explainstone.audio;

/**
 * 量化前浮点软限幅 + 16 位小端量化（单样本纯函数，线程安全，可单测）。
 *
 * <p>曲线为 tanh 型软拐点：当 {@code |x| <= KNEE}（0.95）时原样通过；超过拐点后按
 * {@code sign(x) * (KNEE + (1 - KNEE) * tanh((|x| - KNEE) / (1 - KNEE)))} 平滑压向 ±1。
 * 它在拐点处连续且一阶导数连续（导数从 1 连续降到 0），全程单调、输出不超过满幅，
 * 因此既不会把正常响度整体压暗，也不会在满幅处产生硬削的阶跃。
 *
 * <p>拐点必须略低于 1.0：若同时要求 {@code |x| <= 1} 原样通过、连续、单调且输出不超过 1，
 * 那么 {@code |x| > 1} 只能恒等于 1，退化成硬削。
 *
 * <p>量化口径沿用 VLC 3.0.24 {@code format.c} 的 {@code Fl32toS16}：乘 32768 后四舍五入，
 * {@code +1.0 -> 32767}、{@code -1.0 -> -32768}，最后再加一层 16 位上下界钳位兜底，
 * 避免舍入到 32768 溢出。注意 {@link #encode16(double)} 先软限幅再量化，所以原始 ±1.0
 * 会先落到约 ±0.988（约 -0.10 dB），而不是满刻度。
 *
 * <p><b>过幅素材不要直接把它喂给量化</b>：{@code KNEE=0.95} 只留 5% 余量，3 倍过幅的样本会被压到
 * 几乎恒等于 ±1，量化后就是满幅平台。解码侧应先按 {@link PcmPlaybackScale} 的固定余量缩放，
 * 再在输出增益上乘回，让波形在 16 位链路里保持线性。
 */
public final class PcmSoftClip {

    /** 软拐点：|x| 不超过它时原样通过。 */
    public static final double KNEE = 0.95;

    private static final double PCM16_SCALE = 32768.0;
    private static final int PCM16_MAX = 32767;
    private static final int PCM16_MIN = -32768;

    private PcmSoftClip() {
    }

    /**
     * tanh 型软限幅：偶对称、连续、单调，输出落在 [-1, 1]。
     *
     * <p>NaN 原样返回（后续量化会落到 0），±Infinity 压到 ±1。
     */
    public static double softClip(double sample) {
        double magnitude = Math.abs(sample);
        if (magnitude <= KNEE) {
            return sample;
        }
        double headroom = 1.0 - KNEE;
        double limited = KNEE + headroom * Math.tanh((magnitude - KNEE) / headroom);
        return sample < 0.0 ? -limited : limited;
    }

    /**
     * 把已限幅到 [-1, 1] 的浮点样本量化成有符号 16 位整数。
     *
     * <p>边界：{@code +1.0 -> 32767}、{@code -1.0 -> -32768}；超出范围的输入仍按边界钳位，
     * 舍入到 32768 的结果也会被钳回 32767。NaN 落到 0。
     */
    public static int quantize16(double sample) {
        if (sample >= 1.0) {
            return PCM16_MAX;
        }
        if (sample < -1.0) {
            return PCM16_MIN;
        }
        long rounded = Math.round(sample * PCM16_SCALE);
        if (rounded > PCM16_MAX) {
            return PCM16_MAX;
        }
        if (rounded < PCM16_MIN) {
            return PCM16_MIN;
        }
        return (int) rounded;
    }

    /** 先做 {@link #softClip(double)} 再做 {@link #quantize16(double)}。 */
    public static int encode16(double sample) {
        return quantize16(softClip(sample));
    }

    /** 把单个浮点样本经软限幅与量化后写成 16 位小端字节（低字节在前）。 */
    public static void writeSample16(byte[] out, int offset, double sample) {
        int pcm = encode16(sample);
        out[offset] = (byte) (pcm & 0xFF);
        out[offset + 1] = (byte) ((pcm >> 8) & 0xFF);
    }
}
