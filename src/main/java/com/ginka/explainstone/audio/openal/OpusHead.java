package com.ginka.explainstone.audio.openal;

import com.ginka.explainstone.audio.AudioException;

/**
 * Opus 的标识头（{@code OpusHead}，RFC 7845 §5.1）。
 *
 * <p>只解析"播放要用到的四样"：版本、声道数、{@code pre_skip}、{@code mapping family}。
 * **不解码、也不碰容器**，所以能脱离 Ogg 与 Concentus 直接单测——这两个字段一旦算错，
 * 表现是"开头短一截 / 结尾多一声"，比崩游戏难查得多（见 PLAN §4.6 的音频约定）。
 *
 * <pre>
 *  0                   1                   2                   3
 *  0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
 * +-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
 * |      'O'      |      'p'      |      'u'      |      's'      |
 * |      'H'      |      'e'      |      'a'      |      'd'      |
 * |  Version = 1  | Channel Count |           Pre-skip            |
 * |                     Input Sample Rate (Hz)                    |
 * |   Output Gain (Q7.8)          | Mapping Family|
 * +-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
 * </pre>
 */
final class OpusHead {

    /** 头里最少要有这么多字节（family = 0，后面不带映射表）。 */
    static final int MIN_BYTES = 19;

    private final int version;
    private final int channels;
    private final int preSkip;
    private final long inputSampleRate;
    private final int mappingFamily;

    private OpusHead(int version, int channels, int preSkip, long inputSampleRate, int mappingFamily) {
        this.version = version;
        this.channels = channels;
        this.preSkip = preSkip;
        this.inputSampleRate = inputSampleRate;
        this.mappingFamily = mappingFamily;
    }

    /**
     * @throws AudioException {@code CORRUPT}（头不成立）、{@code UNSUPPORTED}（版本太新 / 多声道）
     */
    static OpusHead parse(byte[] data, int offset, int length) throws AudioException {
        if (data == null || offset < 0 || length < MIN_BYTES || offset + length > data.length) {
            throw corrupt("Opus 标识头太短");
        }
        for (int i = 0; i < 8; i++) {
            if (data[offset + i] != "OpusHead".charAt(i)) {
                throw corrupt("第一个包不是 OpusHead");
            }
        }
        int version = data[offset + 8] & 0xFF;
        // RFC 7845：0 ≤ version ≤ 15 都要能读；更高的按"将来才有的格式"拒掉，而不是硬解
        if (version > 15) {
            throw new AudioException(AudioException.Kind.UNSUPPORTED,
                "这份 Opus 用的头版本 " + version + " 太新，本版只认 0–15");
        }
        int channels = data[offset + 9] & 0xFF;
        if (channels <= 0) {
            throw corrupt("Opus 头里的声道数是 0");
        }
        int preSkip = readU16(data, offset + 10);
        long inputSampleRate = readU32(data, offset + 12) & 0xFFFFFFFFL;
        int family = data[offset + 18] & 0xFF;
        // family 0 只允许单声道 / 立体声；别的 family 带一张映射表，是 1–8 声道的排布，
        // 我们的播放链（两声道 OpenAL 源 + 声道数决定块宽）不支持，宁可明确拒播也不出错声
        if (family != 0) {
            throw new AudioException(AudioException.Kind.UNSUPPORTED,
                "多声道 Opus（mapping family " + family + "，共 " + channels + " 声道）本版不支持");
        }
        if (channels > 2) {
            throw new AudioException(AudioException.Kind.UNSUPPORTED,
                "Opus 头写着 " + channels + " 声道，但 family 是 0（只允许 1–2）");
        }
        return new OpusHead(version, channels, preSkip, inputSampleRate, family);
    }

    int version() {
        return version;
    }

    int channels() {
        return channels;
    }

    /** 解码器开头的这么多个样本要丢掉：编码器加的"预热"样本，不是音乐。 */
    int preSkip() {
        return preSkip;
    }

    /** 编码时用的采样率，**不是**解码输出率（Opus 永远解到 48k）。只用于日志。 */
    long inputSampleRate() {
        return inputSampleRate;
    }

    int mappingFamily() {
        return mappingFamily;
    }

    private static AudioException corrupt(String message) {
        return new AudioException(AudioException.Kind.CORRUPT, message);
    }

    private static int readU16(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    private static long readU32(byte[] data, int offset) {
        return (data[offset] & 0xFFL)
            | ((data[offset + 1] & 0xFFL) << 8)
            | ((data[offset + 2] & 0xFFL) << 16)
            | ((data[offset + 3] & 0xFFL) << 24);
    }
}
