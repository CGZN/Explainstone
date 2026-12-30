package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.PacketUploadChunk;
import com.ginka.explainstone.net.PacketUploadDone;
import com.ginka.explainstone.net.PacketUploadQuery;
import com.ginka.explainstone.net.PacketUploadReply;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.mojang.authlib.GameProfile;

import net.minecraft.entity.player.EntityPlayerMP;

/**
 * 批 3（G.10.1 写路径幂等断言）：**执行两次 == 执行一次**。
 *
 * <p>每条写路径先执行一次、拍下可观察状态快照；再用同样输入执行第二次、拍第二份快照。
 * 快照覆盖：索引条目（id / 名字 / 字节 / 时长 / 编码）、索引版本号、曲库用量、上传配额账目、
 * 删除账本（含版本号）、`store/` 实体清单、以及三本账落盘后的内容。
 *
 * <p>这里只做断言、不改行为；发现不幂等的路径按门禁口径记录为已知缺口交 U56 处理。
 */
public class CatalogWriteIdempotencyTest {

    private static final UUID PLAYER_ID =
        UUID.fromString("00000000-0000-0000-0000-0000000000d3");

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;
    private EntityPlayerMP player;
    private final List<Integer> codes = new ArrayList<Integer>();

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        CatalogStore.setTaskQueueForTest(null);
        UploadStore.setTaskQueueForTest(null);
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.reset();
        UploadStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        ChunkBudget.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
        player = fakePlayer(PLAYER_ID, "alice");
    }

    @After
    public void tearDown() throws Exception {
        CatalogStore.setTaskQueueForTest(null);
        UploadStore.setTaskQueueForTest(null);
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        UploadStore.reset();
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        ChunkBudget.reset();
        WriteQueue.setAppendHookForTest(null);
    }

    @AfterClass
    public static void tearDownClass() {
        CatalogStore.setTaskQueueForTest(null);
        UploadStore.setTaskQueueForTest(null);
        CatalogStore.reset();
        UploadStore.reset();
    }

    // ------------------------------------------------------------------ 写路径

    @Test
    public void hashRegisterTwiceIsIdempotent() throws Exception {
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogStore.registerUploadedKnown(id, "song.ogg", page.length, "alice",
                PLAYER_ID.toString(), 1L, true, Codec.VORBIS, 5000L));
        String once = snapshot();

        assertEquals(TrackCatalog.AddResult.ALREADY_PRESENT,
            CatalogStore.registerUploadedKnown(id, "song.ogg", page.length, "alice",
                PLAYER_ID.toString(), 1L, true, Codec.VORBIS, 5000L));
        assertEquals("同一内容重复登记不得改变任何可观察状态", once, snapshot());
        assertEquals(1, CatalogStore.entries().size());
    }

    /**
     * 重复扫描登记：扫描 + 哈希登记跑完一遍后，再来一次全量重扫（`rescanNow`），
     * 已登记的同一份文件不得重复登记、不得涨索引版本，也不得多出实体。
     */
    @Test
    public void scanRegisterTwiceIsIdempotent() throws Exception {
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        write(new File(music, "song.ogg"), vorbisPage5s());
        CatalogStore.reset();

        ManualTasks.HashQueue hashes = new ManualTasks.HashQueue();
        HashPipeline.setTaskQueueForTest(hashes);
        assertTrue("首次扫描应发现新文件", CatalogStore.refreshIfChanged());
        CatalogStore.pumpHashQueue(true);
        hashes.runNext();
        CatalogStore.pumpHashQueue(true);
        assertNotNull(entryOf("song.ogg"));
        String once = snapshot();

        CatalogStore.rescanNow();
        CatalogStore.pumpHashQueue(true);
        hashes.runAll();
        CatalogStore.pumpHashQueue(true);
        assertEquals("重复扫描不得再次登记或改变任何可观察状态", once, snapshot());
        assertEquals(1, CatalogStore.size());
    }

    @Test
    public void adoptStoreTwiceIsIdempotent() throws Exception {
        cleanStore();
        File store = new File(configDir(), "store");
        write(new File(store, HEX_A + ".ogg"), vorbisPage5s());
        CatalogStore.reset();
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        runStoreAdopt(queue);
        String once = snapshot();
        assertEquals(1, CatalogStore.entries().size());

        runStoreAdopt(queue);
        assertEquals("二次认领 store 不得改变任何可观察状态", once, snapshot());
        assertEquals(1, CatalogStore.entries().size());
    }

    @Test
    public void adoptCacheTwiceIsIdempotent() throws Exception {
        cleanStore();
        File cache = new File(configDir(), "cache");
        write(new File(cache, HEX_B + ".ogg"), vorbisPage5s());
        CatalogStore.reset();
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        runCacheAdopt(queue);
        String once = snapshot();
        assertEquals(1, CatalogStore.entries().size());

        runCacheAdopt(queue);
        assertEquals("二次认领 cache 不得改变任何可观察状态", once, snapshot());
        assertEquals(1, CatalogStore.entries().size());
    }

    @Test
    public void deleteTwiceIsIdempotent() throws Exception {
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        assertTrue("空库应先建立可信基线", CatalogStore.isTrusted());
        File storeDir = CatalogStore.audioDir();
        assertTrue(storeDir.isDirectory() || storeDir.mkdirs());
        write(new File(storeDir, id.hex() + ".ogg"), page);
        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogStore.registerUploadedKnown(id, "gone.ogg", page.length, "alice",
                PLAYER_ID.toString(), 1L, true, Codec.VORBIS, 5000L));

        CatalogStore.DeleteResult first = CatalogStore.deleteTrack(id, "admin");
        assertTrue("首次删除应成功", first.ok);
        String once = snapshot();
        assertTrue(CatalogStore.deletedIds().contains(id));

        CatalogStore.DeleteResult second = CatalogStore.deleteTrack(id, "admin");
        assertFalse("已删条目再删不应再摘一次", second.ok);
        assertEquals("已删再删不得改变任何可观察状态", once, snapshot());
        assertEquals("删除账本只记一条", 1, CatalogStore.deletedIds().size());
    }

    @Test
    public void durationBackfillTwiceIsIdempotent() throws Exception {
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        File musicDir = CatalogStore.musicDir();
        assertTrue(musicDir.isDirectory() || musicDir.mkdirs());
        write(new File(musicDir, "heal.ogg"), page);
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        CatalogStore.registerUploaded(id, "heal.ogg", page.length, "alice", "uuid-a", 1L, true);
        assertTrue(CatalogStore.ensureEntity(id, "heal.ogg"));
        queue.runAll();
        CatalogStore.applyRestoredEntities();
        assertEquals(5000L, entryOf("heal.ogg").durationMs());
        assertTrue(CatalogStore.syncDurationFromFile("heal.ogg"));
        String once = snapshot();

        assertTrue(CatalogStore.syncDurationFromFile("heal.ogg"));
        assertEquals("重复时长回填不得改变任何可观察状态", once, snapshot());
    }

    @Test
    public void uploadDoneReplayIsIdempotent() throws Exception {
        CatalogStore.setTaskQueueForTest(new ManualTasks.ManualQueue());
        ManualTasks.ManualQueue uploadQueue = new ManualTasks.ManualQueue();
        UploadStore.setTaskQueueForTest(uploadQueue);
        UploadStore.setPlayerFinderForTest(new UploadStore.PlayerFinder() {
            @Override
            public EntityPlayerMP find(UUID uuid) {
                return PLAYER_ID.equals(uuid) ? player : null;
            }
        });
        UploadStore.setReplySinkForTest(new UploadStore.ReplySink() {
            @Override
            public void send(EntityPlayerMP target, PacketUploadReply reply, int token) {
                codes.add(Integer.valueOf(reply.code()));
            }
        });
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);

        UploadStore.onQuery(player, new PacketUploadQuery(id, "song.ogg", page.length, true, 1));
        pumpUpload(uploadQueue);
        assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), codes.get(0));
        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        pumpUpload(uploadQueue);
        UploadStore.onDone(player, new PacketUploadDone(id));
        assertEquals("Done 探测任务应交给注入的队列", 1, uploadQueue.size());
        pumpUpload(uploadQueue);
        assertNotNull("首次上传收尾应登记条目", entryOf("song.ogg"));
        String once = snapshot();

        // 同一会话的 Done 再投一次：会话已摘掉，只能得到"无会话"回执，不得二次登记/改账
        int before = codes.size();
        UploadStore.onDone(player, new PacketUploadDone(id));
        UploadStore.tick();
        assertEquals("重复 Done 应回一条回执", before + 1, codes.size());
        assertEquals("重复 Done 不得改变任何可观察状态", once, snapshot());
    }    @Test
    public void writeQueueCompactTwiceIsIdempotent() throws Exception {
        WriteQueue.setAppendHookForTest(null);
        WriteQueue.resetEpoch();
        Files.deleteIfExists(WriteQueue.file(WriteQueue.Kind.HISTORY).toPath());
        WriteQueue.noteBaseline(WriteQueue.Kind.HISTORY);
        WriteQueue.compact(WriteQueue.Kind.HISTORY, new Fixed(bytes("same\n")), true);
        WriteQueue.flushAndWait(5000L);
        String once = read(WriteQueue.Kind.HISTORY);
        assertEquals("same\n", once);

        WriteQueue.compact(WriteQueue.Kind.HISTORY, new Fixed(bytes("same\n")), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("同一快照重复压缩结果必须等价", once, read(WriteQueue.Kind.HISTORY));
    }

    @Test
    public void sourceChangedRollsBackEntityAndRequeues() throws Exception {
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        File source = new File(music, "changing.ogg");
        byte[] oldData = vorbisData(64, 1);
        byte[] newData = vorbisData(128, 2);
        TrackId oldId = idOf(oldData);
        write(source, oldData);
        CatalogStore.reset();
        ManualTasks.HashQueue hashes = new ManualTasks.HashQueue();
        HashPipeline.setTaskQueueForTest(hashes);
        try {
            assertTrue(CatalogStore.rescanNow().ok);
            CatalogStore.pumpHashQueue(false);
            assertEquals("应投出一个哈希任务", 1, hashes.size());
            hashes.runNext();

            write(source, newData);
            assertTrue(source.setLastModified(source.lastModified() + 5000L));
            CatalogStore.pumpHashQueue(false);

            assertEquals("源文件变化后不得登记旧结果", 0, CatalogStore.size());
            assertFalse("旧实体应被回滚删除",
                new File(CatalogStore.audioDir(), oldId.hex() + ".ogg").exists());
            assertEquals("应重新入队并投出新的哈希任务", 1, hashes.size());
            assertFalse("重新入队后队列不应空闲", CatalogStore.hashQueueIdle());

            hashes.runNext();
            CatalogStore.pumpHashQueue(false);
            assertEquals(1, CatalogStore.size());
            assertTrue("登记完成后队列应跑空", CatalogStore.hashQueueIdle());
        } finally {
            HashPipeline.setTaskQueueForTest(null);
        }
    }

    @Test
    public void notAudioRejectRollsBackEntityAndKeepsSnapshot() throws Exception {
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        File source = new File(music, "fake.ogg");
        byte[] fake = new byte[] {'I', 'D', '3', 4, 0, 0, 0, 0, 0, 0, 0, 0};
        write(source, fake);
        TrackId id = idOf(fake);
        CatalogStore.reset();
        ManualTasks.HashQueue hashes = new ManualTasks.HashQueue();
        HashPipeline.setTaskQueueForTest(hashes);
        try {
            assertTrue(CatalogStore.refreshIfChanged());
            CatalogStore.pumpHashQueue(true);
            hashes.runAll();
            CatalogStore.pumpHashQueue(true);

            assertEquals("不合格文件不得进曲库", 0, CatalogStore.size());
            assertFalse("不合格文件不得留下实体",
                new File(CatalogStore.audioDir(), id.hex() + ".ogg").exists());
            assertTrue("投放口原件应保留", source.isFile());
            String once = snapshot();

            CatalogStore.rescanNow();
            CatalogStore.pumpHashQueue(true);
            hashes.runAll();
            CatalogStore.pumpHashQueue(true);
            assertEquals("重复扫描拒收不得改变任何可观察状态", once, snapshot());
        } finally {
            HashPipeline.setTaskQueueForTest(null);
        }
    }

    @Test
    public void uploadNameTakenRollsBackOnlyEntityMovedThisTime() throws Exception {
        installUploadHooks();
        ManualTasks.ManualQueue uploadQueue = new ManualTasks.ManualQueue();
        UploadStore.setTaskQueueForTest(uploadQueue);
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        byte[] other = vorbisData(64, 9);
        TrackId otherId = idOf(other);

        UploadStore.onQuery(player, new PacketUploadQuery(id, "song.ogg", page.length, true, 1));
        pumpUpload(uploadQueue);
        assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), codes.get(0));
        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        pumpUpload(uploadQueue);
        UploadStore.onDone(player, new PacketUploadDone(id));
        assertEquals("Done 探测任务应交给注入的队列", 1, uploadQueue.size());
        // 探测结果应用到主线程并排好收尾任务（此时目录还没有同名冲突）
        uploadQueue.runAll();
        UploadStore.tick();
        assertEquals("探测应用后收尾任务应已入队", 1, uploadQueue.size());

        // 收尾落定之前别人用同一个名字登记了别的内容
        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogStore.registerUploadedKnown(otherId, "song.ogg", other.length, "bob",
                "uuid-b", 1L, true, Codec.VORBIS, 5000L));

        pumpUpload(uploadQueue);

        assertEquals(Integer.valueOf(PacketUploadReply.NAME_TAKEN),
            codes.get(codes.size() - 1));
        File entity = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        assertFalse("本次移出的实体应回滚删除", entity.isFile());
        assertNull("被拒内容不得登记", CatalogStore.entryOf(id));
        assertNotNull("占名的那条保持不变", entryOf("song.ogg"));
        assertEquals(otherId, entryOf("song.ogg").id());
    }    @Test
    public void uploadNameTakenKeepsPreExistingEntity() throws Exception {
        installUploadHooks();
        ManualTasks.ManualQueue uploadQueue = new ManualTasks.ManualQueue();
        UploadStore.setTaskQueueForTest(uploadQueue);
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        byte[] other = vorbisData(64, 9);
        TrackId otherId = idOf(other);
        File entity = new File(CatalogStore.audioDir(), id.hex() + ".ogg");

        UploadStore.onQuery(player, new PacketUploadQuery(id, "song.ogg", page.length, true, 1));
        pumpUpload(uploadQueue);
        assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), codes.get(0));
        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        pumpUpload(uploadQueue);
        UploadStore.onDone(player, new PacketUploadDone(id));
        assertEquals(1, uploadQueue.size());
        uploadQueue.runAll();
        UploadStore.tick();
        assertEquals(1, uploadQueue.size());

        // 收尾前同内容实体已在盘上：这次收尾只丢残片，不算移出
        write(entity, page);
        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogStore.registerUploadedKnown(otherId, "song.ogg", other.length, "bob",
                "uuid-b", 1L, true, Codec.VORBIS, 5000L));

        pumpUpload(uploadQueue);

        assertEquals(Integer.valueOf(PacketUploadReply.NAME_TAKEN),
            codes.get(codes.size() - 1));
        assertTrue("盘上原本就有的实体不能删", entity.isFile());
        assertNull("被拒内容不得登记", CatalogStore.entryOf(id));
        assertEquals(otherId, entryOf("song.ogg").id());
    }    @Test
    public void uploadQuotaRollbackKeepsPreExistingEntity() throws Exception {
        installUploadHooks();
        ManualTasks.ManualQueue uploadQueue = new ManualTasks.ManualQueue();
        UploadStore.setTaskQueueForTest(uploadQueue);
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        TrackId hugeId = TrackId.parseOrNull(HEX_A);
        File entity = new File(CatalogStore.audioDir(), id.hex() + ".ogg");

        UploadStore.onQuery(player, new PacketUploadQuery(id, "song.ogg", page.length, true, 1));
        pumpUpload(uploadQueue);
        assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), codes.get(0));
        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        pumpUpload(uploadQueue);
        UploadStore.onDone(player, new PacketUploadDone(id));
        assertEquals(1, uploadQueue.size());
        uploadQueue.runAll();
        UploadStore.tick();
        assertEquals(1, uploadQueue.size());

        // 收尾前实体已在盘上（这次只丢残片），同时配额被别的登记顶爆
        write(entity, page);
        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogStore.registerUploadedKnown(hugeId, "huge.ogg",
                UploadStore.PER_PLAYER_BYTES - 10L, "alice", PLAYER_ID.toString(), 1L,
                true, Codec.VORBIS, 5000L));

        pumpUpload(uploadQueue);

        assertEquals(Integer.valueOf(PacketUploadReply.QUOTA_BYTES),
            codes.get(codes.size() - 1));
        assertTrue("配额回滚不能删盘上原有的实体", entity.isFile());
        assertNull("超限曲目不得登记", CatalogStore.entryOf(id));
    }    @Test
    public void rollbackEntityTwiceIsNoOp() throws Exception {
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        File store = CatalogStore.audioDir();
        assertTrue(store.isDirectory() || store.mkdirs());
        File entity = new File(store, id.hex() + ".ogg");
        write(entity, page);

        assertEquals(CatalogWrites.Rollback.DELETED, CatalogWrites.rollbackEntity(id, true));
        String once = snapshot();
        assertFalse(entity.isFile());
        assertEquals(CatalogWrites.Rollback.ABSENT, CatalogWrites.rollbackEntity(id, true));
        assertEquals("重复回滚不得改变任何可观察状态", once, snapshot());
    }

    @Test
    public void auditRemovalTwiceIsIdempotent() throws Exception {
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogStore.registerUploadedKnown(id, "ghost.ogg", page.length, "alice",
                PLAYER_ID.toString(), 1L, true, Codec.VORBIS, 5000L));
        File music = CatalogStore.musicDir();
        assertTrue(music.isDirectory() || music.mkdirs());
        File store = CatalogStore.audioDir();
        assertTrue(store.isDirectory() || store.mkdirs());

        synchronized (CatalogStore.class) {
            CatalogRegistry.auditEntities();
        }
        assertNull("两处都没有的条目应被审计摘掉", CatalogStore.entryOf(id));
        assertTrue("下架结果应记入删除账本", CatalogStore.isDeleted(id));
        String once = snapshot();

        synchronized (CatalogStore.class) {
            CatalogRegistry.auditEntities();
        }
        assertEquals("重复审计摘除不得改变任何可观察状态", once, snapshot());
    }

    private static void pumpUpload(ManualTasks.ManualQueue queue) {
        for (int i = 0; i < 50; i++) {
            queue.runAll();
            UploadStore.tick();
            if (queue.isEmpty()) {
                return;
            }
        }
        throw new AssertionError("上传后台任务未收敛");
    }

    private void installUploadHooks() {
        CatalogStore.setTaskQueueForTest(new ManualTasks.ManualQueue());
        UploadStore.setPlayerFinderForTest(new UploadStore.PlayerFinder() {
            @Override
            public EntityPlayerMP find(UUID uuid) {
                return PLAYER_ID.equals(uuid) ? player : null;
            }
        });
        UploadStore.setReplySinkForTest(new UploadStore.ReplySink() {
            @Override
            public void send(EntityPlayerMP target, PacketUploadReply reply, int token) {
                codes.add(Integer.valueOf(reply.code()));
            }
        });
    }

    // ------------------------------------------------------------------ 夹具

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";

    private void runStoreAdopt(ManualTasks.ManualQueue queue) {
        CatalogStore.adoptStoreAsync(new java.util.function.Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
            }
        });
        while (!queue.isEmpty()) {
            queue.runNext();
            CatalogStore.applyAdoptions();
        }
    }

    private void runCacheAdopt(ManualTasks.ManualQueue queue) {
        CatalogStore.adoptCacheAsync(new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult result) {
            }
        });
        while (!queue.isEmpty()) {
            queue.runNext();
            CatalogStore.applyAdoptions();
        }
    }

    private void cleanStore() {
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
    }

    private static String snapshot() throws Exception {
        WriteQueue.flushAndWait(5000L);
        StringBuilder b = new StringBuilder();
        List<String> entries = new ArrayList<String>();
        for (TrackEntry entry : CatalogStore.entries()) {
            entries.add(entry.id().hex() + "|" + entry.name() + "|" + entry.sizeBytes() + "|"
                + entry.durationMs() + "|" + entry.codec());
        }
        Collections.sort(entries);
        b.append("entries=").append(entries).append('\n');
        b.append("version=").append(CatalogStore.version()).append('\n');
        b.append("storeBytes=").append(CatalogStore.storeBytes()).append('\n');
        b.append("trackCount=").append(CatalogStore.trackCount()).append('\n');
        b.append("uploadedBytes=").append(CatalogStore.uploadedBytesOf(PLAYER_ID.toString()))
            .append('\n');
        b.append("uploadedCount=").append(CatalogStore.uploadedCountOf(PLAYER_ID.toString()))
            .append('\n');
        List<String> deleted = new ArrayList<String>();
        for (TrackId id : CatalogStore.deletedIds()) {
            deleted.add(id.hex());
        }
        Collections.sort(deleted);
        b.append("deletedVersion=").append(CatalogStore.deletedVersion()).append('\n');
        b.append("deletedIds=").append(deleted).append('\n');
        File store = CatalogStore.audioDir();
        String[] names = store.isDirectory() ? store.list() : null;
        List<String> files = new ArrayList<String>();
        if (names != null) {
            for (String name : names) {
                files.add(name);
            }
        }
        Collections.sort(files);
        b.append("storeFiles=").append(files).append('\n');
        for (WriteQueue.Kind kind : WriteQueue.Kind.values()) {
            File file = WriteQueue.file(kind);
            b.append(kind.name()).append('=');
            if (file.isFile()) {
                b.append(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            }
            b.append('\n');
        }
        return b.toString();
    }

    private static TrackEntry entryOf(String name) {
        for (TrackEntry entry : CatalogStore.entries()) {
            if (entry.name().equals(name)) {
                return entry;
            }
        }
        return null;
    }

    private static TrackId idOf(byte[] data) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(data);
        return Hasher.finish(digest);
    }

    private static File configDir() {
        return new File(root, Explainstone.MODID);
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

    private static void write(File file, byte[] content) throws Exception {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String read(WriteQueue.Kind kind) throws Exception {
        return new String(Files.readAllBytes(WriteQueue.file(kind).toPath()),
            StandardCharsets.UTF_8);
    }

    private static final class Fixed implements WriteQueue.Snapshot {
        private final byte[] data;

        Fixed(byte[] data) {
            this.data = data;
        }

        @Override
        public byte[] encode() {
            return data;
        }
    }

    /** 可调大小的有效 Vorbis 文件（第一页合法页头，marker 让内容不同）。 */
    private static byte[] vorbisData(int size, int marker) {
        byte[] bytes = new byte[Math.max(size, 64)];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;
        bytes[26] = 1;
        bytes[27] = 30;
        byte[] packet = TestOggPages.vorbisHead();
        System.arraycopy(packet, 0, bytes, 28, packet.length);
        bytes[60] = (byte) marker;
        return TestOggPages.seal(bytes, 58);
    }

    /** 一页最小 Vorbis：采样率 44100、granule = 44100×5 → 5000ms。 */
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
        byte[] magic = "vorbis".getBytes(StandardCharsets.US_ASCII);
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

    private static EntityPlayerMP fakePlayer(UUID id, String name) throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocate = unsafe.getClass().getMethod("allocateInstance", Class.class);
        EntityPlayerMP instance = (EntityPlayerMP) allocate.invoke(unsafe, EntityPlayerMP.class);
        GameProfile profile = new GameProfile(id, name);
        boolean profileSet = false;
        boolean uuidSet = false;
        for (Class<?> type = EntityPlayerMP.class; type != null && type != Object.class;
             type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (field.getType() == GameProfile.class) {
                    field.setAccessible(true);
                    field.set(instance, profile);
                    profileSet = true;
                } else if (field.getType() == UUID.class) {
                    field.setAccessible(true);
                    field.set(instance, id);
                    uuidSet = true;
                }
            }
        }
        if (!profileSet || !uuidSet) {
            throw new AssertionError("EntityPlayerMP 层次结构缺少 GameProfile / UUID 字段");
        }
        return instance;
    }
}
