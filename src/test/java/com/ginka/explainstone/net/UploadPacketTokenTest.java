package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ginka.explainstone.media.TrackId;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraftforge.fml.common.network.ByteBufUtils;

import org.junit.Test;

/**
 * 上传询问 / 回执的**关联标识**。
 *
 * <p>`confirmed` 与 `token` 都是必需字段，读不全就整包拒收——没有"尾字段读不满就退回 0"的
 * 兜底（门槛 {@code [5.0.0,6.0.0)}，整代不兼容）。兜底会把畸形包读成"没确认、无关联"，进而让上传状态机
 * 把 A 的迟到回执当成 B 的。
 *
 * <p>这个类仍然要存在，是因为"读端不崩"这条底线没有随兜底一起消失：截断的包必须变成
 * {@code malformed()} 而不是在 Netty 线程上抛异常（抛出去玩家看到的是断线）。
 */
public class UploadPacketTokenTest {

    private static final String SHA1 = "0123456789abcdef0123456789abcdef01234567";

    private static TrackId id() {
        TrackId parsed = TrackId.parseOrNull(SHA1);
        assertTrue("测试用的 sha1 必须能解析", parsed != null);
        return parsed;
    }

    // ------------------------------------------------------------------ 询问

    @Test
    public void queryRoundTripsEveryField() {
        PacketUploadQuery out = new PacketUploadQuery(id(), "歌.ogg", 1234L, true, 7);
        ByteBuf buffer = Unpooled.buffer();
        try {
            out.toBytes(buffer);
            PacketUploadQuery in = new PacketUploadQuery();
            in.fromBytes(buffer);
            assertNull(in.malformed());
            assertEquals(7, in.token());
            assertTrue(in.confirmed());
            assertEquals("歌.ogg", in.trackName());
            assertEquals(1234L, in.totalBytes());
            assertEquals(SHA1, in.rawId());
        } finally {
            buffer.release();
        }
    }

    /** 少了 token 的那一段：整包拒收，不当成 0。 */
    @Test
    public void queryWithoutTokenIsMalformed() {
        ByteBuf buffer = Unpooled.buffer();
        try {
            ByteBufUtils.writeUTF8String(buffer, SHA1);
            ByteBufUtils.writeUTF8String(buffer, "old.ogg");
            buffer.writeLong(999L);
            buffer.writeBoolean(true);

            PacketUploadQuery in = new PacketUploadQuery();
            in.fromBytes(buffer);
            assertNotNull("缺 token 必须判畸形", in.malformed());
        } finally {
            buffer.release();
        }
    }

    /** 连 confirmed 都没有的更老格式：同样整包拒收。 */
    @Test
    public void queryWithoutConfirmedIsMalformed() {
        ByteBuf buffer = Unpooled.buffer();
        try {
            ByteBufUtils.writeUTF8String(buffer, SHA1);
            ByteBufUtils.writeUTF8String(buffer, "older.ogg");
            buffer.writeLong(512L);

            PacketUploadQuery in = new PacketUploadQuery();
            in.fromBytes(buffer);
            assertNotNull(in.malformed());
        } finally {
            buffer.release();
        }
    }

    // ------------------------------------------------------------------ 回执

    @Test
    public void replyRoundTripsEveryField() {
        PacketUploadReply out = new PacketUploadReply(PacketUploadReply.DONE, "歌.ogg", 2048L, 0L)
            .token(31);
        ByteBuf buffer = Unpooled.buffer();
        try {
            out.toBytes(buffer);
            PacketUploadReply in = new PacketUploadReply();
            in.fromBytes(buffer);
            assertNull(in.malformed());
            assertEquals(31, in.token());
            assertEquals(PacketUploadReply.DONE, in.code());
            assertEquals("歌.ogg", in.text());
            assertEquals(2048L, in.firstNumber());
        } finally {
            buffer.release();
        }
    }

    /** 不发 token 的那条路：判畸形，丢这一句（上传任务按自己的超时收摊）。 */
    @Test
    public void replyWithoutTokenIsMalformed() {
        ByteBuf buffer = Unpooled.buffer();
        try {
            buffer.writeByte(PacketUploadReply.NO_SESSION);
            ByteBufUtils.writeUTF8String(buffer, "x.ogg");
            buffer.writeLong(1L);
            buffer.writeLong(2L);

            PacketUploadReply in = new PacketUploadReply();
            in.fromBytes(buffer);
            assertNotNull(in.malformed());
        } finally {
            buffer.release();
        }
    }

    /** 截断在中间（连 code 都没读全）：也必须落在 malformed 上，而不是抛出去。 */
    @Test
    public void truncatedReplyIsMalformedNotAnException() {
        ByteBuf buffer = Unpooled.buffer();
        try {
            buffer.writeByte(PacketUploadReply.DONE);
            PacketUploadReply in = new PacketUploadReply();
            in.fromBytes(buffer);
            assertNotNull(in.malformed());
        } finally {
            buffer.release();
        }
    }
}
