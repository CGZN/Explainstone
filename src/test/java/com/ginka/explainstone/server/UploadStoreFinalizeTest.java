package com.ginka.explainstone.server;

import com.ginka.explainstone.media.TestOggPages;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.net.PacketUploadReply;

import net.minecraft.entity.player.EntityPlayerMP;

/**
 * 上传收尾搬到后台后的两段纯逻辑：
 * <ol>
 *   <li>{@link UploadStore#finalizeUploadFile}：页头校验 → 移动 → 解析编码 / 时长，失败清残片；</li>
 *   <li>{@link CatalogStore#registerUploadedKnown}：主线程用后台预解析好的 facts 登记，不再读盘；</li>
 *   <li>{@link UploadStore#applyFinalized}：旧代次丢弃且不扣在途字节、成功登记释放配额、NAME_TAKEN 删未登记实体、
 *       ALREADY_PRESENT 保留被引用实体。</li>
 * </ol>
 */
public class UploadStoreFinalizeTest {

    private static final String HEX_A = "1111111111111111111111111111111111111111";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    @BeforeClass
    public static void setUp() throws Exception {
        root = CONFIG.root();
    }

    private static final UploadStore.PlayerFinder OFFLINE_PLAYER_FINDER = new UploadStore.PlayerFinder() {
        @Override
        public EntityPlayerMP find(UUID uuid) {
            return null;
        }
    };

    @After
    public void afterEach() {
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        UploadStore.reset();
    }

    @AfterClass
    public static void tearDown() {
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        UploadStore.reset();
        CatalogStore.reset();
    }

