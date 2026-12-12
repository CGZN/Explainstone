package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link GainMixer} 的逐项表：数值抄自 {@code SpeakerPlayback} 拆出前的算式。
 *
 * <p>这张表就是 S3 的判据之一（"增益逐项与拆前一致"）。改这里的号就等于改听感——
 * 要改先改 {@code docs} 里的决策 Z 与 §4.13 的说明，再来动它。
 */
public class GainMixerTest {

    private static final double EPS = 1e-6;

    @Test
    public void volumeCurveIsSquared() {
        // 音量 100 = 满幅度；50 = 四分之一（平方曲线是等响度近似，不是线性）
        assertEquals(1.0, GainMixer.amplitude(100f, 24.0, 0.0), EPS);
        assertEquals(0.25, GainMixer.amplitude(50f, 24.0, 0.0), EPS);
        assertEquals(0.01, GainMixer.amplitude(10f, 24.0, 0.0), EPS);
    }

    @Test
    public void distanceIsLinear() {
        // 距离衰减是线性的：一半距离 = 一半增益，四分之一距离 = 四分之三
        assertEquals(0.5, GainMixer.amplitude(100f, 24.0, 12.0), EPS);
        assertEquals(0.75, GainMixer.amplitude(100f, 24.0, 6.0), EPS);
        assertEquals(0.125, GainMixer.amplitude(50f, 24.0, 12.0), EPS);
    }

    @Test
    public void edgeOfRangeIsSilent() {
        // 恰好等于范围：衰减到 0（不是"还听得见一点"）
        assertEquals(0.0, GainMixer.amplitude(100f, 24.0, 24.0), EPS);
        // 超出范围更是 0
        assertEquals(0.0, GainMixer.amplitude(100f, 24.0, 30.0), EPS);
    }

    @Test
    public void zeroVolumeOrZeroRangeIsSilent() {
        assertEquals(0.0, GainMixer.amplitude(0f, 24.0, 0.0), EPS);
        assertEquals(0.0, GainMixer.amplitude(100f, 0.0, 0.0), EPS);
        // 脏数据（负数音量）也不许反过来变成声音
        assertEquals(0.0, GainMixer.amplitude(-10f, 24.0, 0.0), EPS);
    }

    @Test
    public void powerIsSquaredAmplitude() {
        // GainBudget 收的是功率，不是幅度：这是公式里的 Pᵢ = Aᵢ²
        assertEquals(1.0, GainMixer.power(1.0f), EPS);
        assertEquals(0.25, GainMixer.power(0.5f), EPS);
        assertEquals(0.0, GainMixer.power(0f), EPS);
    }

    @Test
    public void audibleOnlyWhenPositive() {
        assertTrue(GainMixer.audible(0.001f));
        assertFalse(GainMixer.audible(0f));
        // 负值理论上不会出现，但出现了也不能当"能听见"
        assertFalse(GainMixer.audible(-1f));
    }
}
