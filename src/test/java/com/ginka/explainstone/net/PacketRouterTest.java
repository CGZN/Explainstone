package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.ginka.explainstone.client.ClientPackets;
import com.ginka.explainstone.server.ServerPackets;

import net.minecraftforge.fml.relauncher.Side;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * "每条包都有落点"的契约。
 *
 * <p>5.0.0 把 21 个包各自的 {@code static class Handler} 收成了两个通用入口 + 两张落点表
 * （{@code client.ClientPackets} / {@code server.ServerPackets}）。好处是 {@code net} 不再认识
 * 客户端类；代价是**"注册了消息"与"有人接"变成了两件事**——只做前者，症状是包发出去、对端
 * 记一行 WARN 就丢了，在线上一声不响。
 *
 * <p>所以这里把两张表都装起来，逐条对照 {@link PacketIds#ENTRIES}：方向对得上、条数对得上。
 * 加一条新包只改了表、忘了写落点，这里当场红。
 */
public class PacketRouterTest {

    /** 两张落点表是全局静态的：用例前后都清，别把登记留给别的测试类。 */
    @Before
    public void clearBefore() {
        PacketRouter.clearForTest();
    }

    @After
    public void clearAfter() {
        PacketRouter.clearForTest();
    }

    @Test
    public void everyEntryHasALandingPoint() {
        PacketRouter.clearForTest();
        ClientPackets.register();
        ServerPackets.register();
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            if (entry.side == Side.CLIENT) {
                assertTrue(entry.name() + "（S→C）没有客户端落点", PacketRouter.hasClientSink(entry.type));
            } else {
                assertTrue(entry.name() + "（C→S）没有服务端落点", PacketRouter.hasServerSink(entry.type));
            }
        }
    }

    @Test
    public void landingPointCountsMatchTheTable() {
        PacketRouter.clearForTest();
        ClientPackets.register();
        ServerPackets.register();
        int toClient = 0;
        int toServer = 0;
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            if (entry.side == Side.CLIENT) {
                toClient++;
            } else {
                toServer++;
            }
        }
        assertEquals("S→C 落点条数（多登记的不会有人调，但通常是抄错了一份）",
            toClient, PacketRouter.clientSinkCount());
        assertEquals("C→S 落点条数", toServer, PacketRouter.serverSinkCount());
    }

    /** 重复登记只会覆盖前一份（症状是"某条包静默换了处理方式"），所以两条表都必须是干净的。 */
    @Test
    public void registeringTwiceKeepsTheCount() {
        PacketRouter.clearForTest();
        ClientPackets.register();
        ClientPackets.register();
        assertEquals("重复登记不该增加条数", 11, PacketRouter.clientSinkCount());
    }
}