    /** 一页最小 Vorbis：采样率 44100、granule = 44100×5 → 时长 5000ms（与 RestoreDurationTest 同构）。 */
    private static byte[] vorbisPage5s() {
        byte[] bytes = new byte[58];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;
        bytes[5] = 0x02;
        long granule = 44100L * 5L;
        for (int i = 0; i < 8; i++) {
            bytes[6 + i] = (byte) (granule >>> (8 * i));
        }
        bytes[14] = 1;
        bytes[26] = 1;
        bytes[27] = 30;
        bytes[28] = 1;
        byte[] magic = "vorbis".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, bytes, 29, magic.length);
        bytes[39] = 2;
        bytes[40] = (byte) 44100;
        bytes[41] = (byte) (44100 >>> 8);
        bytes[42] = (byte) (44100 >>> 16);
        bytes[43] = (byte) (44100 >>> 24);
        bytes[56] = (byte) 0xB8;
        bytes[57] = 1;
        return TestOggPages.seal(bytes);
    }

    private static File workDir() {
        File dir = new File(root, "finalize-work");
        dir.mkdirs();
        return dir;
    }

    @Test
    public void finalizeMovesValidOggAndParsesFacts() throws Exception {
        File dir = workDir();
        byte[] page = vorbisPage5s();
        File part = new File(dir, "a.part");
        Files.write(part.toPath(), page);
        File target = new File(dir, "store-a.ogg");

        UploadStore.FileResult result = UploadStore.finalizeUploadFile(part, target, page.length);

        assertEquals(UploadStore.FINALIZE_OK, result.outcome);
        assertFalse("残片应已移动走", part.isFile());
        assertTrue(target.isFile());
        assertEquals(page.length, target.length());
        assertEquals(Codec.VORBIS, result.codec);
        assertEquals(5000L, result.durationMs);
    }

    /**
     * 移动成功后长度不符（盘满 / 配额 / 网络盘截断）：半截实体不能留在 store/ 里被当成完整曲目，
     * 必须删掉 target 并把 "truncated" 原因交回调用方。
     */
    @Test
    public void finalizeDeletesTruncatedTargetAfterMove() throws Exception {
        File dir = workDir();
        byte[] page = vorbisPage5s();
        File part = new File(dir, "d.part");
        Files.write(part.toPath(), page);
        File target = new File(dir, "store-d.ogg");

        UploadStore.FileResult result = UploadStore.finalizeUploadFile(part, target, page.length + 10L);

        assertEquals(UploadStore.FINALIZE_IO_ERROR, result.outcome);
        assertFalse("截断的实体不能留在 store/ 里", target.isFile());
        assertFalse("临时文件同样清掉", part.isFile());
        assertTrue("错误原因要保留 truncated 字样",
            result.error != null && result.error.getMessage().contains("truncated"));
    }

    @Test
    public void finalizeRejectsNotOggAndDeletesPart() throws Exception {
        File dir = workDir();
        File part = new File(dir, "b.part");
        Files.write(part.toPath(), new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        File target = new File(dir, "store-b.ogg");

        UploadStore.FileResult result = UploadStore.finalizeUploadFile(part, target, 8L);

        assertEquals(UploadStore.FINALIZE_NOT_OGG, result.outcome);
        assertFalse("不合格的上传残片必须删掉", part.isFile());
        assertFalse("不合格内容不能落成实体", target.isFile());
    }

    @Test
    public void finalizeReusesExistingSameSizeEntity() throws Exception {
        File dir = workDir();
        byte[] page = vorbisPage5s();
        File target = new File(dir, "store-c.ogg");
        Files.write(target.toPath(), page);
        File part = new File(dir, "c.part");
        Files.write(part.toPath(), page);

        UploadStore.FileResult result = UploadStore.finalizeUploadFile(part, target, page.length);

        assertEquals(UploadStore.FINALIZE_OK, result.outcome);
        assertFalse("内容已在实体上：临时文件丢弃", part.isFile());
        assertTrue(target.isFile());
        assertEquals(5000L, result.durationMs);
    }

    @Test
    public void registerUploadedKnownTrustsFactsWithoutDiskRead() throws Exception {
        clean();
        TrackId id = TrackId.parseOrNull(HEX_A);
        // 盘上故意没有 store/<id>.ogg：若实现仍去读文件，时长会变成 0 / 编码变成 UNKNOWN
        CatalogStore.registerUploadedKnown(id, "known.ogg", 1234L, "alice", "uuid-a", 1L,
            true, Codec.OPUS, 4321L);

        TrackEntry entry = null;
        for (TrackEntry candidate : CatalogStore.entries()) {
            if (candidate.id().equals(id)) {
                entry = candidate;
            }
        }
        assertTrue("条目应已登记", entry != null);
        assertEquals(4321L, entry.durationMs());
        assertEquals(Codec.OPUS, entry.codec());
        assertTrue("预解析结果进缓存：同步入口不读盘也能认", CatalogStore.syncDurationFromFile("known.ogg"));
    }

    // ------------------------------------------------------------------ applyFinalized（主线程登记）

    private static int uploadEpoch() throws Exception {
        Field field = UploadStore.class.getDeclaredField("uploadEpoch");
        field.setAccessible(true);
        return field.getInt(null);
    }

    private static long finalizingBytes() throws Exception {
        Field field = UploadStore.class.getDeclaredField("finalizingBytes");
        field.setAccessible(true);
        return field.getLong(null);
    }

    private static void setFinalizingBytes(long value) throws Exception {
        Field field = UploadStore.class.getDeclaredField("finalizingBytes");
        field.setAccessible(true);
        field.setLong(null, value);
    }

    @SuppressWarnings("unchecked")
    private static void enqueueFinalized(int epoch, TrackId id, String name, long totalBytes,
                                         String playerName, UUID uuid, long addedAt,
                                         boolean fresh, int token, File part, File target,
                                         int outcome, long durationMs) throws Exception {
        Class<?> jobClass = Class.forName("com.ginka.explainstone.server.UploadStore$FinalizeJob");
        Constructor<?> jobCtor = jobClass.getDeclaredConstructor(int.class, TrackId.class,
            String.class, long.class, String.class, UUID.class, long.class, boolean.class,
            int.class, File.class, File.class);
        jobCtor.setAccessible(true);
        Object job = jobCtor.newInstance(Integer.valueOf(epoch), id, name, Long.valueOf(totalBytes),
            playerName, uuid, Long.valueOf(addedAt), Boolean.valueOf(fresh), Integer.valueOf(token),
            part, target);
        Class<?> finalizedClass =
            Class.forName("com.ginka.explainstone.server.UploadStore$Finalized");
        Constructor<?> finalizedCtor = finalizedClass.getDeclaredConstructor(jobClass,
            UploadStore.FileResult.class);
        finalizedCtor.setAccessible(true);
        Object finalized = finalizedCtor.newInstance(job,
            new UploadStore.FileResult(outcome, Codec.VORBIS, durationMs, null));
        Field queueField = UploadStore.class.getDeclaredField("FINISHED");
        queueField.setAccessible(true);
        ((Queue<Object>) queueField.get(null)).add(finalized);
    }

    private static TrackEntry entryOf(String name) {
        for (TrackEntry entry : CatalogStore.entries()) {
            if (entry.name().equals(name)) {
                return entry;
            }
        }
        return null;
    }

    @Test
    public void applyFinalizedDropsStaleEpochAndKeepsFinalizingBytes() throws Exception {
        clean();
        UploadStore.setPlayerFinderForTest(OFFLINE_PLAYER_FINDER);
        UploadStore.reset();
        int epoch = uploadEpoch();
        setFinalizingBytes(200L);

        TrackId id = TrackId.of("3333333333333333333333333333333333333333");
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        target.getParentFile().mkdirs();
        Files.write(target.toPath(), vorbisPage5s());
        enqueueFinalized(epoch - 1, id, "stale.ogg", 58L, "alice", UUID.randomUUID(), 1L,
            true, 1, new File(CatalogStore.audioDir(), "stale.part"), target,
            UploadStore.FINALIZE_OK, 5000L);

        UploadStore.tick();

        org.junit.Assert.assertEquals("旧代次结果不能从新世界的在途计数里扣字节",
            200L, finalizingBytes());
        org.junit.Assert.assertNull("旧代次结果不登记进新世界", entryOf("stale.ogg"));
        org.junit.Assert.assertTrue("旧代次结果不删盘上文件", target.isFile());
        WriteQueue.flushAndWait(5000L);
    }

    @Test
    public void applyFinalizedRegistersUnknownFactsAndReleasesQuota() throws Exception {
        clean();
        UploadStore.setPlayerFinderForTest(OFFLINE_PLAYER_FINDER);
        UploadStore.reset();
        int epoch = uploadEpoch();
        setFinalizingBytes(58L);

        TrackId id = TrackId.of("4444444444444444444444444444444444444444");
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        target.getParentFile().mkdirs();
        byte[] page = vorbisPage5s();
        Files.write(target.toPath(), page);
        enqueueFinalized(epoch, id, "fresh.ogg", page.length, "alice", UUID.randomUUID(), 123L,
            true, 5, new File(CatalogStore.audioDir(), "fresh.part"), target,
            UploadStore.FINALIZE_OK, 5000L);

        UploadStore.tick();

        org.junit.Assert.assertEquals("收尾完成后在途字节归零", 0L, finalizingBytes());
        TrackEntry entry = entryOf("fresh.ogg");
        org.junit.Assert.assertNotNull("主线程应把后台预解析的 facts 登记进索引", entry);
        org.junit.Assert.assertEquals(5000L, entry.durationMs());
        org.junit.Assert.assertEquals(Codec.VORBIS, entry.codec());
        WriteQueue.flushAndWait(5000L);
    }

    @Test
    public void applyFinalizedNameTakenDeletesUnregisteredEntityAndKeepsMapping() throws Exception {
        clean();
        UploadStore.setPlayerFinderForTest(OFFLINE_PLAYER_FINDER);
        UploadStore.reset();
        int epoch = uploadEpoch();

        TrackId owner = TrackId.of("5555555555555555555555555555555555555555");
        org.junit.Assert.assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogStore.registerUploadedKnown(owner, "taken.ogg", 10L, "bob", "uuid-b", 1L,
                true, Codec.VORBIS, 5000L));

        TrackId late = TrackId.of("6666666666666666666666666666666666666666");
        File target = new File(CatalogStore.audioDir(), late.hex() + ".ogg");
        target.getParentFile().mkdirs();
        byte[] page = vorbisPage5s();
        Files.write(target.toPath(), page);
        setFinalizingBytes(page.length);
        enqueueFinalized(epoch, late, "taken.ogg", page.length, "alice", UUID.randomUUID(), 2L,
            true, 6, new File(CatalogStore.audioDir(), "late.part"), target,
            UploadStore.FINALIZE_OK, 5000L);

        UploadStore.tick();

        org.junit.Assert.assertFalse("NAME_TAKEN 且这份内容没登记上：实体必须删掉",
            target.isFile());
        org.junit.Assert.assertFalse(CatalogStore.containsId(late));
        org.junit.Assert.assertNotNull("原名字映射保持不变", entryOf("taken.ogg"));
        org.junit.Assert.assertEquals(owner, entryOf("taken.ogg").id());
        org.junit.Assert.assertEquals(0L, finalizingBytes());
        WriteQueue.flushAndWait(5000L);
    }

    @Test
    public void applyFinalizedAlreadyPresentKeepsReferencedEntityAndRepliesDuplicateOtherName()
        throws Exception {
        clean();
        UploadStore.setPlayerFinderForTest(OFFLINE_PLAYER_FINDER);
        UploadStore.reset();
        int epoch = uploadEpoch();

        TrackId existing = TrackId.of("7777777777777777777777777777777777777777");
        org.junit.Assert.assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogStore.registerUploadedKnown(existing, "orig.ogg", 58L, "bob", "uuid-b", 1L,
                true, Codec.VORBIS, 5000L));
        byte[] page = vorbisPage5s();
        File target = new File(CatalogStore.audioDir(), existing.hex() + ".ogg");
        target.getParentFile().mkdirs();
        Files.write(target.toPath(), page);
        setFinalizingBytes(page.length);
        enqueueFinalized(epoch, existing, "another-name.ogg", page.length, "alice",
            UUID.randomUUID(), 2L, true, 7, new File(CatalogStore.audioDir(), "dup.part"),
            target, UploadStore.FINALIZE_OK, 5000L);
        final AtomicInteger code = new AtomicInteger(-1);
        final AtomicReference<String> text = new AtomicReference<String>();
        final AtomicInteger token = new AtomicInteger(-1);
        UploadStore.setReplySinkForTest(new UploadStore.ReplySink() {
            @Override
            public void send(EntityPlayerMP player, PacketUploadReply reply, int value) {
                code.set(reply.code());
                text.set(reply.text());
                token.set(value);
            }
        });

        UploadStore.tick();

        org.junit.Assert.assertTrue("同一内容已在索引（被 orig.ogg 引用）：实体不能删",
            target.isFile());
        org.junit.Assert.assertNotNull(entryOf("orig.ogg"));
        org.junit.Assert.assertNull("同内容换名不登记新名字", entryOf("another-name.ogg"));
        org.junit.Assert.assertEquals("不能回 DONE 造成假成功",
            PacketUploadReply.DUPLICATE_OTHER_NAME, code.get());
        org.junit.Assert.assertEquals("回执文案要告诉客户端已有名字", "orig.ogg", text.get());
        org.junit.Assert.assertEquals(7, token.get());
        org.junit.Assert.assertEquals(0L, finalizingBytes());
        WriteQueue.flushAndWait(5000L);
    }

    @Test
    public void applyFinalizedAlreadyPresentSameNameRepliesDuplicate() throws Exception {
        clean();
        UploadStore.setPlayerFinderForTest(OFFLINE_PLAYER_FINDER);
        UploadStore.reset();
        int epoch = uploadEpoch();

        TrackId existing = TrackId.of("8888888888888888888888888888888888888888");
        org.junit.Assert.assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogStore.registerUploadedKnown(existing, "same.ogg", 58L, "bob", "uuid-b", 1L,
                true, Codec.VORBIS, 5000L));
        byte[] page = vorbisPage5s();
        File target = new File(CatalogStore.audioDir(), existing.hex() + ".ogg");
        target.getParentFile().mkdirs();
        Files.write(target.toPath(), page);
        setFinalizingBytes(page.length);
        enqueueFinalized(epoch, existing, "same.ogg", page.length, "alice",
            UUID.randomUUID(), 2L, true, 8, new File(CatalogStore.audioDir(), "dup2.part"),
            target, UploadStore.FINALIZE_OK, 5000L);
        final AtomicInteger code = new AtomicInteger(-1);
        final AtomicReference<String> text = new AtomicReference<String>();
        UploadStore.setReplySinkForTest(new UploadStore.ReplySink() {
            @Override
            public void send(EntityPlayerMP player, PacketUploadReply reply, int value) {
                code.set(reply.code());
                text.set(reply.text());
            }
        });

        UploadStore.tick();

        org.junit.Assert.assertEquals(PacketUploadReply.DUPLICATE, code.get());
        org.junit.Assert.assertEquals("same.ogg", text.get());
        org.junit.Assert.assertNotNull(entryOf("same.ogg"));
        org.junit.Assert.assertTrue("被引用实体保留", target.isFile());
        org.junit.Assert.assertEquals(0L, finalizingBytes());
        WriteQueue.flushAndWait(5000L);
    }

    private static void clean() {
        CatalogStore.reset();
        File dir = new File(root, Explainstone.MODID);
        deleteTree(dir);
        dir.mkdirs();
    }

    private static void deleteTree(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isDirectory()) {
                    deleteTree(file);
                }
                file.delete();
            }
        }
        dir.delete();
    }
}
