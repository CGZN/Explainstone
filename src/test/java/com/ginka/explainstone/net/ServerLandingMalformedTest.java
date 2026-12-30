package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.relauncher.Side;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.server.ChunkBudget;
import com.ginka.explainstone.server.ServerPackets;
import com.ginka.explainstone.server.UploadStore;
import com.mojang.authlib.GameProfile;

/**
 * **服务端入口落点的行为级契约**：畸形 C→S 包到达 `ServerPackets` 时必须整份丢弃——
 * 不建上传会话、不改任何服务端状态，同时在"畸形分支"里也要扣元数据额度（否则可无限刷 WARN）。
 *
 * <p>裸 JVM 里没有服务端与玩家：这里用 {@code Unsafe.allocateInstance} 造一个**只有身份**的
 * {@link EntityPlayerMP}（填 `GameProfile` 与 Entity 自己缓存的 UUID 字段，不跑构造器）。
 * 畸形分支只读 `player.getUniqueID()` / `player.getName()` 两处，足够验证落点行为；
 * 正规路径（要读世界）不在这组用例里。
 */
public class ServerLandingMalformedTest {

    private static final UUID PLAYER_ID = UUID.fromString("00000000-0000-0000-0000-0000000000a7");
    private static final String PLAYER_NAME = "MalformedTester";

    private EntityPlayerMP player;

    @Before
    public void setUp() throws Exception {
        PacketRouter.clearForTest();
        ServerPackets.register();
        ChunkBudget.reset();
        UploadStore.reset();
        player = fakePlayer(PLAYER_ID, PLAYER_NAME);
    }

    @After
    public void tearDown() {
        PacketRouter.clearForTest();
        ChunkBudget.reset();
        UploadStore.reset();
    }

    @Test
    public void fakePlayerOnlyProvidesIdentity() {
        // 夹具自检：畸形分支正是靠这两处拿玩家身份；它们不对的话下面几条断言就没意义
        assertEquals(PLAYER_NAME, player.getName());
        assertEquals(PLAYER_ID, player.getUniqueID());
    }

    @Test
    public void malformedUploadQueryIsDroppedAndConsumesMetaQuota() throws Exception {
        PacketRouter.ServerSink sink = PacketRouter.serverSinkForTest(PacketUploadQuery.class);
        assertNotNull("服务端落点表里没有 PacketUploadQuery", sink);
        IMessage malformed = TestMalformed.malformed(PacketUploadQuery.class);

        sink.accept(player, malformed);
        assertEquals("畸形上传询问不该建会话", 0, UploadStore.reset());

        // 每玩家每 tick 元数据额度是 8 条：上面 1 条已扣，再灌 7 条正好耗尽，下一次 allowMeta 必须为 false
        for (int i = 0; i < 7; i++) {
            sink.accept(player, TestMalformed.malformed(PacketUploadQuery.class));
        }
        assertFalse("畸形分支也要扣元数据额度（否则可以无限刷 WARN 日志）",
            ChunkBudget.allowMeta(PLAYER_ID));
    }

    @Test
    public void malformedUploadChunkIsDropped() throws Exception {
        PacketRouter.ServerSink sink = PacketRouter.serverSinkForTest(PacketUploadChunk.class);
        assertNotNull("服务端落点表里没有 PacketUploadChunk", sink);
        sink.accept(player, TestMalformed.malformed(PacketUploadChunk.class));
        assertEquals("畸形上传分片不该落盘/建会话", 0, UploadStore.reset());
    }

    @Test
    public void malformedUploadDoneIsDropped() throws Exception {
        PacketRouter.ServerSink sink = PacketRouter.serverSinkForTest(PacketUploadDone.class);
        assertNotNull("服务端落点表里没有 PacketUploadDone", sink);
        sink.accept(player, TestMalformed.malformed(PacketUploadDone.class));
        assertEquals("畸形上传收尾不该把任何东西收尾", 0, UploadStore.reset());
    }

    @Test
    public void malformedFileRequestIsDroppedAndConsumesMetaQuota() throws Exception {
        PacketRouter.ServerSink sink = PacketRouter.serverSinkForTest(PacketFileRequest.class);
        assertNotNull("服务端落点表里没有 PacketFileRequest", sink);
        sink.accept(player, TestMalformed.malformed(PacketFileRequest.class));
        assertEquals("畸形取文件请求不该动上传状态", 0, UploadStore.reset());
        // 丢弃分支只吞掉包：仍然耗掉一条元数据额度（扣法与其他畸形分支一致）
        for (int i = 0; i < 7; i++) {
            sink.accept(player, TestMalformed.malformed(PacketFileRequest.class));
        }
        assertFalse("畸形取文件请求也要扣元数据额度", ChunkBudget.allowMeta(PLAYER_ID));
    }

