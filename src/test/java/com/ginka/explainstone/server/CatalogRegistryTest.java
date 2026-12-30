package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * U50 批次 5：CatalogRegistry 的直接行为（登记 / 删除 / 实体恢复 / 孤儿清扫 / 审计回写）。
 *
 * <p>完整链路已有 CatalogWriteIdempotencyTest、StoreOrphanSweepTest、RestoreDurationTest 等
 * 从 CatalogStore 入口验证；这里钉住新类自己的边界：
 * <ol>
 *   <li>上传收尾登记：新内容进列表并缓存页头时长，重复 id 与同名冲突返回既有分支；</li>
 *   <li>单条下架：两处文件都删干净才摘条目，同时记删除账本，再删一次回失败；</li>
 *   <li>实体恢复：后台补拷贝把原件复制进 store/，主线程收口用页头时长改正索引；</li>
 *   <li>孤儿清扫重置：推进代次清在途标志后旧任务作废、新提交能挪走孤儿；</li>
 *   <li>审计回写：投放口与 store/ 都没有的条目由审计摘掉并记入删除账本。</li>
 * </ol>
 */
public class CatalogRegistryTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    /** 手动调度队列：只收任务，测试按步骤逐个执行。 */
    private static final class ManualQueue implements CatalogStore.TaskQueue {
        final List<Runnable> tasks = new ArrayList<Runnable>();

        @Override
        public void execute(ExecutorService fallback, Runnable task) {
            tasks.add(task);
        }

        void runNext() {
            assertFalse("没有待执行的后台任务", tasks.isEmpty());
            tasks.remove(0).run();
        }

        int size() {
            return tasks.size();
        }
    }

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        DropStore.reset();
        ServerSettings.reset();
        CatalogStore.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
    }

    @After
    public void tearDown() {
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        WriteQueue.flushAndWait(5000L);
    }

    @Test
    public void registerUploadedKnownRegistersAndReportsDuplicateOrNameConflict() throws Exception {
        byte[] page = vorbisPage5s();
        TrackId id = TrackId.parseOrNull(HEX_A);
        File store = CatalogStore.audioDir();
        assertTrue(store.isDirectory() || store.mkdirs());
        Files.write(new File(store, id.hex() + ".ogg").toPath(), page);

        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogRegistry.registerUploadedKnown(id, "song.ogg", page.length, "alice", "uuid-a",
                1L, true, Codec.VORBIS, 5000L));
        assertEquals(5000L, CatalogStore.entryOf(id).durationMs());
        assertEquals("song.ogg", CatalogStore.entryOf(id).name());

        assertEquals(TrackCatalog.AddResult.ALREADY_PRESENT,
            CatalogRegistry.registerUploadedKnown(id, "song.ogg", page.length, "alice", "uuid-a",
                1L, true, Codec.VORBIS, 5000L));
        TrackId other = TrackId.parseOrNull(HEX_B);
        assertEquals(TrackCatalog.AddResult.NAME_TAKEN,
            CatalogRegistry.registerUploadedKnown(other, "song.ogg", page.length, "bob", "uuid-b",
                2L, true, Codec.VORBIS, 5000L));
        assertNull(CatalogStore.entryOf(other));
    }

    @Test
    public void deleteTrackRemovesBothFilesAndRecordsDeletedLedger() throws Exception {
        byte[] page = vorbisPage5s();
        TrackId id = TrackId.parseOrNull(HEX_A);
        File music = CatalogStore.musicDir();
        assertTrue(music.isDirectory() || music.mkdirs());
        File store = CatalogStore.audioDir();
        assertTrue(store.isDirectory() || store.mkdirs());
        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogRegistry.registerUploadedKnown(id, "gone.ogg", page.length, "alice", "uuid-a",
                1L, true, Codec.VORBIS, 5000L));
        // 登记之后再放两处实体，避免首次 bootstrap 把「有实体没索引」判成不可信基线而禁写。
        Files.write(new File(music, "gone.ogg").toPath(), page);
        Files.write(new File(store, id.hex() + ".ogg").toPath(), page);

        CatalogStore.DeleteResult result = CatalogRegistry.deleteTrack(id, "admin");
        assertTrue(result.ok);
        assertEquals("gone.ogg", result.name);
        assertEquals(page.length * 2L, result.bytes);
        assertTrue(result.dropRemoved);
        assertTrue(result.entityRemoved);
        assertFalse(new File(music, "gone.ogg").isFile());
        assertFalse(new File(store, id.hex() + ".ogg").isFile());
        assertNull(CatalogStore.entryOf(id));
        assertTrue(CatalogStore.isDeleted(id));

        CatalogStore.DeleteResult second = CatalogRegistry.deleteTrack(id, "admin");
        assertFalse(second.ok);
        assertNull(second.name);
    }

    @Test
    public void ensureEntityCopiesInBackgroundAndApplyRestoredRevisesDuration() throws Exception {
        byte[] page = vorbisPage5s();
        TrackId id = TrackId.parseOrNull(HEX_A);
        File music = CatalogStore.musicDir();
        assertTrue(music.isDirectory() || music.mkdirs());
        Files.write(new File(music, "heal.ogg").toPath(), page);
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogRegistry.registerUploadedKnown(id, "heal.ogg", page.length, "alice", "uuid-a",
                1L, true, Codec.VORBIS, 0L));
        assertEquals(0L, CatalogStore.entryOf(id).durationMs());

        assertTrue(CatalogRegistry.ensureEntity(id, "heal.ogg"));
        assertEquals("补拷贝任务应交给注入的队列", 1, queue.size());
        assertTrue("同一 id 在途时不重复排", CatalogRegistry.ensureEntity(id, "heal.ogg"));
        assertEquals(1, queue.size());
        queue.runNext();
        assertTrue(new File(CatalogStore.audioDir(), id.hex() + ".ogg").isFile());
        CatalogRegistry.applyRestoredEntities();
        assertEquals("补回实体后索引时长应被服务端解析值改正为 5000ms", 5000L,
            CatalogStore.entryOf(id).durationMs());
        assertEquals(100, CatalogStore.durationTicksOf("heal.ogg"));
    }

    @Test
    public void sweepOrphansAsyncCoordinatesEpochResetAndRunsFreshSweep() throws Exception {
        Files.write(new File(configDir(), "index.ndjson").toPath(),
            "{\"op\":\"v\",\"v\":1}\n".getBytes(StandardCharsets.UTF_8));
        File store = CatalogStore.audioDir();
        assertTrue(store.isDirectory() || store.mkdirs());
        TrackId id = TrackId.parseOrNull(HEX_A);
        File orphan = new File(store, id.hex() + ".ogg");
        Files.write(orphan.toPath(), vorbisPage5s());
        // 刚写的文件落在 settle 保护窗口里，往前拨 mtime 让清扫认作稳定孤儿。
        assertTrue(orphan.setLastModified(System.currentTimeMillis() - 60000L));
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        CatalogRegistry.sweepOrphansAsync("first");
        assertEquals(1, queue.size());
        assertTrue(CatalogRegistry.orphanSweepRunning());
        ServerSessionEpoch.advance();
        CatalogRegistry.resetSweepState();
        assertFalse(CatalogRegistry.orphanSweepRunning());

        CatalogRegistry.sweepOrphansAsync("second");
        assertEquals("重置后应允许重新提交清扫", 2, queue.size());
        queue.runNext();
        assertTrue("旧代次任务不得挪文件", orphan.isFile());
        queue.runNext();
        assertFalse("新代次任务应把孤儿挪进拒收区", orphan.isFile());
        assertFalse(CatalogRegistry.orphanSweepRunning());
    }

    @Test
    public void auditEntitiesDropsEntryMissingFromMusicAndStore() throws Exception {
        TrackId id = TrackId.parseOrNull(HEX_A);
        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogRegistry.registerUploadedKnown(id, "ghost.ogg", 58L, "alice", "uuid-a",
                1L, true, Codec.VORBIS, 5000L));
        File music = CatalogStore.musicDir();
        assertTrue(music.isDirectory() || music.mkdirs());
        File store = CatalogStore.audioDir();
        assertTrue(store.isDirectory() || store.mkdirs());

        synchronized (CatalogStore.class) {
            CatalogRegistry.auditEntities();
        }
        assertNull("两处都没有的条目应被审计摘掉", CatalogStore.entryOf(id));
        assertTrue("下架结果应记入删除账本", CatalogStore.isDeleted(id));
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

    /** 一页最小 Vorbis：采样率 44100、granule = 44100x5 -> 5000ms。 */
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
}
