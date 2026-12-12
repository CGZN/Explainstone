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
        // 6（留白）+ 12（竖排标题列）+ 65（左栏）+ 6（留白）
        assertEquals(89, Layout.contentLeft());
        assertEquals(190 - 89 - 6, Layout.contentWidth(190));
        assertEquals(480 - 89 - 6, Layout.contentWidth(480));
    }

    @Test
    public void verticalTitleColumnSitsLeftOfTheSidebar() {
        // 标题贴最左边，左栏让开一列（4.3.4）
        assertEquals(Layout.PAD, Layout.titleLeft());
        // 具体数而不是再写一遍公式：公式由实现自己保证，测试要钉的是"结果是不是这个位置"
        assertEquals(18, Layout.sideLeft());
        // 标题列宽够放一个全角字（旋转后占一个字高），左栏仍在留白之内
        assertTrue(Layout.TITLE_W >= 9);
        // 整串旋转后按页面高度截断，没有"能排几个字"这回事
    }

    @Test
    public void contentTopIsTheSidebarTop() {
        // 左侧第一格与右侧内容区从同一条线开始（4.3.1 的"上边缘对齐"）
        assertEquals(Layout.SIDE_TOP, Layout.contentTop());
        // 标题是最左边一列，顶部没有标题带，上留白与下留白同为 PAD
        assertEquals(Layout.PAD, Layout.contentTop());
        // 列表行的网格再让 1px，边框才压在那条线上
        assertEquals(1, Layout.ROW_TOP);
    }

    @Test
    public void sideFieldsHugTheBottomOfTheColumn() {
        // 最后一行输入框的下边缘正好在 height-6
        assertEquals(216, Layout.sideFieldY(222, 1) + Layout.SIDE_FIELD_H);
        assertEquals(190, Layout.sideFieldsTop(222));
        // 第二行在第一行下面隔 2px：190 + 12 + 2 = 204
        assertEquals(204, Layout.sideFieldY(222, 1));
        // 窗口长高时整块跟着往下走，不留在半空：240 高时下边缘仍是 height-6
        assertEquals(234, Layout.sideFieldY(240, 1) + Layout.SIDE_FIELD_H);
    }

    @Test
    public void sideFieldRightEdgeMatchesTheButtons() {
        // 标签 + 框宽 + 2px（GuiTextField 那圈外框 1px + 贴图最外一列的纯黑 1px）= 列宽：
        // 框的右边缘与「新增音频文件」**看得见的**右边缘齐平
        // 17（标签）+ 46（框）+ 2（外框）= 65（列宽）
        assertEquals(65, Layout.SIDE_W);
        assertEquals(46, Layout.SIDE_FIELD_W);
        assertEquals(Layout.SIDE_W,
            Layout.SIDE_LABEL_W + Layout.SIDE_FIELD_W + Layout.FIELD_FRAME);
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
        assertEquals(Layout.statusTop(240, 1), Layout.statusTop(240, 0));
        assertEquals(Layout.statusTop(240, 1), Layout.statusTop(240, -3));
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
        // 左栏 9 格 + 3 条线从 6 起到 170，输入块上沿 190：留 20px 不叠
        int sideBottom = Layout.SIDE_TOP + 8 * Sidebar.BTN_STEP + 3 * Sidebar.DIV_H + Sidebar.BTN_H;
        assertEquals(170, sideBottom);
        // 最小宽度 190 + 12（竖排标题列）= 202
        assertTrue(Layout.fits(202, 222, 202, 222, sideBottom, Layout.SIDE_FIELDS_H, 1));
        // 再窄 1px、再矮 1px 都不行
        assertFalse(Layout.fits(201, 222, 202, 222, sideBottom, Layout.SIDE_FIELDS_H, 1));
        assertFalse(Layout.fits(202, 221, 202, 222, sideBottom, Layout.SIDE_FIELDS_H, 1));
    }

    @Test
    public void sideColumnMustLeaveRoomForTheFields() {
        // 多一个按钮就会压到「音量」那一行：190 是输入块的上沿（数值见上面那组），191 就是重叠
        assertTrue(Layout.fits(202, 222, 202, 222, 190, Layout.SIDE_FIELDS_H, 1));
        assertFalse(Layout.fits(202, 222, 202, 222, 191, Layout.SIDE_FIELDS_H, 1));
    }

    @Test
    public void uploadPageHasNoSideFields() {
        // 左栏到 99，页高 160：154 是"贴底"的极限；最小宽度 180 + 12 = 192
        assertTrue(Layout.fits(192, 160, 192, 160, 99, 0, 1));
        assertTrue(Layout.fits(192, 160, 192, 160, 154, 0, 1));
        assertFalse(Layout.fits(192, 160, 192, 160, 155, 0, 1));
        assertFalse(Layout.fits(191, 160, 192, 160, 99, 0, 1));
    }

    @Test
    public void longStatusTextSoaksUpTheList() {
        // 至少留一行：listBottom - 7 >= 12。222 高时状态行折到 18 行就不行了
        assertFalse(Layout.fits(202, 222, 202, 222, 170, Layout.SIDE_FIELDS_H, 18));
        assertTrue(Layout.fits(202, 222, 202, 222, 170, Layout.SIDE_FIELDS_H, 17));
    }

    @Test
    public void bothPagesShareTheSameListGridStart() {
        // 上传页的列表起点与主界面同一条线（不让开「顶部那行进度」）——
        // 背景框画在 listTop - 1，正好压住左栏第一格（「全局同步」）的上边缘
        int listTop = Layout.contentTop() + Layout.ROW_TOP;
        assertEquals(7, listTop);
        assertEquals(Layout.rowsBottom(240, 1), Layout.rowsBottomFrom(listTop, 240, 1));
        // 换成上传页口径（列表下方多一句进度）只是少一行，仍落在整格上
        assertEquals(0, (Layout.rowsBottomFrom(listTop, 240, 2) - listTop) % Layout.ROW_H);
        assertEquals(Layout.rowsBottom(240, 2), Layout.rowsBottomFrom(listTop, 240, 2));
    }
}
