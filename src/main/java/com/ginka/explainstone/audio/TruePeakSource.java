package com.ginka.explainstone.audio;

/**
 * 可选能力：解码源能报告**量化前**的真实浮点峰值（{@link PcmSource} 的可选旁路接口）。
 *
 * <p>实现方应在按 pre-skip / 末页 granule 裁剪后的**实际输出帧**上累计
 * {@code max(abs(float))}；允许大于 1（过幅素材），全静音或尚未读到数据时为 0。
 * 不实现本接口的源（例如 Vorbis 侧在批次 D 之前）由 {@link PeakScanner} 回退到 16 位峰值。
 * 解码侧若使用了量化前余量，应同时实现 {@link PcmPlaybackScale} 告诉播放层如何还原幅度。
 */
public interface TruePeakSource {

    /** 量化前浮点峰值的绝对值最大值；允许 > 1，全静音或未读取时为 0。 */
    float truePeak();
}
