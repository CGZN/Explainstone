package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.client.ClientPackets;
import com.ginka.explainstone.server.ServerPackets;

/**
 * 注册流程的冒烟测试：**照表把 21 条注册进通道，不许抛**。
 *
 * <p>为什么值得专门测：{@code ModNetwork.init()} 在 {@code preInit} 里跑，那里抛异常等于游戏
 * 起不来——而"起不来"是玩家/服主唯一无法自己绕过的事故。5.0.0 又把"每条包一个 handler 类"
 * 换成了"两个 handler 实例按判别器复用同一个"，这正是 {@code SimpleNetworkWrapper} 允许但
 * 少有人用的写法，所以在这里把它跑一遍。
 *
 * <p>落点（{@code PacketRouter} 的两张表）由 {@code ClientPackets}/{@code ServerPackets}.register()
 * 分别登记，同一个时机调用。**只钉 {@code channel()} 非空的话，0 条落点也是绿的**，所以这里
 * 连落点一起钉。
 *
 * <p>在裸 JVM 里能跑，是因为这条路径只碰 {@code NetworkRegistry} 的静态表：
 * {@code newSimpleChannel} 建一张新表，{@code registerMessage} 往两张判别器表里放条目，
 * 都不需要 Forge 的加载器、事件总线或客户端环境。
 */
public class PacketRegistrationTest {

    @Before
    public void clearBefore() {
        PacketRouter.clearForTest();
    }

    @After
    public void clearAfter() {
        PacketRouter.clearForTest();
    }

    @Test
    public void initRegistersEveryPacket() {
        // 同一个 JVM 里别的用例可能已经登记过落点：先清表，断言才有意义
        PacketRouter.clearForTest();
        ModNetwork.init();
        ClientPackets.register();
        ServerPackets.register();
        assertNotNull("注册完之后通道必须可用", ModNetwork.channel());
        // **只钉通道非空的话，0 条注册也是绿的**：这里按方向各钉一批落点
        assertTrue("S→C：方块状态快照", PacketRouter.hasClientSink(PacketSpeakerState.class));
        assertTrue("S→C：曲目列表批次", PacketRouter.hasClientSink(PacketSpeakerList.class));
        assertTrue("S→C：目录批次", PacketRouter.hasClientSink(PacketCatalogDigest.class));
        assertTrue("S→C：文件分片", PacketRouter.hasClientSink(PacketFileChunk.class));
        assertTrue("C→S：方块动作", PacketRouter.hasServerSink(PacketSpeakerAction.class));
        assertTrue("C→S：上传询问", PacketRouter.hasServerSink(PacketUploadQuery.class));
        assertTrue("C→S：上传分片", PacketRouter.hasServerSink(PacketUploadChunk.class));
        assertTrue("C→S：取文件请求", PacketRouter.hasServerSink(PacketFileRequest.class));
        // 总数也要对上：漏登记一条在这里就红（21 = 11 条 S→C + 10 条 C→S）
        assertEquals("落点总数应等于包表条数", PacketIds.ENTRIES.length,
            PacketRouter.clientSinkCount() + PacketRouter.serverSinkCount());
    }
}
