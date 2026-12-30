package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 增益预算：归一化只在会削顶时发生，安静素材不受牵连。 */
public class GainBudgetTest {

    private static final float HEADROOM = 0.6F;
    private static final float EPS = 1e-4F;

    @Test
    public void emptyInputYieldsEmptyOutput() {
        assertEquals(0, GainBudget.gains(new double[0], new float[0], 1f, HEADROOM).length);
    }

    /** 单块满功率、满量程素材：不触发归一化，直接是 headroom。 */
    @Test
    public void singleLoudGroupIsNotCompressed() {
        float[] gains = GainBudget.gains(new double[] {1.0}, new float[] {1.0f}, 1f, HEADROOM);
        assertEquals(1, gains.length);
        assertEquals(HEADROOM, gains[0], EPS);
    }

    /** 三块叠加超过上限时才压缩，压缩后总和正好回到 1.0。 */
    @Test
    public void threeGroupsAreNormalisedToUnity() {
        float[] gains = GainBudget.gains(
            new double[] {1.0, 1.0, 1.0}, new float[] {1f, 1f, 1f}, 1f, HEADROOM);
        float sum = 0f;
        for (float gain : gains) {
            sum += gain;
        }
        assertEquals(1.0F, sum, EPS);
        assertEquals(1.0F / 3.0F, gains[0], 1e-3F);
    }

    /** 安静素材（峰值 0.045）叠加三块也不该被压缩：它离削顶还远。 */
    @Test
    public void quietMaterialKeepsHeadroom() {
        float[] gains = GainBudget.gains(
            new double[] {1.0, 1.0, 1.0}, new float[] {0.045f, 0.045f, 0.045f}, 1f, HEADROOM);
        for (float gain : gains) {
            assertEquals(HEADROOM, gain, EPS);
        }
    }

    /** 玩家把"唱片机"音量拖到 0：增益为 0，且不能除出 NaN/Infinity。 */
    @Test
    public void zeroCategoryGivesZeroGain() {
        float[] gains = GainBudget.gains(
            new double[] {1.0, 1.0}, new float[] {1f, 1f}, 0f, HEADROOM);
        for (float gain : gains) {
            assertTrue(Float.isFinite(gain));
            assertEquals(0f, gain, 0f);
        }
    }

    /** 功率为 0 的组（暂停/静音方块）不占预算，也不产生 NaN。 */
    @Test
    public void silentGroupDoesNotConsumeBudget() {
        float[] gains = GainBudget.gains(
            new double[] {0.0, 1.0}, new float[] {1f, 1f}, 1f, HEADROOM);
        assertEquals(0f, gains[0], 0f);
        assertEquals(HEADROOM, gains[1], EPS);
    }

    /**
     * 压缩真正的约束是"加权总峰值不超过 1.0"，不是"响的那首被压得更多"——
     * 增益公式里没有 peak，peak 只参与预算的分母。这条断言写错过一次，留着当记录。
     */
    @Test
    public void compressedTotalStaysUnderUnity() {
        float[] gains = GainBudget.gains(
            new double[] {1.0, 1.0, 1.0}, new float[] {1.0f, 1.0f, 0.05f}, 1f, HEADROOM);
        float weighted = 0f;
        for (int i = 0; i < gains.length; i++) {
            weighted += gains[i] * (i == 2 ? 0.05F : 1.0F);
        }
        assertEquals(1.0F, weighted, 1e-3F);
    }

    /** 过幅素材（量化前真实峰值 >1）按峰值归一后，truePeak * gain 严格不超过 1（V107 口径）。 */
    @Test
    public void overdrivenPeakKeepsTruePeakTimesGainUnderUnity() {
        float[] peaks = new float[] {3.048f, 3.044f, 1.470f, 1.358f, 1.260f};
        for (float peak : peaks) {
            float[] gains = GainBudget.gains(new double[] {1.0}, new float[] {peak}, 1f, 1.0f);
            assertTrue("gain 应大于 0", gains[0] > 0f);
            assertTrue("truePeak * gain 不得超过 1（peak=" + peak + "）",
                (double) gains[0] * peak <= 1.0D);
            assertEquals("应在 1.0 附近", 1.0D, (double) gains[0] * peak, 1.0e-5D);
        }
    }

    /** 安静素材不参与压缩时，加权总峰值应当小于 1（此时还留着余量）。 */
    @Test
    public void uncompressedTotalStaysBelowUnity() {
        float[] gains = GainBudget.gains(
            new double[] {1.0, 1.0}, new float[] {0.045f, 0.045f}, 1f, HEADROOM);
        float weighted = (gains[0] + gains[1]) * 0.045F;
        assertTrue(weighted < 1.0F);
        assertEquals(2 * HEADROOM, gains[0] + gains[1], EPS);
    }
}
