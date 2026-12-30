package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link Layout} 的几何：内容区、左栏底部输入框、状态行与列表下沿。
 *
 * <p>输入框在左栏，所以没有"右侧给输入框让位"那一组判定，只有两条：
 * 输入块贴底、左栏按钮不许越过输入块的上沿。
 */
public class LayoutTest {

    @Test
    public void contentPaneStartsRightOfTheSidebar() {
        // 6（留白）+ 12（竖排标题列）+ 98（左栏）+ 6（留白）
        assertEquals(122, Layout.contentLeft());
        assertEquals(190 - 122 - 6, Layout.contentWidth(190));
        assertEquals(480 - 122 - 6, Layout.contentWidth(480));
    }

    @Test
    public void verticalTitleColumnSitsLeftOfTheSidebar() {
        // 标题贴最左边，左栏让开一列（4.3.4）：钉具体数，不是把 Layout.PAD 再比一遍
        assertEquals(6, Layout.titleLeft());
        // 具体数而不是再写一遍公式：公式由实现自己保证，测试要钉的是"结果是不是这个位置"
        assertEquals(18, Layout.sideLeft());
        // 竖排标题列宽 12：旋转后占一个字高（9px）+ 与左栏的 3px 间隙
        assertEquals(12, Layout.TITLE_W);
        // 整串旋转后按页面高度截断，没有"能排几个字"这回事
    }

    @Test
    public void contentTopIsTheSidebarTop() {
        // 左侧第一格与右侧内容区从同一条线开始（4.3.1 的"上边缘对齐"）：公共顶边 6
        assertEquals(6, Layout.SIDE_TOP);
        assertEquals(6, Layout.contentTop());
        // 标题是最左边一列，顶部没有标题带，上留白与下留白同为 6
        assertEquals(6, Layout.PAD);
        // 列表行的网格再让 1px，边框才压在那条线上
        assertEquals(1, Layout.ROW_TOP);
    }

    @Test
    public void sideFieldsHugTheBottomOfTheColumn() {
        // 最后一行输入框的下边缘正好在 height-6
        assertEquals(216, Layout.sideFieldY(222, 1) + Layout.SIDE_FIELD_H);
        // 块高 34（16 + 2 + 16）：222 高的窗口里块顶在 222 - 6 - 34 = 182
        assertEquals(182, Layout.sideFieldsTop(222));
        // 第二行在第一行下面隔 2px：182 + 16 + 2 = 200
        assertEquals(200, Layout.sideFieldY(222, 1));
        // 窗口长高时整块跟着往下走，不留在半空：240 高时下边缘仍是 height-6
        assertEquals(234, Layout.sideFieldY(240, 1) + Layout.SIDE_FIELD_H);
    }

    @Test
    public void sideFieldRightEdgeMatchesTheButtons() {
        // 标签 + 框宽 + 2px（GuiTextField 那圈外框 1px + 贴图最外一列的纯黑 1px）= 列宽：
        // 框的右边缘与「新增音频文件」**看得见的**右边缘齐平
        // 36（标签）+ 60（框）+ 2（外框）= 98（列宽）
        assertEquals(98, Layout.SIDE_W);
        assertEquals(60, Layout.SIDE_FIELD_W);
        assertEquals(98, Layout.SIDE_LABEL_W + Layout.SIDE_FIELD_W + Layout.FIELD_FRAME);
    }

    @Test
    public void sideLabelColumnFitsTheWidestTranslatedLabel() {
        // 9px 原版字体下英文 "Volume" 宽 33px（"Range" 30px），标签列 36 才不会压到输入框
        assertEquals(36, Layout.SIDE_LABEL_W);
        // 中文两字 18px、英文最宽标签 33px 都放得下；输入框 60 够显示三位数字（18px）
        assertEquals(60, Layout.SIDE_FIELD_W);
    }

    @Test
    public void statusLineSitsAtTheBottom() {
        // 右侧已经没有输入框了：最后一行到底边
        assertEquals(226, Layout.statusTop(240, 1));
        // 折行：每多一行往上 11，最后一行位置不变
        assertEquals(215, Layout.statusTop(240, 2));
        assertEquals(204, Layout.statusTop(240, 3));
    }

    @Test
    public void zeroOrNegativeLineCountMeansOneLine() {
        assertEquals(226, Layout.statusTop(240, 0));
        assertEquals(226, Layout.statusTop(240, -3));
    }

