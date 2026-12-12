package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import org.junit.Test;

/**
 * {@link PacketServerHello} 的三个字段与"读不全怎么办"。
 *
 * <p>这个类只钉三件事：三个 int 原样往返、等级被夹在 0–4、截断的包不抛异常。
 * 包里没有"服务端能力位"——门槛 {@code [5.0.0,6.0.0)} 保证对端认识 id 27/28。
 */
public class PacketServerHelloTest {

    @Test
    public void roundTripKeepsThreeFields() {
        PacketServerHello out = new PacketServerHello(Protocol.PROTOCOL_VERSION, 3,
            Protocol.SESSION_NONE);
        ByteBuf buffer = Unpooled.buffer();
        try {
            out.toBytes(buffer);
            PacketServerHello in = new PacketServerHello();
            in.fromBytes(buffer);
            assertEquals(Protocol.PROTOCOL_VERSION, in.protocolVersion());
            assertEquals(3, in.opLevel());
            assertEquals(Protocol.SESSION_NONE, in.sessionId());
            assertTrue(in.isOp());
        } finally {
            buffer.release();
        }
    }

    /** 线上只有三个 int（12 字节）：多一点就说明"能力位"没删干净。 */
    @Test
    public void wireIsTwelveBytes() {
        ByteBuf buffer = Unpooled.buffer();
        try {
            new PacketServerHello(Protocol.PROTOCOL_VERSION, 0, Protocol.SESSION_NONE).toBytes(buffer);
            assertEquals(12, buffer.writerIndex());
        } finally {
            buffer.release();
        }
    }

    /** 等级越界一律夹回 0–4：负数等级不能算 OP。 */
    @Test
    public void levelIsClamped() {
        assertEquals(0, new PacketServerHello(Protocol.PROTOCOL_VERSION, -3, Protocol.SESSION_NONE)
            .opLevel());
        assertEquals(4, new PacketServerHello(Protocol.PROTOCOL_VERSION, 9, Protocol.SESSION_NONE)
            .opLevel());
        assertFalse(new PacketServerHello(Protocol.PROTOCOL_VERSION, 1, Protocol.SESSION_NONE).isOp());
    }

    /** 截断的包读成"什么都不知道"，不抛（抛在 Netty 线程上 = 断线）。 */
    @Test
    public void truncatedPacketReadsAsUnknown() {
        ByteBuf buffer = Unpooled.buffer();
        try {
            buffer.writeInt(Protocol.PROTOCOL_VERSION);
            PacketServerHello in = new PacketServerHello();
            in.fromBytes(buffer);
            assertEquals(0, in.protocolVersion());
            assertEquals(Protocol.SESSION_NONE, in.sessionId());
            assertFalse(in.isOp());
        } finally {
            buffer.release();
        }
    }
}
