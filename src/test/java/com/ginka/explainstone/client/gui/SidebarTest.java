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

    /** 分页时的左栏（与 {@code SpeakerScreen#buildPagedSidebar} 同构：固定区 + 第 1 页三键 + 分隔线 + 翻页两键）。 */
    private static Sidebar pagedColumn(int height) {
        return new Sidebar(Layout.sideLeft(), Layout.SIDE_TOP)
            .button(1, "refresh")
            .row3(2, "play", 3, "pause", 4, "stop")
            .divider()
            .button(5, "all")
            .button(6, "none")
            .button(7, "invert")
            .dividerAt(Layout.sidePageDividerTop(height))
            .row2At(Layout.sidePageBtnTop(height), 12, "prev", 13, "next");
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

    @Test
    public void pageButtonsAreEqualAndSpanTheSameEdgesAsRefresh() {
        Sidebar sidebar = pagedColumn(262);
        Sidebar.Slot refresh = null;
        Sidebar.Slot prev = null;
        Sidebar.Slot next = null;
        for (Sidebar.Slot slot : sidebar.slots()) {
            if (slot.id == 1) {
                refresh = slot;
            } else if (slot.id == 12) {
                prev = slot;
            } else if (slot.id == 13) {
                next = slot;
            }
        }
        assertTrue(refresh != null);
        assertTrue(prev != null);
        assertTrue(next != null);
        // 两键等大小：各 48 宽、20 高（2px 缝，列宽 98 正好除尽）
        assertEquals(48, prev.w);
        assertEquals(prev.w, next.w);
        assertEquals(20, prev.h);
        assertEquals(prev.h, next.h);
        assertEquals(2, Sidebar.ROW2_GAP);
        assertEquals(Sidebar.WIDTH, prev.w + next.w + Sidebar.ROW2_GAP);
        // 左键左边缘对齐「全局刷新」左边缘，右键右边缘对齐「全局刷新」右边缘
        assertEquals(refresh.x, prev.x);
        assertEquals(refresh.x + refresh.w, next.x + next.w);
        assertEquals(Sidebar.ROW2_GAP, next.x - (prev.x + prev.w));
        // 并排、在音量输入块上方那条分隔线之上，且不压进底部输入块
        assertEquals(prev.y, next.y);
        assertEquals(Layout.sidePageBtnTop(262), prev.y);
        assertEquals(192, prev.y);
        assertTrue(prev.y + prev.h <= Layout.sideFieldsTop(262));
    }

    @Test
    public void pageDividerMatchesOtherDividersAndLeavesFourPixelsEachSide() {
        Sidebar sidebar = pagedColumn(262);
        Sidebar.Slot prev = null;
        Sidebar.Slot divider = null;
        for (Sidebar.Slot slot : sidebar.slots()) {
            if (slot.id == 12) {
                prev = slot;
            } else if (!slot.isButton() && slot.y > 100) {
                divider = slot;
            }
        }
        assertTrue(prev != null);
        assertTrue(divider != null);
        // 同规格：1px 高、两端各收 1px、块高 9（线上 4px + 线 1px + 线下 4px）
        assertEquals(1, divider.h);
        assertEquals(Sidebar.WIDTH - 2 * Sidebar.DIV_INSET_X, divider.w);
        assertEquals(sidebar.left() + Sidebar.DIV_INSET_X, divider.x);
        assertEquals(9, Sidebar.DIV_H);
        // 262 高：音量输入块顶边 222，分隔线块顶 213、线在 217
        assertEquals(213, Layout.sidePageDividerTop(262));
        assertEquals(217, divider.y);
        assertEquals(Layout.sideFieldsTop(262), Layout.sidePageDividerTop(262) + Sidebar.DIV_H);
        // 线上 4px：线顶比按钮底边 + 1px 缝再往下 4px
        assertEquals(prev.y + prev.h + 1 + 4, divider.y);
        // 线下 4px 正好接音量输入块
        assertEquals(Layout.sideFieldsTop(262), divider.y + divider.h + 4);
        assertEquals(222, Layout.sideFieldsTop(262));
        // 与普通分隔线同口径：上一条按钮底边到线 5px、线到下一个按钮顶 4px
        Sidebar normal = new Sidebar(Layout.sideLeft(), Layout.SIDE_TOP)
            .button(1, "a").divider().button(2, "b");
        Sidebar.Slot first = normal.slots().get(0);
        Sidebar.Slot mid = normal.slots().get(1);
        Sidebar.Slot last = normal.slots().get(2);
        assertEquals(first.y + first.h + 1 + 4, mid.y);
        assertEquals(mid.y + mid.h + 4, last.y);
    }

    @Test
    public void pagedColumnKeepsTheFixedPartAndFitsTheHighestPage() {
        Sidebar sidebar = pagedColumn(191);
        Sidebar.Slot refresh = null;
        Sidebar.Slot play = null;
        Sidebar.Slot all = null;
        Sidebar.Slot invert = null;
        for (Sidebar.Slot slot : sidebar.slots()) {
            if (slot.id == 1) {
                refresh = slot;
            } else if (slot.id == 2) {
                play = slot;
            } else if (slot.id == 5) {
                all = slot;
            } else if (slot.id == 7) {
                invert = slot;
            }
        }
        assertTrue(refresh != null);
        assertTrue(play != null);
        assertTrue(all != null);
        assertTrue(invert != null);
        // 固定区与完整左栏同位置：刷新顶边 6、播放三连顶边 27
        assertEquals(6, refresh.y);
        assertEquals(27, play.y);
        // 分隔线之后第 1 页三键：57 / 78 / 99，最后一个底边 119
        assertEquals(57, all.y);
        assertEquals(119, invert.y + invert.h);
        // 191 高时翻页键顶边 121：与 119 正好留出 2px，是分页能排下的最小高度
        // （比 6.6.1 多出的 9 就是翻页键与音量输入块之间那条分隔线的块高）
        assertEquals(121, Layout.sidePageBtnTop(191));
        assertEquals(142, Layout.sidePageDividerTop(191));
        assertTrue(Layout.fitsPaged(235, 191, 235, 119, 1));
        assertFalse(Layout.fitsPaged(235, 190, 235, 119, 1));
    }
}
