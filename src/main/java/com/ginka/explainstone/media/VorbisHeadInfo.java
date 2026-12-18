package com.ginka.explainstone.media;

/**
 * Vorbis 标识头（Vorbis I specification §4.2.2 identification header）的**共用校验口径**。
 *
 * <p>投放口/上传探针（{@link OggCodec}）、服务端时长解析（{@link OggDuration}）与客户端解码入口
 * （{@code audio.openal.OggFile}）都从这里取结论：完整的 30 字节标识头才允许认成 Vorbis，
 * 与 Opus 的 {@link OpusHeadInfo} 同一口径。截断头、版本不是 0、声道或采样率不大于 0、
 * 块大小指数越界、framing 位不是 1 都判不成立。
 *
 * <p>纯字节解析，不引用 Minecraft 与解码库。
 */
public final class VorbisHeadInfo {

    /** 标识头固定 30 字节：type(1) + "vorbis"(6) + version(4) + channels(1) + rate(4) + bitrates(12) + blocksize(1) + framing(1)。 */
    public static final int MIN_BYTES = 30;

    /** 校验结论；除 {@link #OK} 外都不允许登记为 Vorbis。 */
    public enum Problem {
        OK,
        /** 数据为空、偏移非法或短于 {@link #MIN_BYTES}。 */
        TOO_SHORT,
        /** 首字节不是 0x01 或后面不是 {@code vorbis}。 */
        NOT_VORBIS,
        /** 版本号不是 0：本版只认 Vorbis I 的标识头版本 0。 */
        VERSION_TOO_NEW,
        /** 声道数为 0（头本身不成立）。 */
        ZERO_CHANNELS,
        /** 采样率为 0 或负数（头本身不成立）。 */
        BAD_SAMPLE_RATE,
        /** 块大小指数不在 6..13 或 blocksize_0 大于 blocksize_1。 */
        BAD_BLOCKSIZE,
        /** framing 位不是 1（标识头不成立）。 */
        BAD_FRAMING
    }

    private static final byte[] MAGIC = {'v', 'o', 'r', 'b', 'i', 's'};

    private final Problem problem;
    private final int channels;
    private final int sampleRate;
    private final int blockSize0;
    private final int blockSize1;

    private VorbisHeadInfo(Problem problem, int channels, int sampleRate, int blockSize0, int blockSize1) {
        this.problem = problem;
        this.channels = channels;
        this.sampleRate = sampleRate;
        this.blockSize0 = blockSize0;
        this.blockSize1 = blockSize1;
    }

    /**
     * 解析并校验一个 Vorbis 标识头。
     *
     * @param data   缓冲区
     * @param offset 标识头起始位置
     * @param length 标识头（包）长度；按 {@link #MIN_BYTES} 校验
     */
    public static VorbisHeadInfo parse(byte[] data, int offset, int length) {
        if (data == null || offset < 0 || length < MIN_BYTES || offset + length > data.length) {
            return new VorbisHeadInfo(Problem.TOO_SHORT, 0, 0, 0, 0);
        }
        if (data[offset] != 1) {
            return new VorbisHeadInfo(Problem.NOT_VORBIS, 0, 0, 0, 0);
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (data[offset + 1 + i] != MAGIC[i]) {
                return new VorbisHeadInfo(Problem.NOT_VORBIS, 0, 0, 0, 0);
            }
        }
        int version = readIntLe(data, offset + 7);
        int channels = data[offset + 11] & 0xFF;
        int sampleRate = readIntLe(data, offset + 12);
        int sizes = data[offset + 28] & 0xFF;
        int blockSize0 = sizes & 0x0F;
        int blockSize1 = (sizes >>> 4) & 0x0F;
        if (version != 0) {
            return new VorbisHeadInfo(Problem.VERSION_TOO_NEW, channels, sampleRate, blockSize0, blockSize1);
        }
        if (channels <= 0) {
            return new VorbisHeadInfo(Problem.ZERO_CHANNELS, channels, sampleRate, blockSize0, blockSize1);
        }
        if (sampleRate <= 0) {
            return new VorbisHeadInfo(Problem.BAD_SAMPLE_RATE, channels, sampleRate, blockSize0, blockSize1);
        }
        if (blockSize0 < 6 || blockSize1 > 13 || blockSize0 > blockSize1) {
            return new VorbisHeadInfo(Problem.BAD_BLOCKSIZE, channels, sampleRate, blockSize0, blockSize1);
        }
        if ((data[offset + 29] & 0x01) != 1) {
            return new VorbisHeadInfo(Problem.BAD_FRAMING, channels, sampleRate, blockSize0, blockSize1);
        }
        return new VorbisHeadInfo(Problem.OK, channels, sampleRate, blockSize0, blockSize1);
    }

    private static int readIntLe(byte[] data, int offset) {
        return (data[offset] & 0xFF)
            | ((data[offset + 1] & 0xFF) << 8)
            | ((data[offset + 2] & 0xFF) << 16)
            | ((data[offset + 3] & 0xFF) << 24);
    }

    public boolean isValid() {
        return problem == Problem.OK;
    }

    public Problem problem() {
        return problem;
    }

    public int channels() {
        return channels;
    }

    public int sampleRate() {
        return sampleRate;
    }

    public int blockSize0() {
        return blockSize0;
    }

    public int blockSize1() {
        return blockSize1;
    }
}
