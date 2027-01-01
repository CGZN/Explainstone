package com.ginka.explainstone.client.gui;

/**
 * 两页列表共用的**滚动与命中算术**：可滚到第几行、滚到哪、鼠标落在第几行、滚轮走一格。
 *
 * <p>抽这一段的理由很具体：{@code SpeakerScreen} 与 {@code UploadScreen} 各自写了
 * "夹紧 scroll""用 (mouseY - listTop) / ROW_H 算行号""滚轮 ±1 再夹一次"，三处重复、
 * 而且夹紧时最容易漏一个 {@code Math.max(0, …)}——漏了的表现是"往上滚一格，列表跳到最底"。
 *
 * <p><b>只抽算术，不抽绘制</b>：两页的行长得并不一样（一页是勾选框 + 名字，另一页是八态 + 进度条），
 * 硬抽一个绘制控件会引入纯视觉的回归，而那种回归只能靠眼睛发现。
 *
 * <p>纯算术、不碰渲染（与 {@link Layout} 同一条规矩），所以能单测。
 */
final class RowList {

    private RowList() {
    }

    /** 最大能滚到第几行（0 = 一屏放得下，不用滚）。 */
    static int maxScroll(int rowCount, int visibleRows) {
        return Math.max(0, rowCount - Math.max(1, visibleRows));
    }

    /**
     * 把 {@code scroll} 夹回 {@code [0, maxScroll]}。
     *
     * <p>列表变短（删了一首 / 只剩一屏）之后必须夹：不夹的话下一次绘制会从越界处开始，
     * 表现为"列表空着，其实歌还在、只是滚过头了"。
     */
    static int clampScroll(int scroll, int rowCount, int visibleRows) {
        return Math.max(0, Math.min(maxScroll(rowCount, visibleRows), scroll));
    }

    /**
     * 鼠标在这一列的 {@code y} 落在第几个可见行上；不在任何一行返回 -1。
     *
     * <p>{@code y < listTop} 直接判不在任何一行（先挡住再算，不靠整数除法的正负号——
     * Java 向零截断会让 {@code listTop - 1} 落在第 0 个 12px 格里，返回 scroll 那一行）；
     * 结果统一判 {@code [0, rowCount)}，调用方不必再各写一遍上界。
     */
    static int indexAt(int mouseY, int listTop, int scroll, int rowCount) {
        if (rowCount <= 0 || mouseY < listTop) {
            return -1;
        }
        int index = scroll + (mouseY - listTop) / Layout.ROW_H;
        return index >= 0 && index < rowCount ? index : -1;
    }

    /**
     * 滚轮一格。
     *
     * <p>**方向约定与 {@code Mouse.getEventDWheel()} 一致**：{@code delta > 0} 是向下滚，
     * 内容整体上移一行，于是 {@code scroll} 减一；{@code delta < 0} 反过来。
     * 写反的表现是"滚轮方向与所有别的界面相反"，用户第一下就察觉得到。
     */
    static int wheel(int scroll, int delta, int rowCount, int visibleRows) {
        int step = delta > 0 ? -1 : 1;
        return clampScroll(scroll + step, rowCount, visibleRows);
    }
}
