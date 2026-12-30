package com.ginka.explainstone.client.gui;

/**
 * **两页共用的几何**：竖排标题列、左栏宽度、右侧内容区矩形、左栏底部的输入框、底部状态行与列表下沿。
 *
 * <p>全部是纯算术、不碰渲染，所以能单测。只算状态行、或让两页各写一套
 * {@code listTop/listBottom} 都解决不了"改一处忘一处"，所以版面算术都收到这里。
 *
 * <p><b>几条版面口径</b>：
 * <ol>
 *   <li><b>上边缘对齐</b>：左栏第一格与右侧内容区从同一条线（{@link #SIDE_TOP}）开始，
 *       列表行的网格再往下让 1px，让列表边框正好压在那条线上（{@link #ROW_TOP}）。</li>
 *   <li><b>输入框在左栏底部</b>：音量 / 范围钉在左栏最下面，所以右侧只剩"状态行 + 列表"，
 *       {@link #listBottom} 不需要给输入框让位。</li>
 *   <li><b>标题在最左一列竖排</b>（{@link #TITLE_W}），两页的最小宽度都含这一列；列表背景框
 *       只包住整数行（{@link #rowsBottom}），底部不留只有底色的空行。</li>
 *   <li><b>标题是整串旋转 270°</b>（见 {@link VerticalTitle#draw}），所以顶部没有标题带：
 *       {@link #SIDE_TOP} = {@link #PAD}，四条边一样宽。</li>
 *   <li><b>输入框的宽扣掉 {@link #FIELD_FRAME}</b>：{@code GuiTextField} 会在 width 之外
 *       多画一圈 1px 边框，不扣就比按钮的右边缘多伸出去 1～2px。</li>
 * </ol>
 *
 * <p>自底向上分配（右侧）：底部先让给状态行，剩下的才是列表；状态行折成多行时向上长，列表跟着让。
 */
public final class Layout {

    private Layout() {
    }

    /** 页面四周的留白。 */
    public static final int PAD = 6;

    /** 竖排标题列宽：旋转后占一个字高（9px）+ 3px 与左栏的间隙。 */
    public static final int TITLE_W = 12;

    /** 左栏宽（与 {@link Sidebar#WIDTH} 同值；两处必须一致，{@link #contentLeft()} 靠它）。 */
    public static final int SIDE_W = Sidebar.WIDTH;

    /** 折行文本的行距（右侧内容区，9px 默认字体）。 */
    public static final int LINE_H = 11;
    /** 列表行高。 */
    public static final int ROW_H = 12;

    /**
     * 左栏第一格与右侧内容区的**公共顶边**：从这里往下才是内容。
     *
     * <p>等于 {@link #PAD}：标题挪成最左边一列竖排后，顶部不再有横排标题占着，
     * 于是上留白与下留白（输入框 / 状态行贴住 {@code height - PAD}）一样宽。
     */
    public static final int SIDE_TOP = PAD;

    /**
     * 列表行的网格比内容区顶边再让出的 1px。
     *
     * <p>列表背景框画在 {@code listTop-1}（边框占 1px）；让这一行，边框的上边就正好落在
     * {@link #SIDE_TOP} 上，与左栏第一格的上边缘齐平。不让的话框会高出 1px，看起来两栏没对齐。
     */
    public static final int ROW_TOP = 1;

