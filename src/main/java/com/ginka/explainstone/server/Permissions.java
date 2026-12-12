package com.ginka.explainstone.server;

import com.ginka.explainstone.logic.AdminAction;

import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;

/**
 * 服务端的权限判定：**只回答"这个人几级"**，不决定任何具体操作。
 *
 * <p>口径与命令层一致：{@code canUseCommand(2, "explainstone")} 为真即 OP。等级取的是"能满足的
 * 最高值"，不是"恰好等于"——服务器可以用 {@code op-permission-level} 把默认值改成 3 或 4。
 *
 * <p>为什么参数是 {@link ICommandSender} 而不是玩家：命令的来源不止玩家，控制台、命令方块、RCON
 * 都要走同一套判定。它们各自实现了 {@code canUseCommand}，直接问来源本身比"是玩家就看 op 列表、
 * 否则一律放行"正确——命令方块该受它自己的等级限制。
 *
 * <p>所有需要权限的地方（命令、管理动作）都从这里取等级，不要在各处写
 * {@code player.canUseCommand} 的副本：等级口径一旦分叉，就会出现"命令能跑、方块点不开"。
 */
public final class Permissions {

    /** OP 门槛：与 {@link AdminAction#OP_LEVEL} 是同一个值，只在这里引用一次。 */
    public static final int OP_LEVEL = AdminAction.OP_LEVEL;
    /** 命令名只用来走 {@code canUseCommand} 的分支；没有对应命令也能正确判等级。 */
    private static final String COMMAND_NAME = "explainstone";

    private Permissions() {
    }

    /** 0–4；无权限得 0。 */
    public static int level(ICommandSender sender) {
        if (sender == null) {
            return 0;
        }
        for (int level = 4; level >= 1; level--) {
            if (sender.canUseCommand(level, COMMAND_NAME)) {
                return level;
            }
        }
        return 0;
    }

    /** 玩家侧的便捷入口；null 视为 0 级（离线玩家的残留引用不该被当成管理员）。 */
    public static int level(EntityPlayerMP player) {
        return player == null ? 0 : level((ICommandSender) player);
    }

    /** 够不够 OP 门槛。 */
    public static boolean isOp(ICommandSender sender) {
        return level(sender) >= OP_LEVEL;
    }

    /**
     * 审计与提示里用的名字。
     *
     * <p>非玩家来源统一记 {@code console}：控制台、命令方块、RCON 在日志里都叫这个名字有点粗，
     * 但它们共同的特征是"没有身份"，分开记反而会让 {@code grep actor=} 失效；真要区分，来源类型
     * 可以另开字段，不该塞进名字里。
     */
    public static String label(ICommandSender sender) {
        return sender instanceof EntityPlayerMP ? sender.getName() : "console";
    }
}
