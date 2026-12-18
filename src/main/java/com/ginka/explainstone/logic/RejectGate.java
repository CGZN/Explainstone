package com.ginka.explainstone.logic;

/**
 * 拒收回包的目标关联：{@code PacketRejected} 只带原因码与细节，没有坐标。
 *
 * <p>客户端每发出一条可能被拒收的操作包（{@code PacketSpeakerAction} 里的改列表 / 播放 /
 * 音量 / 范围 / 模式等），把目标方块坐标记在这里；收到 {@code PacketRejected} 时只有当前打开
 * 的界面坐标与它相同才更新界面状态行 / 回滚缺失项。否则会出现"对着 A 方块的操作被拒，
 * 却把刚打开的 B 方块界面回滚了"——回包本身没有坐标，界面只能靠"我最近一次发的是哪块"来认。
 *
 * <p>不加协议字段是有意的：{@code PacketRejected} 的线格式属于已定协议（协议号 4，门槛
 * {@code [6.2.2,7.0.0)}），为一条只影响状态行归属的提示把整代协议号 +1 不划算；前端这一个
 * 最近目标的关联已经覆盖正常路径（同一时刻只有一只手在点界面/敲命令）。
 *
 * <p>纯逻辑、无依赖，可直接单测；客户端主线程调用，换世界/断线时 {@link #reset()}。
 */
public final class RejectGate {

    private static boolean hasTarget;
    private static long lastTarget;

    private RejectGate() {
    }

    /** 记下刚发出的操作包目标（{@code BlockPos#toLong()}）。 */
    public static synchronized void noteActionSent(long pos) {
        hasTarget = true;
        lastTarget = pos;
    }

    /** 这条拒收是不是针对当前界面的目标：发过操作且最近一次的目标正是它。 */
    public static synchronized boolean accepts(long screenPos) {
        return hasTarget && lastTarget == screenPos;
    }

    /** 换世界 / 断线：上一个连接的记录作废。 */
    public static synchronized void reset() {
        hasTarget = false;
        lastTarget = 0L;
    }
}
