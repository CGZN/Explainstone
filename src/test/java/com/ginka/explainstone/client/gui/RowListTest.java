package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 列表滚动与命中的四条算术。
 *
 * <p>这四条各自对应一种"看不出来但很难用"的 bug：滚过头（列表空着其实还有歌）、
 * 列表变短后不夹（绘制从越界处开始）、鼠标落在行间空隙却命中了某行、滚轮方向反。
 */
public class RowListTest {

    @Test
    public void maxScrollIsZeroWhenEverythingFits() {
        assertEquals(0, RowList.maxScroll(10, 10));
        assertEquals(0, RowList.maxScroll(3, 10));
        assertEquals(2, RowList.maxScroll(12, 10));
    }

    @Test
    public void scrollIsClampedAfterListShrinks() {
        // 删到只剩一屏：原来滚到 5，必须回到 0
        assertEquals(0, RowList.clampScroll(5, 8, 10));
        assertEquals(2, RowList.clampScroll(9, 12, 10));
        // 负数也夹回 0（滚轮向上多滚几格时会到）
        assertEquals(0, RowList.clampScroll(-3, 12, 10));
    }

    @Test
    public void indexAtMapsMouseToVisibleRow() {
        // ROW_H = 12：listTop 之后第 0~11 像素是第一行
        assertEquals(0, RowList.indexAt(100, 100, 0, 5));
        assertEquals(0, RowList.indexAt(111, 100, 0, 5));
        assertEquals(1, RowList.indexAt(112, 100, 0, 5));
        // 有滚动时加上 scroll：scroll=2 时，第 4 行在 y = listTop + (4-2)*12
        assertEquals(4, RowList.indexAt(124, 100, 2, 5));
        // 越过最后一行、或落在第一行上方
        assertEquals(-1, RowList.indexAt(200, 100, 0, 5));
        assertEquals(-1, RowList.indexAt(50, 100, 0, 5));
        assertEquals(-1, RowList.indexAt(100, 100, 0, 0));
    }

    @Test
    public void wheelMovesOneRowAndClamps() {
        // delta > 0 = 向下滚（内容上移，scroll 减）
        assertEquals(0, RowList.wheel(1, 1, 12, 10));
        assertEquals(1, RowList.wheel(2, 1, 12, 10));
        // 已经在顶：向下滚不动
        assertEquals(0, RowList.wheel(0, 1, 12, 10));
        // 到底了继续向上滚（delta < 0）：仍停在 maxScroll = 2
        assertEquals(2, RowList.wheel(2, -1, 12, 10));
    }
}