    @Test
    public void listBottomLeavesSixPixelsAboveStatus() {
        assertEquals(220, Layout.listBottom(240, 1));
        // 多一行状态 → 列表下沿也上移一行（11）
        assertEquals(209, Layout.listBottom(240, 2));
    }

    @Test
    public void visibleRowsNeverDropsBelowOne() {
        // 极端尺寸：算出来是负的也至少给一行（否则 mouseClicked 的除法会出怪索引）
        assertTrue(Layout.visibleRows(160, 1) >= 1);
        assertTrue(Layout.visibleRows(60, 1) >= 1);
        // (220 - 7) / 12 = 17 行
        assertEquals(17, Layout.visibleRows(240, 1));
    }

    @Test
    public void rowsBottomStopsAtTheLastWholeRow() {
        // 222 高、状态行一行：listBottom - listTop = 195，除 12 得 16 行，底边正好 7 + 192
        assertEquals(199, Layout.rowsBottom(222, 1));
        // 关键：背景框的下边界落在行网格上，而**不是** listBottom（那会多出 11px 空行）
        assertTrue(Layout.rowsBottom(222, 1) <= Layout.listBottom(222, 1));
        assertEquals(0, (Layout.rowsBottom(222, 1) - (Layout.contentTop() + Layout.ROW_TOP))
            % Layout.ROW_H);
        // 起点不同（上传页的列表从提示下面开始）：同样是整数行
        assertEquals(212, Layout.rowsBottomFrom(44, 240, 1));
        assertEquals(0, (Layout.rowsBottomFrom(44, 240, 1) - 44) % Layout.ROW_H);
        // 任何高度下都不会越过 listBottom
        for (int h = 222; h <= 400; h += 7) {
            assertTrue(Layout.rowsBottom(h, 1) <= Layout.listBottom(h, 1));
            assertTrue(Layout.rowsBottom(h, 1) > Layout.contentTop() + Layout.ROW_TOP);
        }
    }

    @Test
    public void mainPageFitsAtItsMinimumWindow() {
        // 左栏 9 格 + 3 条线从 6 起到 221：6 + 8×21 + 3×9 + 20 = 221
        int sideBottom = Layout.SIDE_TOP + 8 * Sidebar.BTN_STEP + 3 * Sidebar.DIV_H + Sidebar.BTN_H;
        assertEquals(221, sideBottom);
        // 最小宽度 6+12+98+6+107+6 = 235；高度 262 时输入块顶边 222，不压左栏
        assertTrue(Layout.fits(235, 262, 235, 262, sideBottom, Layout.SIDE_FIELDS_H, 1));
        // 再窄 1px、再矮 1px 都不行
        assertFalse(Layout.fits(234, 262, 235, 262, sideBottom, Layout.SIDE_FIELDS_H, 1));
        assertFalse(Layout.fits(235, 261, 235, 262, sideBottom, Layout.SIDE_FIELDS_H, 1));
    }

    @Test
    public void commonFullHdAutoWindowStillFits() {
        // 1920×1080 自动 GUI 缩放 4 → 480×270：只比下限高 8px，必须排得下
        int sideBottom = Layout.SIDE_TOP + 8 * Sidebar.BTN_STEP + 3 * Sidebar.DIV_H + Sidebar.BTN_H;
        assertTrue(Layout.fits(480, 270, 235, 262, sideBottom, Layout.SIDE_FIELDS_H, 1));
    }

    @Test
    public void sideColumnMustLeaveRoomForTheFields() {
        // 多一个按钮就会压到「音量」那一行：262 高时输入块顶边是 222，222 正好贴住、
        // 223 就越过输入块（GuiTextField 外框还要再上探 1px，所以最低高度里已含这 1px）
        assertTrue(Layout.fits(235, 262, 235, 262, 222, Layout.SIDE_FIELDS_H, 1));
        assertFalse(Layout.fits(235, 262, 235, 262, 223, Layout.SIDE_FIELDS_H, 1));
    }

    @Test
    public void uploadPageHasNoSideFields() {
        // 左栏到 128，页高 160：154 是"贴底"的极限；最小宽度 6+12+98+6+97+6 = 225
        assertTrue(Layout.fits(225, 160, 225, 160, 128, 0, 1));
        assertTrue(Layout.fits(225, 160, 225, 160, 154, 0, 1));
        assertFalse(Layout.fits(225, 160, 225, 160, 155, 0, 1));
        assertFalse(Layout.fits(224, 160, 225, 160, 128, 0, 1));
    }

