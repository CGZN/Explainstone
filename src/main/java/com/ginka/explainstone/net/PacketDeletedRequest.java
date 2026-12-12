package com.ginka.explainstone.net;


import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 客户端 → 服务端：**把删除账本再给我一份**（id 28）。
 *
 * <p>不带任何字段：账本按玩家无关，问的人只是"我这份可能旧了"。
 *
 * <p>什么时候问（都在客户端，见 {@code DeletedMirror}）：**握手确认服务端会这个包之后**、打开上传页、
 * 点某一行上传、点「重扫本地文件」、{@code /es reload}。10 秒一次的推送是服务端的节奏，
 * 这几种是"我马上要用，不等下一拍"。
 *
 * <p>**请求本身不阻塞界面**：发送在客户端自己的单线程后台里做（{@code DeletedMirror.request}），
 * 主线程只记一个节流时间戳。
 *
 * <p><b>不必问"对端会不会这个包"</b>：能连上的对端一定是 5.0.0 及以上（FML 的门槛），
 * 它的判别器表里必有 28（决策 BZ）。
 */
public class PacketDeletedRequest implements IMessage {

    public PacketDeletedRequest() {
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // 没有字段
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        // 没有字段
    }
}
