package com.ginka.explainstone.audio;

/**
 * 只算"时长 + 峰值"，不保留样本。
 *
 * <p>增益预算需要每首素材的峰值（{@code logic/GainBudget} 按峰值归一，否则安静的素材
 * 永远放不响、母带级素材一放就削顶），服务端还需要时长做曲末推进。这两件事都**不需要留下 PCM**。
 *
 * <p>"整段解码 → 算峰值 → 丢掉样本"的峰值内存是一首 53MB；这里流式扫一遍，
 * 峰值内存只有一块 16KB。
 */
public final class PeakScanner {

    private static final int SCAN_CHUNK = 16 * 1024;

    private PeakScanner() {
    }

    /**
     * 一段交错 16bit PCM 的峰值（0..1）。全静音返回 1e-4 而不是 0——上层拿它当除数算可用增益。
     *
     * <p>抽成静态方法是为了能单测：峰值算错的表现是"安静的素材被压死 / 母带级素材一放就劈"。
     */
    public static float peakOf(byte[] buffer, int length) {
        int peak = 0;
        for (int i = 0; i + 1 < length; i += 2) {
            int sample = (short) ((buffer[i] & 0xFF) | (buffer[i + 1] << 8));
            int abs = sample < 0 ? -sample : sample;
            if (abs > peak) {
                peak = abs;
            }
        }
        return peak <= 0 ? 1.0E-4f : peak / 32768.0f;
    }

    /**
     * 把一路解码流从当前位置读到末尾，给出摘要。
     *
     * <p>调用方负责开流与关流——这样"用哪个后端解"与"怎么算峰值"互不认识。
     * 若源实现 {@link TruePeakSource}，峰值取量化前的真实浮点峰值（允许 >1）；否则回退到
     * 流过的 16 位量化峰值（0..1）。
     */
    public static TrackAnalysis scan(PcmSource source) {
        byte[] buffer = new byte[SCAN_CHUNK];
        float peak = 0f;
        long bytes = 0L;
        while (true) {
            int read = source.read(buffer);
            if (read < 0) {
                break;
            }
            peak = Math.max(peak, peakOf(buffer, read));
            bytes += read;
        }
        int channels = Math.max(1, source.channels());
        int sampleRate = Math.max(1, source.sampleRate());
        long frames = bytes / (2L * channels);
        long durationMs = frames * 1000L / sampleRate;
        float reportedPeak = source instanceof TruePeakSource
            ? ((TruePeakSource) source).truePeak() : peak;
        return TrackAnalysis.of(durationMs, reportedPeak);
    }
}
