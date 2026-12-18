package com.ginka.explainstone.net;

import com.ginka.explainstone.media.TrackId;

import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 服务端 → 客户端：id 的一份文件的第 index 片。id 13（按内容寻址；8 号已退役，不复用）。
 *
 * <p>{@code totalBytes < 0} 是"服务端也没有这个 id"的约定值——**必须回一个明确的否**，
 * 否则客户端会一直等下一片，又变成"没声音也没提示"。
 */
public class PacketFileChunk implements IMessage {

    /** 表示"服务端没有这个文件"。 */
    public static final long MISSING = -1L;

    private String id = "";
    private long totalBytes;
    private int index;
    private byte[] data = new byte[0];
    /** 解析阶段判定为畸形（null = 正常）。畸形分片由客户端入口丢掉，等下一拍重问。 */
    private String malformed;

    public PacketFileChunk() {
    }

    public PacketFileChunk(TrackId id, long totalBytes, int index, byte[] data) {
        this.id = id == null ? "" : id.hex();
        this.totalBytes = totalBytes;
        this.index = index;
        this.data = data == null ? new byte[0] : data;
    }

    /** 服务端确实没有这个 id（或读不出来）。参数是原始字符串，畸形 id 也能原样回绝。 */
    public static PacketFileChunk missing(String rawId) {
        PacketFileChunk chunk = new PacketFileChunk();
        chunk.id = rawId == null ? "" : rawId;
        chunk.totalBytes = MISSING;
        return chunk;
    }

    /** 解析后的 id；形状不合法返回 null，调用方直接丢弃。 */
    public TrackId trackId() {
        return TrackId.parseOrNull(id);
    }

    public String rawId() {
        return id;
    }

    public long totalBytes() {
        return totalBytes;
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
            malformed = "编号读不出来";
            return;
        }
        // id + total(8) + index(4) + length(4)
        if (!buffer.isReadable(16)) {
            malformed = "字段不足";
            return;
        }
        totalBytes = buffer.readLong();
        index = buffer.readInt();
        int length = buffer.readInt();
        if (length < 0 || length > ChunkPlan.CHUNK_BYTES) {
            // 越界长度按畸形丢弃：既不分配可疑大小的数组，也不让上层把空片当合法数据
            malformed = "片长度 " + length;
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
        buffer.writeLong(totalBytes);
        buffer.writeInt(index);
        buffer.writeInt(data.length);
        buffer.writeBytes(data);
    }
}
