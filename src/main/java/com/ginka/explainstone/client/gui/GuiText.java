package com.ginka.explainstone.client.gui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.I18n;

/**
 * 界面文案取键：默认用兜底键，单人存档里说得不同的那几句另有一份 {@code .sp}。
 *
 * <p>有些话在单人存档里说不通——集成服务端就是本机，界面上再写「服务端目录」「传回服务端」，
 * 玩家会去找一台并不存在的服务器。所以这类文案另写一份 {@code .sp}，由 {@link #format} 按这局挑。
 *
 * <p><b>没写 {@code .sp} 的就是两侧同一句</b>：兜底键既是多人那侧的说法，也是通用说法，取不到
 * 变体就回落到它。不必为了"整齐"给每条都配复制品——{@code LangCoverageTest} 守的是反面：
 * 与兜底一字不差的变体算多余，会被要求合并掉。{@code .mp} 仍认，眼下没有哪句需要它。
 */
public final class GuiText {

    /** 单人存档（集成服务端）。 */
    public static final String SUFFIX_SP = ".sp";

    /** 多人服务器。 */
    public static final String SUFFIX_MP = ".mp";

    private GuiText() {
    }

    /** 按这局的形态取文案，再按 {@code %1$s} 那套格式化。 */
    public static String format(String key, Object... args) {
        String suffixed = key + suffix();
        String text = I18n.format(suffixed, args);
        if (!text.equals(suffixed)) {
            return text;
        }
        return I18n.format(key, args);
    }

    /**
     * 只把键换成这一份（{@code <键>.sp} / {@code <键>.mp}），取值交给调用方。
     *
     * <p>给那些"要交给原版渲染"的地方用：{@code TextComponentTranslation} 在客户端渲染时才查 lang，
     * 想让聊天里的口径与界面一致，就得先把键换掉。缺那条变体时返回原键。
     */
    public static String key(String key) {
        String suffixed = key + suffix();
        return I18n.hasKey(suffixed) ? suffixed : key;
    }

    /**
     * 这局算不算「单人」。
     *
     * <p>判据是集成服务端：单人存档开了「对局域网开放」之后别人能进来听，但它仍然是集成服务端，
     * 这里照样算单人——那些人连的就是这台机器，目录与实体都在本机。
     */
    public static boolean isSingleplayer() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc != null && mc.isSingleplayer();
    }

    private static String suffix() {
        return isSingleplayer() ? SUFFIX_SP : SUFFIX_MP;
    }
}
