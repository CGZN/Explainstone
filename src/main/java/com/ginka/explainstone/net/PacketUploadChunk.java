package com.ginka.explainstone.net;

import com.ginka.explainstone.media.TrackId;

import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 客户端 → 服务端：上传的第 index 片（id 10）。
 *
 * <p>分片规则与下载**共用** {@link ChunkPlan}（28KB）：同一个文件在两个方向上必须切得一模一样，
 * 否则"客户端以为的第 7 片"和"服务端以为的第 7 片"长度不同，校验永远过不去。
 *
 * <p>服务端只认"下一片"：跳号、重发、超长一律中止（见 {@code UploadSession}）。
 */
public class PacketUploadChunk implements IMessage {

    private String id = "";
    private int index;
    private byte[] data = new byte[0];
    /** 解析阶段判定为畸形（null = 正常）。畸形分片由服务端入口丢掉，等客户端自己超时。 */
    private String malformed;

    public PacketUploadChunk() {
    }

    public PacketUploadChunk(TrackId id, int index, byte[] data) {
        this.id = id == null ? "" : id.hex();
        this.index = Math.max(0, index);
        this.data = data == null ? new byte[0] : data;
    }

    public TrackId trackId() {
        return TrackId.parseOrNull(id);
    }

    public String rawId() {
        return id;
    }

    public int index() {
        return index;
    }

    public byte[] data() {
        return data;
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
            // 变长前缀说"还有 N 字节"而实际没有：读出来会抛，抛在 Netty 线程上就是断线
            malformed = "编号读不出来";
            return;
        }
        if (!buffer.isReadable(8)) {
            malformed = "字段不足";
            return;
        }
        index = Math.max(0, buffer.readInt());
        int length = buffer.readInt();
        if (length < 0 || length > ChunkPlan.CHUNK_BYTES) {
            // 越界长度当空片：宁可让会话判失败，也不在这里分配可疑大小的数组
            data = new byte[0];
            return;
        }
        if (!buffer.isReadable(length)) {
            malformed = "数据不足（声称 " + length + " 字节）";
            data = new byte[0];
            return;
        }
        data = new byte[length];
        buffer.readBytes(data);
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, id);
        buffer.writeInt(index);
        buffer.writeInt(data.length);
        buffer.writeBytes(data);
    }
}
