package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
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
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.TrackOwner;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * U56（决策 DL）写路径统一出口：幂等判定四态、实体回滚边界、索引一次摘净与公共落账步骤。
 */
public class CatalogWritesTest {

    private static final UUID PLAYER_ID =
        UUID.fromString("00000000-0000-0000-0000-0000000000e1");

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        CatalogStore.setTaskQueueForTest(null);
        UploadStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        CatalogStore.reset();
        UploadStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
    }

    @After
    public void tearDown() {
        CatalogStore.setTaskQueueForTest(null);
        UploadStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        CatalogStore.reset();
        UploadStore.reset();
    }

    @AfterClass
    public static void tearDownClass() {
        CatalogStore.reset();
        UploadStore.reset();
    }

    @Test
    public void decideCoversFourStates() throws Exception {
        byte[] page = vorbisPage(5000L);
        byte[] other = vorbisPage(7000L);
        TrackId id = idOf(page);
        TrackId otherId = idOf(other);

        assertFalse(CatalogWrites.known(id));
        assertEquals(CatalogWrites.State.NEW, CatalogWrites.decide(id, "song.ogg"));
        assertEquals(TrackCatalog.AddResult.ADDED, register(id, "song.ogg", page.length));
        assertTrue(CatalogWrites.known(id));
        assertEquals(CatalogWrites.State.ALREADY_PRESENT,
            CatalogWrites.decide(id, "song.ogg"));
        assertEquals(CatalogWrites.State.SAME_CONTENT_OTHER_NAME,
            CatalogWrites.decide(id, "alias.ogg"));
        assertEquals(CatalogWrites.State.NAME_TAKEN,
            CatalogWrites.decide(otherId, "song.ogg"));
        assertEquals(CatalogWrites.State.NEW, CatalogWrites.decide(otherId, "other.ogg"));
    }

    @Test
    public void rollbackEntityOnlyDeletesUnownedUnreferencedFile() throws Exception {
        byte[] page = vorbisPage(5000L);
        TrackId id = idOf(page);
        File store = CatalogStore.audioDir();
        assertTrue(store.isDirectory() || store.mkdirs());
        File entity = new File(store, id.hex() + ".ogg");

        assertEquals(CatalogWrites.Rollback.ABSENT, CatalogWrites.rollbackEntity(id, true));
        write(entity, page);
        assertEquals(CatalogWrites.Rollback.KEPT_NOT_OWNED,
            CatalogWrites.rollbackEntity(id, false));
        assertTrue("不是本次移出的实体不能删", entity.isFile());

        assertEquals(TrackCatalog.AddResult.ADDED, register(id, "song.ogg", page.length));
        assertEquals(CatalogWrites.Rollback.KEPT_REFERENCED,
            CatalogWrites.rollbackEntity(id, true));
        assertTrue("索引仍引用的实体不能删", entity.isFile());

        CatalogWrites.unlink(id, "song.ogg");
        assertEquals(CatalogWrites.Rollback.DELETED, CatalogWrites.rollbackEntity(id, true));
        assertFalse(entity.isFile());
        assertEquals("重复回滚不再删任何东西", CatalogWrites.Rollback.ABSENT,
            CatalogWrites.rollbackEntity(id, true));
    }

    @Test
    public void unlinkClearsCatalogDurationAliasesMtimeAndOwners() throws Exception {
        byte[] page = vorbisPage(5000L);
        TrackId id = idOf(page);
        assertEquals(TrackCatalog.AddResult.ADDED, register(id, "song.ogg", page.length));
        assertTrue(CatalogRegistry.sameContentOtherName("alias.ogg", id, 42L));
        IndexLedger.MTIME.put("song.ogg", Long.valueOf(41L));
        CatalogMediaProbe.SERVER_DURATIONS.put(id, Long.valueOf(5000L));

        CatalogWrites.unlink(id, "song.ogg");

        assertNull(IndexLedger.CATALOG.entry(id));
        assertFalse(CatalogMediaProbe.SERVER_DURATIONS.containsKey(id));
        assertFalse(IndexLedger.IDS.containsKey("song.ogg"));
        assertFalse(IndexLedger.IDS.containsKey("alias.ogg"));
        assertFalse(IndexLedger.MTIME.containsKey("song.ogg"));
        assertFalse(IndexLedger.MTIME.containsKey("alias.ogg"));
        assertFalse(IndexLedger.OWNERS.containsKey(id));
        assertTrue("该 id 的全部别名应一次摘净", IndexLedger.namesOf(id).isEmpty());
    }

    @Test
    public void commitAddedWritesBackrefsOwnerVersionDirtyAndMark() throws Exception {
        byte[] page = vorbisPage(5000L);
        byte[] other = vorbisPage(7000L);
        TrackId id = idOf(page);
        TrackId otherId = idOf(other);
        TrackOwner owner = new TrackOwner("alice", PLAYER_ID.toString(), 123L);

        IndexLedger.clearDirty();
        CatalogPersistence.dirty = false;
        int version = IndexLedger.version();
        CatalogWrites.commitAdded("fresh.ogg", id, 777L, true, owner, false);

        assertEquals(id, IndexLedger.IDS.get("fresh.ogg"));
        assertEquals(Long.valueOf(777L), IndexLedger.MTIME.get("fresh.ogg"));
        assertEquals(owner, IndexLedger.OWNERS.get(id));
        assertEquals(version + 1, IndexLedger.version());
        assertTrue(CatalogPersistence.dirty);
        assertTrue("新增条目应进脏集合", IndexLedger.size() > 0);

        CatalogWrites.commitAdded("no-mtime.ogg", otherId, 999L, false, null, false);
        assertEquals(otherId, IndexLedger.IDS.get("no-mtime.ogg"));
        assertNull("writeMtime=false 不写 mtime", IndexLedger.MTIME.get("no-mtime.ogg"));
        assertNull("owner=null 不动来源记录", IndexLedger.OWNERS.get(otherId));

        TrackOwner otherOwner = new TrackOwner("bob", "uuid-b", 456L);
        CatalogWrites.commitAdded("fresh.ogg", id, 777L, true, otherOwner, true);
        assertEquals("ownerIfAbsent=true 保留已有来源", owner, IndexLedger.OWNERS.get(id));
        CatalogWrites.commitAdded("fresh.ogg", id, 777L, true, otherOwner, false);
        assertEquals("ownerIfAbsent=false 覆盖已有来源", otherOwner, IndexLedger.OWNERS.get(id));
    }

    private static TrackCatalog.AddResult register(TrackId id, String name, long bytes) {
        return CatalogStore.registerUploadedKnown(id, name, bytes, "alice",
            PLAYER_ID.toString(), 1L, true, Codec.VORBIS, 5000L);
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

    private static TrackId idOf(byte[] data) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(data);
        return Hasher.finish(digest);
    }

    /** 一页最小 Vorbis：采样率 44100，granule 由调用方给（用于生成不同内容 id）。 */
    private static byte[] vorbisPage(long granule) {
        byte[] bytes = new byte[58];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;
        bytes[5] = 0x02;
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
}