    @Test
    public void malformedCatalogRequestIsDropped() throws Exception {
        PacketRouter.ServerSink sink = PacketRouter.serverSinkForTest(PacketCatalogRequest.class);
        assertNotNull("服务端落点表里没有 PacketCatalogRequest", sink);
        sink.accept(player, TestMalformed.malformed(PacketCatalogRequest.class));
        assertEquals("畸形目录请求不该动上传状态", 0, UploadStore.reset());
    }

    @Test
    public void malformedSyncRequestIsDropped() throws Exception {
        PacketRouter.ServerSink sink = PacketRouter.serverSinkForTest(PacketSyncRequest.class);
        assertNotNull("服务端落点表里没有 PacketSyncRequest", sink);
        sink.accept(player, TestMalformed.malformed(PacketSyncRequest.class));
        assertEquals("畸形对账请求不该动上传状态", 0, UploadStore.reset());
    }

    @Test
    public void malformedClientHelloIsDroppedAndConsumesMetaQuota() throws Exception {
        PacketRouter.ServerSink sink = PacketRouter.serverSinkForTest(PacketClientHello.class);
        assertNotNull("服务端落点表里没有 PacketClientHello", sink);
        sink.accept(player, TestMalformed.malformed(PacketClientHello.class));
        assertEquals("畸形 client hello 不该建上传会话", 0, UploadStore.reset());

        // 元数据窗口每玩家每 tick 8 条：上面 1 条已扣，再灌 7 条正好耗尽
        for (int i = 0; i < 7; i++) {
            sink.accept(player, TestMalformed.malformed(PacketClientHello.class));
        }
        assertFalse("畸形 client hello 也要扣元数据额度", ChunkBudget.allowMeta(PLAYER_ID));
    }

    /**
     * 覆盖契约：带 {@code malformed} 字段的每条 C→S 包都要有落点畸形用例；没法在裸 JVM 里跑落点的
     * 必须列进 {@code withoutLandingTest} 并写清原因；其余包由反射确认确实没有 malformed 字段。
     * 将来给某条包加了 malformed 字段却忘了补落点用例，这里当场红。
     */
    @Test
    public void everyMalformedServerPacketHasALandingTest() {
        Set<String> withLandingTest = new HashSet<String>(Arrays.asList(
            "PacketClientHello", "PacketCatalogRequest", "PacketUploadQuery",
            "PacketUploadChunk", "PacketUploadDone", "PacketFileRequest",
            "PacketSyncRequest"));
        // PacketSpeakerAction 的畸形分支要回一条 PacketRejected（走 ModNetwork.sendTo），
        // 裸 JVM 没有 FML 通道；解码层由 PacketDecodeFuzzTest / PacketTruncationTest 钉住，
        // 落点行为归实机验收。
        Set<String> withoutLandingTest = new HashSet<String>(Arrays.asList("PacketSpeakerAction"));
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            if (entry.side != Side.SERVER) {
                continue;
            }
            String name = entry.type.getSimpleName();
            if (TestMalformed.hasMalformedField(entry.type)) {
                assertTrue(name + " 带 malformed 字段，却没有落点畸形用例（或未声明无法脱游戏测试的原因）",
                    withLandingTest.contains(name) || withoutLandingTest.contains(name));
            } else {
                assertFalse(name + " 没有 malformed 字段，不该出现在落点畸形用例名单里",
                    withLandingTest.contains(name) || withoutLandingTest.contains(name));
            }
        }
    }

    /**
     * 造一个**只有身份**的 EntityPlayerMP：{@code Unsafe.allocateInstance} 不跑构造器，
     * 再把层次结构里所有 `GameProfile` 字段填上同一份 profile、所有 `UUID` 字段填上同一个 id
     * （{@code getUniqueID()} 读的是 1.12.2 Entity 自己缓存的 UUID，不从 profile 现算）。
     */
    private static EntityPlayerMP fakePlayer(UUID id, String name) throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocate = unsafe.getClass().getMethod("allocateInstance", Class.class);
        EntityPlayerMP instance = (EntityPlayerMP) allocate.invoke(unsafe, EntityPlayerMP.class);

        GameProfile profile = new GameProfile(id, name);
        boolean profileSet = false;
        boolean uuidSet = false;
        for (Class<?> type = EntityPlayerMP.class; type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (field.getType() == GameProfile.class) {
                    field.setAccessible(true);
                    field.set(instance, profile);
                    profileSet = true;
                } else if (field.getType() == UUID.class) {
                    // 1.12.2 的 Entity#getUniqueID() 读的是自己缓存的 UUID 字段（不是从 GameProfile 现算），
                    // 所以除了 profile 还要把层次结构里的 UUID 字段一并填上
                    field.setAccessible(true);
                    field.set(instance, id);
                    uuidSet = true;
                }
            }
        }
        if (!profileSet || !uuidSet) {
            throw new AssertionError("EntityPlayerMP 层次结构里缺少 GameProfile / UUID 字段，测试夹具需要更新");
        }
        return instance;
    }
}
