package com.ginka.explainstone.client.gui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 按 {@link Chrome#SCALE} 缩小的按钮：贴图与文字一起缩，位置与尺寸由 {@link Sidebar} 给。
 *
 * <p><b>为什么不直接用 {@code GuiButton}</b>：它的贴图是固定的 20px 高（传 16 就会裁掉底边），
 * 字号也没有可调的入口。想让"按钮小一档"与"字小一档"同时成立，只能自己画。
 *
 * <p>画法沿用原版的两段式：左右各取一半、各自按 0.75 采样，**不把整张 200px 贴图压进按钮宽**
 * ——那样圆角会被横向挤扁，小按钮看起来像个直角方块。中段本来就是平色，压缩看不出来。
 */
@SideOnly(Side.CLIENT)
public class MiniButton extends GuiButton {

    /** widgets.png 里单个按钮贴图的宽高。 */
    private static final int TEX_W = 200;
    private static final int TEX_H = 20;
    /** 三态的起点：0 禁用 / 1 常态 / 2 悬停，每态 20px。 */
    private static final int V_BASE = 46;

    public MiniButton(int buttonId, int x, int y, int width, int height, String label) {
        super(buttonId, x, y, width, height, label);
    }

    @Override
    public void drawButton(Minecraft mc, int mouseX, int mouseY, float partialTicks) {
        if (!visible) {
            return;
        }
        hovered = mouseX >= x && mouseY >= y && mouseX < x + width && mouseY < y + height;
        mc.getTextureManager().bindTexture(BUTTON_TEXTURES);
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA,
            GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
            GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ZERO);
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA,
            GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);

        int state = getHoverState(hovered);
        int v = V_BASE + state * TEX_H;
        // 左半 source 取 lw/0.75 列塞进 lw 像素：纵向同一比例，圆角才不变形
        int lw = width / 2;
        int rw = width - lw;
        int lu = Math.round(lw / Chrome.SCALE);
        int ru = Math.round(rw / Chrome.SCALE);
        drawScaledCustomSizeModalRect(x, y, 0.0F, (float) v, lu, TEX_H, lw, height, 256.0F, 256.0F);
        drawScaledCustomSizeModalRect(x + lw, y, (float) (TEX_W - ru), (float) v,
            ru, TEX_H, rw, height, 256.0F, 256.0F);

        mouseDragged(mc, mouseX, mouseY);

        int color = packedFGColour != 0 ? packedFGColour
            : !enabled ? 0xA0A0A0 : hovered ? 0xFFFFA0 : 0xE0E0E0;
        // 横向中心给 float（x + 宽/2）：21 宽的格子里中心是 10.5，取整成 10 就偏左半像素，
        // 再叠加字宽那一步的取整，整串字会偏左将近 1px（见 ChromeText#drawCentered）。
        // 纵向同理按"字高"居中，15 高里 6.75 的字落在 y+4。
        ChromeText.drawCentered(mc.fontRenderer, displayString, x + width / 2.0F,
            Math.round(y + (height - 9 * Chrome.SCALE) / 2.0F), color);
    }
}
