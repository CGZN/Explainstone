package com.ginka.explainstone.audio.openal;

import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.media.OpusHeadInfo;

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

    /** 头里最少要有这么多字节（family = 0，后面不带映射表）。与探针/时长解析共用同一常量。 */
    static final int MIN_BYTES = OpusHeadInfo.MIN_BYTES;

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
     * 解析并校验标识头。校验规则只有一份：{@link OpusHeadInfo}（与投放口/上传探针、服务端时长解析共用）。
     *
     * @throws AudioException {@code CORRUPT}（头不成立）、{@code UNSUPPORTED}（版本太新 / 多声道）
     */
    static OpusHead parse(byte[] data, int offset, int length) throws AudioException {
        OpusHeadInfo info = OpusHeadInfo.parse(data, offset, length);
        if (!info.isValid()) {
            throw errorOf(info);
        }
        return new OpusHead(info.version(), info.channels(), info.preSkip(),
            info.inputSampleRate(), info.mappingFamily());
    }

    /** 把共用校验的结论翻译成解码层的异常类别（{@code CORRUPT} / {@code UNSUPPORTED}）。 */
    static AudioException errorOf(OpusHeadInfo info) {
        switch (info.problem()) {
            case TOO_SHORT:
                return corrupt("Opus 标识头太短");
            case NOT_OPUS:
                return corrupt("第一个包不是 OpusHead");
            case VERSION_TOO_NEW:
                return new AudioException(AudioException.Kind.UNSUPPORTED,
                    "这份 Opus 用的头版本 " + info.version() + " 太新，本版只认 0–15");
            case ZERO_CHANNELS:
                return corrupt("Opus 头里的声道数是 0");
            case MULTICHANNEL_FAMILY:
                return new AudioException(AudioException.Kind.UNSUPPORTED,
                    "多声道 Opus（mapping family " + info.mappingFamily()
                        + "，共 " + info.channels() + " 声道）本版不支持");
            case TOO_MANY_CHANNELS:
                return new AudioException(AudioException.Kind.UNSUPPORTED,
                    "Opus 头写着 " + info.channels() + " 声道，但 family 是 0（只允许 1–2）");
            default:
                return corrupt("Opus 标识头不成立");
        }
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
}
