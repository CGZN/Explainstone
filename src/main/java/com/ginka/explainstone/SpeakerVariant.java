package com.ginka.explainstone;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 讲解石的材质变体。
 *
 * <p><b>五个变体共用同一套几何</b>（母版 {@code models/block/speaker_base.json}），
 * 差别只在贴图：基础款 / 圆石 / 花岗岩 / 闪长岩 / 安山岩各三张明暗档（{@code _light} / {@code _mid} /
 * {@code _dark}）加一张共用的栅格 {@code speaker_grille_panel}。
 *
 * <p><b>基础款「石头讲解石」</b>（{@code explainstone:stone_speaker_block}）是上游 {@code Explanation-Stone}
 * 那块 {@code stone_speaker} 的原样外观，6.0.0 从上游重新导入（贴图就是上游的
 * {@code stone_light} / {@code stone_mid} / {@code stone_dark}，未做调色）；它排在第一个，
 * 也是创造模式标签页的图标。
 *
 * <p><b>扩展方式</b>：把需要的枚举项加进 {@link #ACTIVE}，再补五件事即可：
 * <ol>
 *   <li>{@code assets/explainstone/blockstates/<registryName>.json}</li>
 *   <li>{@code assets/explainstone/models/block/<registryName>.json}
 *       （{@code parent} 指 {@code explainstone:block/speaker_base}，只覆写 textures）</li>
 *   <li>{@code assets/explainstone/models/item/<registryName>.json}</li>
 *   <li>{@code assets/explainstone/recipes/<registryName>.json}（每个变体都要有配方）</li>
 *   <li>{@code assets/explainstone/lang/*.lang} 里补 {@code tile.explainstone.<registryName>.name}</li>
 * </ol>
 * Java 侧不需要任何改动：几何共用，判定自然也共用。
 */
public enum SpeakerVariant {

    STONE("stone_speaker_block"),
    COBBLESTONE("cobblestone_speaker_block"),
    GRANITE("granite_speaker_block"),
    DIORITE("diorite_speaker_block"),
    ANDESITE("andesite_speaker_block");

    /** 已启用的变体：五个（基础款 + 四种石纹）。 */
    public static final List<SpeakerVariant> ACTIVE = Collections.unmodifiableList(Arrays.asList(
        STONE, COBBLESTONE, GRANITE, DIORITE, ANDESITE));

    public final String registryName;

    SpeakerVariant(String registryName) {
        this.registryName = registryName;
    }
}
