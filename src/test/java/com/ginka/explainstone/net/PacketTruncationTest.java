package com.ginka.explainstone.net;

import static org.junit.Assert.assertNotNull;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import org.junit.Test;

import com.ginka.explainstone.media.TrackId;

import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 截断的包必须在解析阶段被判畸形，**不能在 Netty 线程上抛**。
 *
 * <p>为什么值得单测：{@code fromBytes} 抛出去的异常会被 Netty 当成"这条连接坏了"直接断开，
 * 玩家看到的是掉线而不是"这一包不算"。C→S 这一侧原来有四个包（对账请求、上传分片、上传收尾、
 * 取文件请求）和 S→C 的文件分片没有守卫，镜像方向（状态快照/列表/目录批次）早就有了。
 *
 * <p>做法是把正常编码出来的字节切短一段再解析：只要守卫在，就只会得到 {@code malformed}。
 */
public class PacketTruncationTest {

    private static final TrackId ID = TrackId.parseOrNull(
        "0123456789abcdef0123456789abcdef01234567");

    private static ByteBuf encoded(IMessage message) {
        ByteBuf buffer = Unpooled.buffer();
        message.toBytes(buffer);
        return buffer;
    }

    private static ByteBuf cut(IMessage message, int keepBytes) {
        ByteBuf full = encoded(message);
        return full.copy(0, Math.min(keepBytes, full.writerIndex()));
    }

    @Test
    public void truncatedSyncRequestIsMalformed() {
        PacketSyncRequest packet = new PacketSyncRequest(new BlockPos(1, 64, 2), 7, 1234L);
        PacketSyncRequest parsed = new PacketSyncRequest();
        parsed.fromBytes(cut(packet, 10));
        assertNotNull("对账请求读不满 20 字节就该判畸形", parsed.malformed());
    }

    @Test
    public void truncatedUploadChunkIsMalformed() {
        PacketUploadChunk packet = new PacketUploadChunk(ID, 3, new byte[100]);
        PacketUploadChunk parsed = new PacketUploadChunk();
        // 去掉尾部 5 字节：长度前缀仍说 100，实际只剩 95
        parsed.fromBytes(cut(packet, encoded(packet).writerIndex() - 5));
        assertNotNull("分片数据不足就该判畸形", parsed.malformed());
    }

    @Test
    public void truncatedUploadDoneIsMalformed() {
        PacketUploadDone parsed = new PacketUploadDone();
        parsed.fromBytes(cut(new PacketUploadDone(ID), 3));
        assertNotNull("编号读不出来就该判畸形", parsed.malformed());
    }

    @Test
    public void truncatedFileRequestIsMalformed() {
        PacketFileRequest packet = new PacketFileRequest(ID, 5);
        PacketFileRequest parsed = new PacketFileRequest();
        parsed.fromBytes(cut(packet, 3));
        assertNotNull("编号/片号读不全就该判畸形", parsed.malformed());
    }

    @Test
    public void truncatedFileChunkIsMalformed() {
        PacketFileChunk packet = new PacketFileChunk(ID, 4096L, 1, new byte[100]);
        PacketFileChunk parsed = new PacketFileChunk();
        parsed.fromBytes(cut(packet, encoded(packet).writerIndex() - 5));
        assertNotNull("分片数据不足就该判畸形", parsed.malformed());
    }
}