    /** 左栏底部输入框的高度：原版 {@code GuiTextField} 的 16px。 */
    public static final int SIDE_FIELD_H = 16;
    /** 两个输入框之间的缝。 */
    public static final int SIDE_FIELD_GAP = 2;
    /**
     * 输入框左边留给标签（「音量」/「范围」）的宽。
     *
     * <p>按 9px 原版字体下最宽的英文标签算："Volume" 33px，留 3px 缝 → 36。
     * 中文「音量」18px 也在里面，标签与输入框不会叠在一起。
     */
    public static final int SIDE_LABEL_W = 36;
    /**
     * 输入框右边缘要多让出来的 2px。
     *
     * <p>两件事各占 1px：
     * <ol>
     *   <li>{@code GuiTextField} 在自己的 {@code width} **之外**还要画一圈 1px 边框
     *       （{@code drawRect(x - 1, y - 1, x + width + 1, y + height + 1, …)}）；</li>
     *   <li>按钮贴图最外那一列是**纯黑**（{@code u=199}），在深色背景上看不见——也就是说按钮
     *       "看得见的右边缘"比它的盒子小 1px，分隔线也是按这一条收的（见 {@link Sidebar#DIV_INSET_X}）。</li>
     * </ol>
     *
     * <p>不扣就是"输入框比按钮伸出去一截"。
     */
    public static final int FIELD_FRAME = 2;
    /** 输入框自身的宽：列宽减掉标签，再减掉上面那 2px。 */
    public static final int SIDE_FIELD_W = SIDE_W - SIDE_LABEL_W - FIELD_FRAME;
    /** 两个输入框连缝一共占的高度。 */
    public static final int SIDE_FIELDS_H = 2 * SIDE_FIELD_H + SIDE_FIELD_GAP;
    /** 页内容与翻页按钮之间至少要留的空白。 */
    public static final int SIDE_PAGE_CONTENT_GAP = 2;

    /** 竖排标题的左边：贴着界面最左边（只让出通用留白）。 */
    public static int titleLeft() {
        return PAD;
    }

    /** 左栏的左边：整列让开竖排标题那一列。 */
    public static int sideLeft() {
        return PAD + TITLE_W;
    }

    /** 右侧内容区的左边界（标题列 + 左栏 + 两侧留白）。 */
    public static int contentLeft() {
        return sideLeft() + SIDE_W + PAD;
    }

    /** 右侧内容区的宽度。 */
    public static int contentWidth(int width) {
        return width - contentLeft() - PAD;
    }

    /** 右侧内容区的顶边（与左栏第一格同一条线）。 */
    public static int contentTop() {
        return SIDE_TOP;
    }

    /** 左栏底部输入块的上边界：整块贴着页底（下边缘在 {@code height - PAD}）。 */
    public static int sideFieldsTop(int height) {
        return height - PAD - SIDE_FIELDS_H;
    }

    /**
     * 第 {@code index} 个输入框（0 = 音量，1 = 范围）的顶边。
     *
     * @param height 界面高度（左栏贴底，所以它要随时算）
     */
    public static int sideFieldY(int height, int index) {
        return sideFieldsTop(height) + index * (SIDE_FIELD_H + SIDE_FIELD_GAP);
    }

    /**
     * 分页时翻页按钮与音量输入块之间那条分组线的占位块顶边。
     *
     * <p>与整列其它分隔线同规格：块高 {@link Sidebar#DIV_H}（线上 4px + 线 1px + 线下 4px），
     * 正下方就是音量输入块（{@link #sideFieldsTop}），线本身由 {@link Sidebar#dividerAt}
     * 画在块顶 + 4px 处。
     */
    public static int sidePageDividerTop(int height) {
        return sideFieldsTop(height) - Sidebar.DIV_H;
    }

    /**
     * 翻页按钮的顶边：钉在音量输入块上方那条分组线之上（只在左栏分页时用）。
     *
     * <p>按钮底边与分隔线块顶之间仍留 {@link Sidebar#BTN_STEP} 里的那 1px 缝（与整列相邻按钮
     * 之间的缝一致）；按钮高同整列按钮（{@link Sidebar#BTN_H}）。
     */
    public static int sidePageBtnTop(int height) {
        return sidePageDividerTop(height) - Sidebar.BTN_STEP;
    }

    /** 状态行**最后一行**的顶边：右侧没有输入框了，贴着底边。 */
    public static int statusLastTop(int height) {
        return height - 14;
    }

