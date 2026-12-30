package com.ginka.explainstone.logic;

/**
 * 交互 / 取数据 / 状态广播三档半径的唯一常量表（决策 DX）。
 *
 * <p>以前 8 / 48 / 64 的字面量散在方块交互、动作包、对账包、网络广播、播放扫描与命令目标选择里，
 * 改一档就要全仓搜魔数。这里只放格数与平方值，不碰游戏类，纯单测可核对彼此关系。
 */
public final class InteractionRadius {

    /** 交互 / 操作动作 / 命令选中目标的最大距离（格）。 */
    public static final int INTERACT_BLOCKS = 8;
    /** 取数据（快照 / 上报时长 / 对账）与播放扫描的最大距离（格），覆盖可听范围上限。 */
    public static final int DATA_BLOCKS = 48;
    /** 状态快照广播半径（格），覆盖可听范围上限并留余量。 */
    public static final int BROADCAST_BLOCKS = 64;

    public static final double INTERACT_DISTANCE_SQ =
        (double) INTERACT_BLOCKS * (double) INTERACT_BLOCKS;
    public static final double DATA_DISTANCE_SQ =
        (double) DATA_BLOCKS * (double) DATA_BLOCKS;
    public static final double BROADCAST_DISTANCE_SQ =
        (double) BROADCAST_BLOCKS * (double) BROADCAST_BLOCKS;

    private InteractionRadius() {
    }
}
