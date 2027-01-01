package com.ginka.explainstone.client.gui;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 一次"要不要"的确认框（目前只有一种用法：**服务端删过这首，还传吗**）。
 *
 * <p>为什么不用 {@code GuiYesNo}：它把"回哪一页"交给回调方自己处理，而这里的父页面可能是
 * {@code null}（玩家在游戏里直接敲命令触发的），按钮文案也固定成 Yes/No——中文界面里
 * "是/否"放在"传回去/取消"这种动作上，容易点错。这个类只做三件事：画标题与正文、两个按钮、
 * 无论怎么关（按钮 / ESC）都**恰好**回调一次。
 *
 * <p>回调里只允许做"回答"这件事（转发给 {@code Uploader}）：这个类不碰上传、不碰网络。
 */
@SideOnly(Side.CLIENT)
public class ConfirmScreen extends GuiScreen {

    /** 回答一次；{@code yes=false} 也包括 ESC / 关闭。 */
    public interface Answer {
        void onAnswer(boolean yes);
    }

    private static final int BTN_YES = 0;
    private static final int BTN_NO = 1;

    /**
     * 最小尺寸：两个按钮在窄窗口下是 90px（加起来 190），再窄就画到屏幕外；
     * 高度低于 120 时标题会跑到负坐标。低于这个尺寸只画一句「窗口太小」。
     */
    private static final int MIN_W = 190;
    private static final int MIN_H = 120;

    private final GuiScreen parent;
    private final String title;
    private final String message;
    private final Answer answer;
    /**
     * 这张框是在问哪一条任务（{@code Uploader} 的任务号，从 1 起）。
     *
     * <p>回答时原样带回给 {@code Uploader}：队头可能已经换成下一首（超时 / 被摘 / 已答），
     * 迟到的回答不能记到下一首头上。当前没有待答任务时 {@code Uploader.confirmToken()}
     * 返回 -1，那个值不会拿来构造本框。
     */
    private final int token;
    private boolean answered;
    /** 正文折行缓存（按宽度）：宽度不变就不重折（AUD-C3-8）。 */
    private int linesWidth = -1;
    private List<String> linesCache = Collections.emptyList();

    /**
     * @param parent  关掉之后回到哪一页；{@code null} = 回到游戏
     * @param title   标题（已本地化）
     * @param message 正文（已本地化，可含换行）
     * @param token   关联的任务号，回答时原样交回
     * @param answer  回答的回调，只调一次
     */
    public ConfirmScreen(int token, GuiScreen parent, String title, String message, Answer answer) {
        this.token = token;
        this.parent = parent;
        this.title = title;
        this.message = message;
        this.answer = answer;
    }

    /** "服务端删过这首"的现成一张：文案与回调都在这里，调用方只给名字、任务号与回答回调。 */
    public static ConfirmScreen deletedContent(GuiScreen parent, String name, int token, Answer answer) {
        return new ConfirmScreen(token, parent,
            GuiText.format("gui.explainstone.upload.confirm.title"),
            GuiText.format("gui.explainstone.upload.confirm.body", name),
            answer);
    }

    /** 这张框问的是哪一条任务（见 {@link #token}）。 */
    public int token() {
        return token;
    }

    /**
     * 不回答地收起（任务已超时 / 被摘掉 / 已有别的框要弹）。
     *
     * <p>与 {@link #finish(boolean)} 的区别：**不调回调**——这一问已经没有对象了，答"否"
     * 会把"取消"算到别的任务头上。
     */
    public void dismiss() {
        if (answered) {
            return;
        }
        answered = true;
        mc.displayGuiScreen(parent);
    }

    @Override
    public void initGui() {
        buttonList.clear();
        if (!fits()) {
            // 太小：连按钮都不建。看不见却点得到，比"不显示"更像坏了
            return;
        }
        int buttonWidth = width < 260 ? 90 : 150;
        int gap = 10;
        int total = buttonWidth * 2 + gap;
        int left = width / 2 - total / 2;
        // 按钮跟着正文走：正文长（英文 + 换行）时往下让，但始终留在窗口内
        int messageBottom = height / 2 - 44 + messageLines().size() * 11;
        int y = Math.min(height - 30, Math.max(height / 2 + 30, messageBottom + 16));
        buttonList.add(new GuiButton(BTN_YES, left, y, buttonWidth, 20,
            GuiText.format("gui.explainstone.upload.confirm.yes")));
        buttonList.add(new GuiButton(BTN_NO, left + buttonWidth + gap, y, buttonWidth, 20,
            GuiText.format("gui.explainstone.upload.confirm.no")));
    }

    private boolean fits() {
        return width >= MIN_W && height >= MIN_H;
    }

    @Override
    public boolean doesGuiPauseGame() {
        // 单人里也不暂停：上传是"点一下就走开"的事，停住世界反而像卡死了
        return false;
    }

    @Override
    protected void actionPerformed(GuiButton button) throws IOException {
        if (button.id == BTN_YES) {
            finish(true);
        } else if (button.id == BTN_NO) {
            finish(false);
        }
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (keyCode == org.lwjgl.input.Keyboard.KEY_ESCAPE) {
            finish(false);
            return;
        }
        super.keyTyped(typedChar, keyCode);
    }

    /**
     * 回答并离开。
     *
     * <p>先换页再回调：换页会触发本类的 {@code onGuiClosed}，那里**什么都不做**——
     * 否则 ESC 会被算两次（一次"取消"，一次"关闭"）。
     */
    private void finish(boolean yes) {
        if (answered) {
            return;
        }
        answered = true;
        mc.displayGuiScreen(parent);
        if (answer != null) {
            answer.onAnswer(yes);
        }
    }

    /** 正文按当前宽度折行（按宽度缓存，宽度不变就不重折；AUD-C3-8）。 */
    private List<String> messageLines() {
        int wrapWidth = Math.max(40, width - 60);
        if (wrapWidth != linesWidth) {
            linesWidth = wrapWidth;
            linesCache = fontRenderer.listFormattedStringToWidth(message, wrapWidth);
        }
        return linesCache;
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        if (!fits()) {
            drawCenteredString(fontRenderer, GuiText.format("gui.explainstone.window_too_small"),
                width / 2, height / 2 - 4, 0xD0D0D0);
            return;
        }
        drawCenteredString(fontRenderer, title, width / 2, height / 2 - 60, 0xFF5555);
        List<String> lines = messageLines();
        int y = height / 2 - 44;
        for (String line : lines) {
            drawCenteredString(fontRenderer, line, width / 2, y, 0xD0D0D0);
            y += 11;
        }
        super.drawScreen(mouseX, mouseY, partialTicks);
    }
}