    /** 状态行折成 {@code lines} 行时第一行的顶边（最后一行固定在 {@link #statusLastTop}）。 */
    public static int statusTop(int height, int lines) {
        return statusLastTop(height) - (Math.max(1, lines) - 1) * LINE_H;
    }

    /** 列表下沿：状态行之上留 6px。 */
    public static int listBottom(int height, int statusLines) {
        return statusTop(height, statusLines) - 6;
    }

    /** 列表一共能放几行（至少 1）。 */
    public static int visibleRows(int height, int statusLines) {
        return Math.max(1, (listBottom(height, statusLines) - (contentTop() + ROW_TOP)) / ROW_H);
    }

    /**
     * 列表背景框的**下边界**：最后一行网格的底边，不是 {@link #listBottom}。
     *
     * <p>为什么单列一个：{@code listBottom - listTop} 一般除不尽 {@link #ROW_H}
     * （例如 262 高、一行状态时 (242 − 7) ÷ 12 余 7px），
     * 背景框若一直画到 {@code listBottom}，底下就多出一条**只有底色、没有任何内容**的地方——
     * 7px 与 12px 的行高看起来就是"多了一行空的"。
     *
     * <p>点击 / 滚动的命中范围也跟着用这个值，否则空白那一条点下去还会切换列表里不存在的行。
     */
    public static int rowsBottom(int height, int statusLines) {
        return rowsBottomFrom(contentTop() + ROW_TOP, height, statusLines);
    }

    /**
     * 同上，但列表的起点由调用方给。
     *
     * <p>两页的起点是同一条线（{@link #contentTop()} + {@link #ROW_TOP}），所以页面
     * 一般直接用 {@link #rowsBottom}；这个重载留给"列表不从内容区顶边开始"的页面与单测。
     */
    public static int rowsBottomFrom(int listTop, int height, int statusLines) {
        int rows = Math.max(1, (listBottom(height, statusLines) - listTop) / ROW_H);
        return listTop + rows * ROW_H;
    }

    /**
     * 这个尺寸还排得下吗：下限、左栏排得完（且不与底部输入框叠上）、列表至少留一行。
     *
     * <p>三件事都要问，因为它们的失效方式不同：左栏排不完会盖住底部输入框，状态行放不下会压到
     * 列表，列表没行就整页只剩框。
     *
     * @param sideBottom 左栏按钮列的下边界（{@link Sidebar#bottom()}）
     * @param sideFields 左栏底部输入块的高度（{@link #SIDE_FIELDS_H}；没有输入框的页传 0）
     */
    public static boolean fits(int width, int height, int minWidth, int minHeight,
                               int sideBottom, int sideFields, int statusLines) {
        if (width < minWidth || height < minHeight) {
            return false;
        }
        int sideLimit = sideFields > 0 ? sideFieldsTop(height) : height - PAD;
        if (sideBottom > sideLimit) {
            return false;
        }
        return listBottom(height, statusLines) - (contentTop() + ROW_TOP) >= ROW_H;
    }

    /**
     * 分页排版时这个尺寸还排得下吗。
     *
     * <p>要求：宽度不小于下限；最高那一页的内容下边界与翻页按钮之间至少留
     * {@link #SIDE_PAGE_CONTENT_GAP}（翻页按钮自己又钉在底部输入块上方的分隔线上，见
     * {@link #sidePageBtnTop}）；右侧列表至少留一行（与 {@link #fits} 同一口径）。
     *
     * @param sideContentBottom 分页时最高的那一页内容的下边界（固定区 + 分隔线 + 最高的那组按钮）
     */
    public static boolean fitsPaged(int width, int height, int minWidth,
                                    int sideContentBottom, int statusLines) {
        if (width < minWidth) {
            return false;
        }
        if (sideContentBottom + SIDE_PAGE_CONTENT_GAP > sidePageBtnTop(height)) {
            return false;
        }
        return listBottom(height, statusLines) - (contentTop() + ROW_TOP) >= ROW_H;
    }
}
