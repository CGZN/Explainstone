package com.ginka.explainstone.logic;

/**
 * 一块方块的增益：音量平方曲线 × 线性距离衰减。
 *
 * <p>它与 {@link GainBudget} 分工不同，别混：
 * <ul>
 *   <li>**这里**只回答"这一块自己有多响"——{@link #amplitude} 是线性的幅度（0..1）；</li>
 *   <li>{@link GainBudget} 回答"几块一起响时各让多少"——按素材峰值做跨组归一。</li>
 * </ul>
 * 先算出每块的幅度、平方成功率，再交给 {@link GainBudget} 压总响度——这是决策 Z 的算式：
 * <pre>
 *   Aᵢ = (volᵢ/100)² · clamp(1 − dᵢ/Rᵢ, 0, 1)
 *   Pᵢ = Aᵢ²
 * </pre>
 *
 * <p><b>纯算术，不碰 Minecraft</b>：所以它能被 {@code GainMixerTest} 用一张表钉住"拆前后逐项一致"。
 * 数值语义（改之前先看单测）：音量走平方是等响度近似；距离是线性；两者都到 0 就彻底静音，
 * 而不是"很小的声音"。
 */
public final class GainMixer {

    private GainMixer() {
    }

    /**
     * 这一块的线性幅度。
     *
     * @param volumePercent 方块音量，0..100（调用方负责从快照或方块实体里取，**不要**在这里再除一次）
     * @param range         可听范围（格）
     * @param distance      玩家到方块的距离（格，非平方）
     * @return 0..1；{@code 0} = 这一块不该出声
     */
    public static float amplitude(float volumePercent, double range, double distance) {
        float volume = volumePercent / 100.0F;
        if (volume <= 0f || range <= 0d) {
            return 0f;
        }
        float attenuation = 1.0F - (float) distance / (float) range;
        if (attenuation <= 0f) {
            return 0f;
        }
        return volume * volume * attenuation;
    }

    /** 幅度 → 功率（{@link GainBudget} 的输入）。一块算一份，同曲多块各算各的。 */
    public static double power(float amplitude) {
        return (double) amplitude * amplitude;
    }

    /** 这一块该不该建源：幅度大于 0 才建。0 是"静音"，不是"很小的声音"。 */
    public static boolean audible(float amplitude) {
        return amplitude > 0f;
    }
}
