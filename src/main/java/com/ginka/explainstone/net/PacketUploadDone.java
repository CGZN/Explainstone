package com.ginka.explainstone.net;

import com.ginka.explainstone.media.TrackId;

import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 客户端 → 服务端：**片发完了，收尾**（id 11）。
 *
 * <p>为什么要显式这一步，而不是"收到最后一片就自动登记"：服务端只该在客户端**确认发完**之后
 * 才复核摘要并登记。少了这一步，"最后一片丢了"会被当成"传完了"——而那时 {@code UploadSession}
 * 自己知道字节数不够（{@code SHORT}），但服务端没有机会主动问一句。
 */
public class PacketUploadDone implements IMessage {

    private String id = "";
    /** 解析阶段判定为畸形（null = 正常）。 */
    private String malformed;

    public PacketUploadDone() {
    }

    public PacketUploadDone(TrackId id) {
        this.id = id == null ? "" : id.hex();
    }

    public TrackId trackId() {
        return TrackId.parseOrNull(id);
    }

    public String rawId() {
        return id;
    }

    public String malformed() {
        return malformed;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        if (buffer.readableBytes() < 1) {
            malformed = "包头不足";
            return;
        }
        try {
            id = ByteBufUtils.readUTF8String(buffer);
        } catch (RuntimeException e) {
            malformed = "编号读不出来";
        }
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, id);
    }
}
