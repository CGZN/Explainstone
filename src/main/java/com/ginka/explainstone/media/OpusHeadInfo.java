package com.ginka.explainstone.media;

/**
 * Opus 标识头（{@code OpusHead}，RFC 7845 §5.1）的**共用校验口径**。
 *
 * <p>为什么单独抽一份：投放口/上传探针（{@link OggCodec}）、服务端时长解析（{@link OggDuration}）
 * 与客户端解码器（{@code audio.openal.OpusHead}）原来各写了一套判定——探针只比对 8 字节魔数、
 * 时长只要求长度 ≥12、解码器才检查长度/版本/声道/family。结果是 6 声道 Opus 或 12–18 字节截断头
 * 会被登记成可播并算出时长，到了解码端才报 {@code UNSUPPORTED} / {@code CORRUPT}。
 * 现在三处都从这里取结论：认不出来的文件口径一致。
 *
 * <p>纯字节解析，不引用 Minecraft 与解码库。
 */
public final class OpusHeadInfo {

    /** 头里最少要有这么多字节（family = 0，后面不带映射表）。 */
    public static final int MIN_BYTES = 19;

    /** 校验结论；除 {@link #OK} 外都不允许登记为 Opus。 */
    public enum Problem {
        OK,
        /** 数据为空、偏移非法或短于 {@link #MIN_BYTES}。 */
        TOO_SHORT,
        /** 前 8 字节不是 {@code OpusHead}。 */
        NOT_OPUS,
        /** 版本号大于 15：本版不认识的将来格式。 */
        VERSION_TOO_NEW,
        /** 声道数为 0（头本身不成立）。 */
        ZERO_CHANNELS,
        /** mapping family 非 0（带映射表的多声道排布，本版不支持）。 */
        MULTICHANNEL_FAMILY,
        /** family 0 只允许 1–2 声道。 */
        TOO_MANY_CHANNELS
    }

    private static final byte[] MAGIC = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'};

    private final Problem problem;
    private final int version;
    private final int channels;
    private final int preSkip;
    private final long inputSampleRate;
    private final int mappingFamily;

    private OpusHeadInfo(Problem problem, int version, int channels, int preSkip,
                         long inputSampleRate, int mappingFamily) {
        this.problem = problem;
        this.version = version;
        this.channels = channels;
        this.preSkip = preSkip;
        this.inputSampleRate = inputSampleRate;
        this.mappingFamily = mappingFamily;
    }

    /**
     * 解析并校验一个 Opus 标识头。
     *
     * @param data   缓冲区
     * @param offset 标识头起始位置
     * @param length 标识头（包）长度；按 {@link #MIN_BYTES} 校验
     */
    public static OpusHeadInfo parse(byte[] data, int offset, int length) {
        if (data == null || offset < 0 || length < MIN_BYTES || offset + length > data.length) {
            return new OpusHeadInfo(Problem.TOO_SHORT, 0, 0, 0, 0L, 0);
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (data[offset + i] != MAGIC[i]) {
                return new OpusHeadInfo(Problem.NOT_OPUS, 0, 0, 0, 0L, 0);
            }
        }
        int version = data[offset + 8] & 0xFF;
        int channels = data[offset + 9] & 0xFF;
        int preSkip = (data[offset + 10] & 0xFF) | ((data[offset + 11] & 0xFF) << 8);
        long inputSampleRate = (data[offset + 12] & 0xFFL)
            | ((data[offset + 13] & 0xFFL) << 8)
            | ((data[offset + 14] & 0xFFL) << 16)
            | ((data[offset + 15] & 0xFFL) << 24);
        int family = data[offset + 18] & 0xFF;
        // RFC 7845：0 ≤ version ≤ 15 都要能读；更高的按"将来才有的格式"拒掉
        if (version > 15) {
            return new OpusHeadInfo(Problem.VERSION_TOO_NEW, version, channels, preSkip,
                inputSampleRate, family);
        }
        if (channels <= 0) {
            return new OpusHeadInfo(Problem.ZERO_CHANNELS, version, channels, preSkip,
                inputSampleRate, family);
        }
        // family 0 只允许单声道 / 立体声；别的 family 带一张映射表，是 1–8 声道的排布
        if (family != 0) {
            return new OpusHeadInfo(Problem.MULTICHANNEL_FAMILY, version, channels, preSkip,
                inputSampleRate, family);
        }
        if (channels > 2) {
            return new OpusHeadInfo(Problem.TOO_MANY_CHANNELS, version, channels, preSkip,
                inputSampleRate, family);
        }
        return new OpusHeadInfo(Problem.OK, version, channels, preSkip,
            inputSampleRate, family);
    }

    public boolean isValid() {
        return problem == Problem.OK;
    }

    public Problem problem() {
        return problem;
    }

    public int version() {
        return version;
    }

    public int channels() {
        return channels;
    }

    public int preSkip() {
        return preSkip;
    }

    public long inputSampleRate() {
        return inputSampleRate;
    }

    public int mappingFamily() {
        return mappingFamily;
    }
}
