package com.ginka.explainstone.audio;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** {@link TrackAnalysis} 只是"时长 + 峰值"的载体，没有样本可丢。 */
public class TrackAnalysisTest {

    @Test
    public void secondsFromMillis() {
        TrackAnalysis analysis = TrackAnalysis.of(10000L, 0.5f);
        assertEquals(10000L, analysis.durationMs);
        assertEquals(10.0f, analysis.seconds(), 1.0E-4f);
    }

    @Test
    public void negativeDurationClamped() {
        assertEquals(0L, TrackAnalysis.of(-5L, 0.5f).durationMs);
    }

    /** 全静音的素材峰值是 0：上层拿它当除数，不能真的给 0。 */
    @Test
    public void zeroPeakFallsBackToTinyValue() {
        assertEquals(1.0E-4f, TrackAnalysis.of(1000L, 0f).peak, 1e-9f);
    }

    /** 批次 C：peak 直接承载量化前真实峰值，允许大于满幅 1.0。 */
    @Test
    public void truePeakAboveUnityIsPreserved() {
        assertEquals(3.048f, TrackAnalysis.of(1000L, 3.048f).peak, 0f);
    }
}
