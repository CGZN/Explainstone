package com.ginka.explainstone.client.gui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * **左侧按钮列**：一行一个按钮、若干条分隔线，位置全部在这一类里算好。
 *
 * <p><b>为什么不直接在界面里摆</b>：两页共用同一套左栏，摆法一模一样。写两遍的下场是
 * 改一处漏一处——旧布局就是这样把按钮列的下边界和 {@code initGui} 的步进写成了两份，后来
 * 加一个按钮，状态行立刻压上去。
 *
 * <p><b>整列与游戏自带界面同尺寸</b>：按钮高 20、字号 9px（原版默认字体），与 Esc 菜单的按钮
 * 同大，界面直接用 {@code GuiButton} 画。列宽 98：三连按钮等分成三格、每格 32，中文两字（18px）
 * 与英文 "Pause"（30px）都放得下且不碰边；"重新扫描本地歌曲" 这类整行标签也放得下。
 * 音量 / 范围两个框的右边缘与整列按钮齐平，见 {@link Layout}。
 *
 * <p><b>这一层不碰渲染也不碰 MC</b>：它只产出 {@link Slot}（x/y/宽/高/文案/id），界面按 slot
 * 建 {@code GuiButton}、画分隔线。因此布局算术可以单测，且改版式不必动界面代码。
 */
public final class Sidebar {

    /** 列宽。两侧留白见 {@link Layout#contentLeft()}。 */
    public static final int WIDTH = 98;
    /** 按钮高：原版 {@code GuiButton} 贴图就是 20 高，与 Esc 菜单按钮同高。 */
    public static final int BTN_H = 20;
    /** 按钮步进：20 + 1px 缝，按钮之间看得出是两格而不是一整块。 */
    public static final int BTN_STEP = BTN_H + 1;
    /** 分隔线占的高度（线 1px + 上下各 4px 空白）。 */
    public static final int DIV_H = 9;
    /**
     * 分隔线两端各收 1px。
     *
     * <p>按钮贴图最外那一列是纯黑（{@code u=0} / {@code u=199}），在深色背景上根本看不见——
     * 也就是说按钮"看得见的边缘"比按钮盒子小 1px。线要停在看得见的边缘上，否则会朝两边各探出
     * 1px，看着比按钮长。
     */
    public static final int DIV_INSET_X = 1;
    /**
     * 分隔线的颜色：淡白（30%）。
     *
     * <p>线本身已经是最细的 1px（再细就没有了），所以"更细"只能靠**更淡**来做：0x66（40%）
     * 在深背景上像一条实边，压到 0x4D 才是"一条很轻的界"。
     */
    public static final int DIV_COLOR = 0x4DFFFFFF;
    /** 三连按钮之间的缝。 */
    public static final int ROW3_GAP = 1;
    /**
     * 三连里每一格的宽：{@code (98 - 2×1) / 3 = 32}，三格加两条缝正好 98。
     *
     * <p>**不能**写死更小：英文 "Pause" 在 9px 字号下宽 30px，格宽至少 32 才左右都不碰边。
     * 列宽刚好除尽，三格等宽、不再需要"最后一格吃掉余数"。
     */
    public static final int ROW3_W = (WIDTH - 2 * ROW3_GAP) / 3;
    /** 两连（翻页）按钮之间的缝：列宽 98 为偶数，2px 缝让两格都取 48、外沿仍与整列齐平。 */
    public static final int ROW2_GAP = 2;
    /**
     * 两连里每格的宽：{@code (98 - 2) / 2 = 48}，两格等宽，外沿与整列按钮齐平。
     *
     * <p>为什么缝是 2px 而不是 {@link #ROW3_GAP} 的 1px：98 减 1 是奇数，两格无法等宽；
     * 取 2px 缝两格各 48 才真正等大小。
     */
    public static final int ROW2_W = (WIDTH - ROW2_GAP) / 2;
    /** 分隔线离上一格底边的距离。 */
    private static final int DIV_INSET = 4;

    public enum Kind {
        /** 一个按钮（占满列宽或三连里的一格）。 */
        BUTTON,
        /** 一条横线：分组用。 */
        DIVIDER
    }

    /** 排好的一格。按钮读 {@code id/label}，分隔线只读 {@code y}。 */
    public static final class Slot {

        public final Kind kind;
        public final int id;
        public final String label;
        public final int x;
        public final int y;
        public final int w;
        public final int h;

        Slot(Kind kind, int id, String label, int x, int y, int w, int h) {
            this.kind = kind;
            this.id = id;
            this.label = label;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }

        public boolean isButton() {
            return kind == Kind.BUTTON;
        }
    }

    private final int left;
    private final int top;
    private final List<Slot> slots = new ArrayList<Slot>();
    /** 下一个格子的顶边。 */
    private int cursor;

