package com.ginka.explainstone.audio;

/**
 * 一首曲目的元信息：**只有时长与峰值，一个样本都不留**。
 *
 * <p>两件用途都只需要摘要：增益预算按素材峰值归一（安静的不至于放不响、母带级的不至于一放就削顶），
 * 服务端按时长推进曲末。整段 PCM 常驻（一首 53MB）没有必要，也撑不住一个目录。
 */
public final class TrackAnalysis {

    /** 时长（毫秒）。未知时为 0。 */
    public final long durationMs;

    /**
     * 峰值幅度：源提供真实浮点峰值时为量化前的 {@code max(|x|)}（**允许 > 1**，满量程 = 1.0）；
     * 源未提供时回退到 16 位量化峰值（0..1）。
     *
     * <p>多声源做增益预算时要用它：真正的削顶点取决于素材本身有多响，而不是固定的 1.0 增益。
     * 全静音给 1e-4 而不是 0——上层拿它当除数。
     */
    public final float peak;

    private TrackAnalysis(long durationMs, float peak) {
        this.durationMs = Math.max(0L, durationMs);
        this.peak = peak > 0f ? peak : 1.0E-4f;
    }

    public static TrackAnalysis of(long durationMs, float peak) {
        return new TrackAnalysis(durationMs, peak);
    }

    /** 时长（秒），给"要多少 tick"这类换算用。 */
    public float seconds() {
        return durationMs / 1000f;
    }

    @Override
    public String toString() {
        return "TrackAnalysis{" + durationMs + "ms, peak=" + peak + "}";
    }
}
