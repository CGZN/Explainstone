package com.ginka.explainstone.net;

import com.ginka.explainstone.server.AdminService;

import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 客户端 → 服务端：**执行一个管理动作**（id 25）。
 *
 * <p>为什么不直接让客户端发一条 {@code /explainstone server …} 聊天命令：装了本模组的客户端会先
 * 被自己的 {@code ClientCommandHandler} 拦住，那条命令根本到不了服务端；把参数翻译成动作、走本模组
 * 通道，才能保证"带模组的客户端"与"控制台"落到同一个裁决入口（{@code AdminService}）。
 *
 * <p>包里**没有权限字段**，也永远不要加：等级由服务端按发送者现查。客户端能声明的只有"我想做什么"，
 * "我能不能做"必须由服务端回答。
 *
 * <p><b>{@code target} 是尾字段</b>（{@code delete <名字>}）：没有参数时读成空串，等于"没给"，
 * 于是 {@code delete} 因缺参数被拒，**不会误删任何东西**。同代内两端字段一致，靠 FML 门槛保证。
 *
 * <p>回话不走网络包：{@code AdminService} 直接给发送者发一条可翻译的聊天消息，服务端构造、客户端
 * 按自己的语言渲染。
 */
public class PacketAdminAction implements IMessage {

    private String actionId = "";
    /** 动作参数（眼下只有 delete 用：曲目名）；空串 = 没给。 */
    private String target = "";

    public PacketAdminAction() {
    }

    public PacketAdminAction(String actionId, String target) {
        this.actionId = actionId == null ? "" : actionId;
        this.target = target == null ? "" : target;
    }

    public String actionId() {
        return actionId;
    }

    public String target() {
        return target;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        actionId = readString(buffer);
        // 老客户端的包到这里已经读完：readString 会回空串，delete 于是被当成"没给名字"
        target = readString(buffer);
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, actionId);
        ByteBufUtils.writeUTF8String(buffer, target);
    }

    /** 读不出来就给空串：动作名空 → {@code AdminService} 回"未知动作"，不静默成功。 */
    private static String readString(ByteBuf buffer) {
        if (!buffer.isReadable()) {
            return "";
        }
        try {
            return ByteBufUtils.readUTF8String(buffer);
        } catch (RuntimeException e) {
            return "";
        }
    }
}
