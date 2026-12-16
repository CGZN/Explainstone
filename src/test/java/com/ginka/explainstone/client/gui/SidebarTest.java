package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link Sidebar} 的排布算术：两页真实的列各要占多高、三连按钮有没有与整列对齐。
 *
 * <p>为什么值得单测：左栏的下边界直接决定"窗口放不放得下"（{@link Layout#fits}），而它是由
 * "格子数 × 步进 + 分隔线数 × 高度"一项一项加出来的。改版式时少算一条分隔线，界面不会报错——
 * 只会在最小窗口下把最下面那个按钮画到「音量」输入框上。
 */
public class SidebarTest {

    /** 主界面的那一列（与 {@code SpeakerScreen#buildSidebar} 同构：9 个按钮格 + 3 条线）。 */
    private static Sidebar mainColumn() {
        return new Sidebar(Layout.sideLeft(), Layout.SIDE_TOP)
            .button(1, "refresh")
            .row3(2, "play", 3, "pause", 4, "stop")
            .divider()
            .button(5, "all")
            .button(6, "none")
            .button(7, "invert")
            .divider()
            .button(8, "send")
            .button(9, "send+play")
            .divider()
            .button(11, "mode")
            .button(10, "add audio");
    }

    /** 上传页的那一列（5 个按钮 + 2 条线）。 */
    private static Sidebar uploadColumn() {
        return new Sidebar(Layout.sideLeft(), Layout.SIDE_TOP)
            .button(1, "refresh")
            .divider()
            .button(2, "upload all")
            .divider()
            .button(3, "open folder")
            .button(4, "rescan")
            .button(5, "convert site");
    }

    @Test
    public void mainColumnEndsAt221() {
        // 6（页边留白；顶边没有标题带）+ 8×21 + 3×9 + 20 = 221
        assertEquals(221, mainColumn().bottom());
    }

    @Test
    public void uploadColumnEndsAt128() {
        // 6 + 4×21 + 2×9 + 20 = 128
        assertEquals(128, uploadColumn().bottom());
    }

    @Test
    public void bothColumnsFitTheirMinimumWindow() {
        // 主界面 262 高：按钮列必须停在「音量」输入块（顶边 222）之上，底边 221
        assertTrue(mainColumn().bottom() <= Layout.sideFieldsTop(262));
        // 上传页 160 高、没有输入框：停在 height-6 之上即可
        assertTrue(uploadColumn().bottom() <= 160 - Layout.PAD);
    }

    @Test
    public void row3SpansTheWholeColumn() {
        Sidebar sidebar = new Sidebar(Layout.sideLeft(), Layout.SIDE_TOP).row3(1, "a", 2, "b", 3, "c");
        assertEquals(3, sidebar.slots().size());
        Sidebar.Slot first = sidebar.slots().get(0);
        Sidebar.Slot middle = sidebar.slots().get(1);
        Sidebar.Slot last = sidebar.slots().get(2);
        // 「播放」的左边缘与其它按钮同一条竖线
        assertEquals(Layout.sideLeft(), first.x);
        // 「停止」的右边缘与其它按钮同一条竖线
        assertEquals(Layout.sideLeft() + Sidebar.WIDTH, last.x + last.w);
        // 三格同高、等宽、等距，中间的缝只有 1px
        assertEquals(first.y, last.y);
        assertEquals(first.w, middle.w);
        assertEquals(first.w, last.w);
        assertEquals(first.w + Sidebar.ROW3_GAP, middle.x - first.x);
        assertEquals(middle.w + Sidebar.ROW3_GAP, last.x - middle.x);
        // 列宽除尽：三格加两条缝正好等于列宽
        assertEquals(Sidebar.WIDTH, first.w + middle.w + last.w + 2 * Sidebar.ROW3_GAP);
    }

    @Test
    public void row3CellsAreWideEnoughForEnglishAndChineseLabels() {
        // 9px 原版字体下英文 "Pause" 宽 30px，三连格宽必须至少 32（左右各留 1px）
        assertTrue(Sidebar.ROW3_W >= 32);
        // 中文两字 18px 也放得下
        assertTrue(Sidebar.ROW3_W >= 18);
        assertEquals(32, Sidebar.ROW3_W);
    }

    @Test
    public void everyButtonIsFullWidthOrInTheRow3() {
        // 整列按钮只有两种宽度：铺满列宽，或三连里的等宽一格
        for (Sidebar.Slot slot : mainColumn().slots()) {
            if (!slot.isButton()) {
                continue;
            }
            assertTrue("按钮越过了左栏右边界",
                slot.x + slot.w <= Layout.sideLeft() + Sidebar.WIDTH);
            assertTrue("按钮越过了左栏左边界", slot.x >= Layout.sideLeft());
            assertTrue(slot.w == Sidebar.WIDTH || slot.w == Sidebar.ROW3_W
                || slot.w == Sidebar.WIDTH - 2 * (Sidebar.ROW3_W + Sidebar.ROW3_GAP));
        }
    }

    @Test
    public void dividersSitBetweenGroups() {
        Sidebar sidebar = mainColumn();
        int dividers = 0;
        for (Sidebar.Slot slot : sidebar.slots()) {
            if (!slot.isButton()) {
                dividers++;
                assertEquals(1, slot.h);
                // 4.3.6：两端各收 1px，停在按钮**看得见**的边缘上（贴图最外一列是纯黑）
                assertEquals(Sidebar.WIDTH - 2 * Sidebar.DIV_INSET_X, slot.w);
                assertEquals(sidebar.left() + Sidebar.DIV_INSET_X, slot.x);
                assertTrue(slot.x + slot.w <= sidebar.left() + Sidebar.WIDTH);
            }
        }
        assertEquals(3, dividers);
        // 11 个按钮格（三连算一格，共 9 行）
        assertEquals(11, sidebar.slots().size() - dividers);
    }

    @Test
    public void firstSlotStartsAtTheCommonTop() {
        // 左侧第一格与右侧内容区同一条顶边（4.3.1 的"上边缘对齐"）
        assertEquals(Layout.contentTop(), mainColumn().slots().get(0).y);
        assertEquals(Layout.SIDE_TOP, mainColumn().top());
        assertEquals(Layout.sideLeft(), mainColumn().left());
    }

    @Test
    public void lastButtonBottomIsNotCursor() {
        // cursor 会停在最后一项之后又走一步；bottom() 必须取真实的底边，
        // 否则"刚好放得下"的窗口会被判成放不下（221 vs 222）
        Sidebar sidebar = new Sidebar(0, 0).button(1, "x");
        assertEquals(Sidebar.BTN_H, sidebar.bottom());
        assertTrue(sidebar.bottom() < 0 + Sidebar.BTN_STEP);
    }

    @Test
    public void emptyColumnBottomIsTop() {
        assertEquals(Layout.SIDE_TOP, new Sidebar(Layout.sideLeft(), Layout.SIDE_TOP).bottom());
        assertTrue(new Sidebar(Layout.sideLeft(), Layout.SIDE_TOP).slots().isEmpty());
    }

    @Test
    public void sizesAreTheVanillaGuiSizes() {
        // 与 Esc 菜单同一档：按钮高 20、默认字体 9px；列宽 98 = 3×32 + 2×1
        assertEquals(98, Sidebar.WIDTH);
        assertEquals(20, Sidebar.BTN_H);
        assertEquals(Sidebar.BTN_H + 1, Sidebar.BTN_STEP);
        assertEquals(9, Sidebar.DIV_H);
        assertEquals((Sidebar.WIDTH - 2 * Sidebar.ROW3_GAP) / 3, Sidebar.ROW3_W);
        assertFalse(Sidebar.ROW3_W > Sidebar.WIDTH);
        assertTrue(3 * Sidebar.ROW3_W + 2 * Sidebar.ROW3_GAP == Sidebar.WIDTH);
    }
}
