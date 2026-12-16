package com.ginka.explainstone.client.gui;

import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * **竖排标题**：整串横排文字**顺时针旋转 270°**，贴着界面最左边，
 * 且上下留白相等（整块以页面中线为轴）。
 *
 * <p>旋转的是**一张横排文本框**，不是逐个字换行：{@link FontRenderer#drawString} 只画一次，
 * 整串像一个词那样转过去，字与字的间距、连字、抗锯齿都还是字体自己的，不会像逐字画那样
 * 每个字单独对基线。
 *
 * <p><b>方向</b>：转身后第一个字在底部、整串往上读，字头朝左（与"顺时针 270°"一致，
 * 也就是常见的书脊字）。文字沿屏幕 y 轴的跨度 = {@code getStringWidth(text)}。
 *
 * <p><b>字号</b>：原版默认字体（9px），与界面正文一致，不再缩放。
 *
 * <p><b>截断</b>：可用高度 = 页高 − 上下留白。超了在**末尾**（旋转后是顶端）画省略号，
 * 而不是让字排到页边之外；被裁掉半截字比省略号更像排版坏了。
 */
@SideOnly(Side.CLIENT)
public final class VerticalTitle {

    private VerticalTitle() {
    }

    /**
     * @param left   标题列的左边（贴界面左缘）
     * @param height 界面高度（用来算中线与可用长度）
     */
    public static void draw(FontRenderer font, String text, int left, int height, int color) {
        if (font == null || text == null || text.isEmpty()) {
            return;
        }
        int avail = Math.max(1, height - 2 * Layout.PAD);
        String shown = font.getStringWidth(text) <= avail ? text : ellipsize(font, text, avail);
        int length = font.getStringWidth(shown);
        if (length <= 0) {
            return;
        }
        // 旋转后：局部 u 轴向上（文字长度），局部 v 轴向右（字高）。两个中心都对到 (cx, cy)，
        // 于是"上下留白相等"这一条由 cy = height/2 直接保证。
        float cx = left + font.FONT_HEIGHT / 2.0F;
        float cy = height / 2.0F;
        GlStateManager.pushMatrix();
        GlStateManager.translate(cx, cy, 0.0F);
        GlStateManager.rotate(270.0F, 0.0F, 0.0F, 1.0F);
        // 调用点从 drawScreen 来，颜色与混合状态得自己摆正
        GlStateManager.enableBlend();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        // 局部原点放在文字块的左下角（-长度/2, -字高/2），旋转后正好是页面中线的位置
        font.drawString(shown, -length / 2, -font.FONT_HEIGHT / 2, color);
        GlStateManager.popMatrix();
    }

    /** 缩到 {@code avail} 宽以内，末尾补一个省略号（补不下就只留省略号）。 */
    private static String ellipsize(FontRenderer font, String text, int avail) {
        String dots = "…";
        int room = avail - font.getStringWidth(dots);
        if (room <= 0) {
            return dots;
        }
        return font.trimStringToWidth(text, room) + dots;
    }
}