    public Sidebar(int left, int top) {
        this.left = left;
        this.top = top;
        this.cursor = top;
    }

    /** 一列的第一格顶边：右侧内容区的上边缘要与它对齐（见 {@link Layout#contentTop()}）。 */
    public int top() {
        return top;
    }

    /** 一列的左边缘（取值来自 {@link Layout#sideLeft()} = {@code PAD + TITLE_W}，留给"左边缘对齐"的判定用）。 */
    public int left() {
        return left;
    }

    /** 一个占满列宽的按钮。 */
    public Sidebar button(int id, String label) {
        slots.add(new Slot(Kind.BUTTON, id, label, left, cursor, WIDTH, BTN_H));
        cursor += BTN_STEP;
        return this;
    }

    /**
     * 三连按钮（播放 / 暂停 / 停止那种）：**铺满整列**，三格等宽、只有 1px 的缝。
     *
     * <p>为什么三连而不是三行：这三件事是同一个动作的三个方向，摆在一行才看得出是一组；
     * 两字中文（18px）与英文 "Pause"（30px）在 32 宽里都放得下。
     *
     * <p>右端按"列宽减去已用的两格与两条缝"收尾，而不是三格都直接用 {@link #ROW3_W}：
     * 万一以后列宽除不尽，最后一格吃掉余数，右边缘仍与其它按钮齐平。
     */
    public Sidebar row3(int id1, String label1, int id2, String label2, int id3, String label3) {
        int x1 = left;
        int x2 = left + ROW3_W + ROW3_GAP;
        int x3 = left + 2 * (ROW3_W + ROW3_GAP);
        int w3 = left + WIDTH - x3;
        slots.add(new Slot(Kind.BUTTON, id1, label1, x1, cursor, ROW3_W, BTN_H));
        slots.add(new Slot(Kind.BUTTON, id2, label2, x2, cursor, ROW3_W, BTN_H));
        slots.add(new Slot(Kind.BUTTON, id3, label3, x3, cursor, w3, BTN_H));
        cursor += BTN_STEP;
        return this;
    }

    /**
     * 两连按钮（翻页用）：**铺满整列**、两格等宽，钉在调用方给的 {@code y} 上。
     *
     * <p>与 {@link #row3} 的区别：它不在纵向流里（不推进 {@code cursor}），
     * 因为翻页按钮要贴在左栏底部音量输入框上方，而不是跟着按钮列往下排。
     * 两格外沿分别对齐整列左 / 右边缘（即「全局刷新」按钮的左 / 右边缘）。
     */
    public Sidebar row2At(int y, int id1, String label1, int id2, String label2) {
        int x1 = left;
        int x2 = left + ROW2_W + ROW2_GAP;
        int w2 = left + WIDTH - x2;
        slots.add(new Slot(Kind.BUTTON, id1, label1, x1, y, ROW2_W, BTN_H));
        slots.add(new Slot(Kind.BUTTON, id2, label2, x2, y, w2, BTN_H));
        return this;
    }

    /**
     * 一条分组线：**和按钮看得见的边缘一样长**（两端各让掉 {@link #DIV_INSET_X}）。
     *
     * <p>1px 高、极淡的白（见 {@link #DIV_COLOR}）：它只用来分组，不该比按钮更抢眼。
     */
    public Sidebar divider() {
        dividerAt(cursor);
        cursor += DIV_H;
        return this;
    }

    /**
     * 一条钉在指定高度上的分组线：样式与占位与 {@link #divider()} 完全一致（块高 {@link #DIV_H}：
     * 线上 4px、线 1px、线下 4px 空白），但不推进 {@code cursor}。
     *
     * <p>给分页时「翻页按钮与音量输入框之间」那条线用：它钉在底部输入块上方，
     * 不在纵向流里，线画在块顶 + 4px 处。
     *
     * @param blockTop 分隔线占位块（{@link #DIV_H} 高）的顶边
     */
    public Sidebar dividerAt(int blockTop) {
        slots.add(new Slot(Kind.DIVIDER, -1, null,
            left + DIV_INSET_X, blockTop + DIV_INSET, WIDTH - 2 * DIV_INSET_X, 1));
        return this;
    }

    public List<Slot> slots() {
        return Collections.unmodifiableList(slots);
    }

    /**
     * 整列的下边界（最下面那一格的底边）。
     *
     * <p>取所有格子 {@code y + h} 的最大值，**不是** {@code cursor}：cursor 停在下一次可以放
     * 东西的位置（最后一项之后又多走了一步），拿它当底边会让"刚好放得下"的窗口被判成放不下。
     */
    public int bottom() {
        int bottom = 0;
        for (Slot slot : slots) {
            bottom = Math.max(bottom, slot.y + slot.h);
        }
        return bottom == 0 ? cursor : bottom;
    }
}
