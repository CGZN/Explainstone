package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.relauncher.Side;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.client.ClientPackets;
import com.ginka.explainstone.client.ClientSpeakerCache;
import com.ginka.explainstone.client.DeletedMirror;
import com.ginka.explainstone.client.FileFetcher;
import com.ginka.explainstone.client.Uploader;

/**
 * **客户端落点的行为级契约**：畸形包到达 `ClientPackets` 时必须整份丢弃、不改任何客户端状态，
 * 而且不能因为"退出流程里 Minecraft 实例已经不在"而抛异常（G.6 的"落点零断言"）。
 *
 * <p>与 {@code PacketTruncationTest}（只测解析结果）不同：这里登记真实的落点表，把截断解析出来的
 * 畸形对象**直接交给落点**（绕过 {@code Minecraft.addScheduledTask} 的调度，见
 * {@link PacketRouter#clientSinkForTest}），前后比对可观察状态。
 *
 * <p>`PacketCatalogDigest` 的畸形分支是**故意不丢**的（解析时已把 total 退化为 ANNOUNCE，
 * `ClientCatalog.accept` 要按"服务端有新版"去重问一次），所以不列入"状态不变"这组。
 */
public class ClientLandingMalformedTest {

    private static final BlockPos POS = new BlockPos(1, 64, 2);

    @Before
    public void setUp() {
        PacketRouter.clearForTest();
        ClientPackets.register();
        Uploader.reset();
        FileFetcher.reset();
        ClientSpeakerCache.clear();
        DeletedMirror.reset();
    }

    @After
    public void tearDown() {
        PacketRouter.clearForTest();
        Uploader.reset();
        FileFetcher.reset();
        ClientSpeakerCache.clear();
        DeletedMirror.reset();
    }

    /** 这些字段是客户端可观察状态里与这组落点相关的全部：任何一项变了都说明畸形包被采用了。 */
    private static String observableState() {
        return "uploaderBusy=" + Uploader.isBusy()
            + "|uploaderName=" + Uploader.currentName()
            + "|uploaderQueued=" + Uploader.queuedCount()
            + "|uploaderProgress=" + Uploader.progressPercent()
            + "|fetcherActive=" + FileFetcher.isActive("demo.ogg")
            + "|speakerSnapshot=" + ClientSpeakerCache.get(POS)
            + "|deletedVersion=" + DeletedMirror.version()
            + "|deletedSize=" + DeletedMirror.size();
    }

    private static void assertDropped(Class<? extends IMessage> type) throws Exception {
        IMessage malformed = TestMalformed.malformed(type);
        assertNotNull("应能截出畸形 " + type.getSimpleName(), malformed);
        PacketRouter.ClientSink sink = PacketRouter.clientSinkForTest(type);
        assertNotNull("客户端落点表里没有 " + type.getSimpleName(), sink);

        String before = observableState();
        sink.accept(malformed);
        assertEquals(type.getSimpleName() + " 的畸形包不该改客户端状态", before, observableState());
    }

    @Test
    public void malformedSpeakerStateIsDropped() throws Exception {
        assertDropped(PacketSpeakerState.class);
    }

    @Test
    public void malformedSpeakerListIsDropped() throws Exception {
        assertDropped(PacketSpeakerList.class);
    }

    @Test
    public void malformedFileChunkIsDropped() throws Exception {
        assertDropped(PacketFileChunk.class);
    }

    @Test
    public void malformedOpenSpeakerIsDropped() throws Exception {
        assertDropped(PacketOpenSpeaker.class);
    }

    @Test
    public void malformedPlaylistCommittedIsDropped() throws Exception {
        assertDropped(PacketPlaylistCommitted.class);
    }

    @Test
    public void malformedSyncStateIsDropped() throws Exception {
        assertDropped(PacketSyncState.class);
    }

    @Test
    public void malformedUploadReplyIsDropped() throws Exception {
        assertDropped(PacketUploadReply.class);
    }

    /** 删除账本的版本 -1 = 解析时判定超限/畸形：客户端必须保留手上那份，版本与条数都不动。 */
    @Test
    public void negativeVersionDeletedListIsDropped() throws Exception {
        PacketDeletedList list = new PacketDeletedList();
        setField(list, "version", Integer.valueOf(-1));
        setField(list, "ids", Collections.emptyList());
        PacketRouter.ClientSink sink = PacketRouter.clientSinkForTest(PacketDeletedList.class);
        assertNotNull("客户端落点表里没有 PacketDeletedList", sink);

        int versionBefore = DeletedMirror.version();
        int sizeBefore = DeletedMirror.size();
        sink.accept(list);
        assertEquals("版本 -1 的删除账本不该改镜像版本", versionBefore, DeletedMirror.version());
        assertEquals("版本 -1 的删除账本不该改镜像条数", sizeBefore, DeletedMirror.size());
    }

    /**
     * 覆盖契约：带 {@code malformed} 字段的每条 S→C 包都要有落点畸形用例；故意不丢或没法在裸 JVM
     * 里跑落点的必须列进 {@code withoutLandingTest} 并写清原因；其余包由反射确认确实没有 malformed 字段。
     */
    @Test
    public void everyMalformedClientPacketHasALandingTest() {
        Set<String> withLandingTest = new HashSet<String>(Arrays.asList(
            "PacketSpeakerState", "PacketSpeakerList", "PacketFileChunk",
            "PacketOpenSpeaker", "PacketPlaylistCommitted", "PacketSyncState",
            "PacketUploadReply", "PacketDeletedList"));
        // PacketCatalogDigest 的畸形分支故意不丢：解析时 total 退化成 ANNOUNCE，
        // ClientCatalog.accept 按"服务端有新版"重问一次；重问要走网络通道，裸 JVM 测不了。
        Set<String> withoutLandingTest = new HashSet<String>(Arrays.asList("PacketCatalogDigest"));
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            if (entry.side != Side.CLIENT) {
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

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