    @Test
    public void longStatusTextSoaksUpTheList() {
        // 至少留一行：262 高时 listBottom - 7 要 >= 12；状态行折到 22 行就不行了
        assertFalse(Layout.fits(235, 262, 235, 262, 221, Layout.SIDE_FIELDS_H, 22));
        assertTrue(Layout.fits(235, 262, 235, 262, 221, Layout.SIDE_FIELDS_H, 21));
    }

    @Test
    public void bothPagesShareTheSameListGridStart() {
        // 上传页的列表起点与主界面同一条线（不让开「顶部那行进度」）——
        // 背景框画在 listTop - 1，正好压住左栏第一格（「全局同步」）的上边缘
        int listTop = Layout.contentTop() + Layout.ROW_TOP;
        assertEquals(7, listTop);
        // 具体数：240 高、一行状态 → listBottom 220，(220-7)/12 = 17 行 → 7 + 204 = 211。
        // 不能写 assertEquals(rowsBottom(...), rowsBottomFrom(...))——rowsBottom 就是这么转调的
        assertEquals(211, Layout.rowsBottom(240, 1));
        assertEquals(211, Layout.rowsBottomFrom(listTop, 240, 1));
        // 换成上传页口径（列表下方多一句进度）只是少一行，仍落在整格上：209-7=202 → 16 行 → 199
        assertEquals(0, (Layout.rowsBottomFrom(listTop, 240, 2) - listTop) % Layout.ROW_H);
        assertEquals(199, Layout.rowsBottom(240, 2));
        assertEquals(199, Layout.rowsBottomFrom(listTop, 240, 2));
    }

    @Test
    public void pageButtonsSitRightAboveTheDividerAboveTheVolumeField() {
        // 分隔线块 = 音量输入块上方 9px（线上 4 + 线 1 + 线下 4），与整列其它分隔线同规格
        assertEquals(9, Sidebar.DIV_H);
        assertEquals(Layout.sideFieldsTop(262) - Sidebar.DIV_H, Layout.sidePageDividerTop(262));
        assertEquals(213, Layout.sidePageDividerTop(262));
        assertEquals(222, Layout.sideFieldsTop(262));
        // 翻页按钮再钉在分隔线之上，中间只留按钮自己的 1px 缝（BTN_STEP 里的那 1px）
        assertEquals(Layout.sidePageDividerTop(262) - Sidebar.BTN_STEP, Layout.sidePageBtnTop(262));
        assertEquals(192, Layout.sidePageBtnTop(262));
        // 240 高：分隔线块顶 191、按钮顶边 170
        assertEquals(191, Layout.sidePageDividerTop(240));
        assertEquals(170, Layout.sidePageBtnTop(240));
        // 191 高（分页最小高度）：输入块顶边 151、分隔线块顶 142、按钮顶边 121、底边 141
        assertEquals(151, Layout.sideFieldsTop(191));
        assertEquals(142, Layout.sidePageDividerTop(191));
        assertEquals(121, Layout.sidePageBtnTop(191));
        assertEquals(Layout.sidePageDividerTop(191), Layout.sidePageBtnTop(191) + Sidebar.BTN_H + 1);
        assertEquals(Layout.sideFieldsTop(191), Layout.sidePageDividerTop(191) + Sidebar.DIV_H);
    }

    @Test
    public void pagedLayoutFitsOnlyWhenFixedPartsPageButtonsAndFirstPageAllFit() {
        // 最高页（固定区 + 分隔线 + 勾选三键）下边界 119；翻页键顶边 = height - 70
        assertTrue(Layout.fitsPaged(235, 191, 235, 119, 1));
        assertFalse(Layout.fitsPaged(235, 190, 235, 119, 1));
        // 宽度不够与完整排版同一下限 235
        assertFalse(Layout.fitsPaged(234, 191, 235, 119, 1));
        // 页内容再高 1px 就压到翻页按钮（119 + 2 是下限，120 + 2 > 121）
        assertFalse(Layout.fitsPaged(235, 191, 235, 120, 1));
        // 状态行折太多行、右侧列表一行不剩时同样不显示
        assertFalse(Layout.fitsPaged(235, 191, 235, 119, 15));
    }
}
