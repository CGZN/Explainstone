package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * U53 第 2 批（决策 DN）：统一会话代次后的**副作用收口**。
 *
 * <p>换会话 / 重新加载后，上一代仍在队列里的后台任务即使迟到运行，也不得再动新世界的
 * 实体、名册、索引、时长缓存与在途登记；同时新代次自己的任务仍要正常完成。
 */
public class ServerSessionSideEffectTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        UploadStore.setTaskQueueForTest(null);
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
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        UploadStore.setTaskQueueForTest(null);
        CatalogStore.reset();
        UploadStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        WriteQueue.flushAndWait(5000L);
    }

    /** 旧代次补拷贝：不落实体、不动名册与时长缓存，也不删新世界同 id 的在途登记；新任务照常完成。 */
    @Test
    public void staleRestoreTaskHasNoSideEffectsAndKeepsNewClaim() throws Exception {
        byte[] page = vorbisPage5s();
        File music = CatalogStore.musicDir();
        assertTrue(music.isDirectory() || music.mkdirs());
        writeFile(new File(music, "heal.ogg"), page);
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        TrackId id = TrackId.parseOrNull(HEX_A);

        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogRegistry.registerUploadedKnown(id, "heal.ogg", page.length, "alice", "uuid-a",
                1L, true, Codec.VORBIS, 0L));
        assertTrue("旧代次应排出一个补拷贝任务", CatalogRegistry.ensureEntity(id, "heal.ogg"));
        assertEquals(1, queue.size());

        // 换会话：旧任务仍在队列里；新世界对同一 id 再排一次
        CatalogStore.reset();
        if (CatalogStore.entryOf(id) == null) {
            CatalogRegistry.registerUploadedKnown(id, "heal.ogg", page.length, "alice", "uuid-a",
                1L, true, Codec.VORBIS, 0L);
        }
        assertTrue("新代次应能重新排补拷贝", CatalogRegistry.ensureEntity(id, "heal.ogg"));

        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        int rosterBefore = StoreFiles.rosterVersion();
        queue.runNext();
        assertFalse("旧代次补拷贝不得落成实体", target.isFile());
        assertEquals("旧代次补拷贝不得推进名册版本", rosterBefore, StoreFiles.rosterVersion());
        assertTrue("旧代次 finally 不得删掉新世界同 id 的在途标记",
            restorePending().containsKey(id.hex()));
        CatalogRegistry.applyRestoredEntities();
        assertEquals("旧代次结果不得改正时长", 0L, CatalogStore.entryOf(id).durationMs());
        assertFalse("旧代次结果不得写入共享时长缓存",
            CatalogMediaProbe.SERVER_DURATIONS.containsKey(id));

        // 新世界重读/扫描可能顺带排了别的任务：跑到新代次补拷贝真正落成实体为止
        while (!target.isFile() && !queue.isEmpty()) {
            queue.runNext();
        }
        assertTrue("新代次补拷贝应落成实体", target.isFile());
        assertEquals("新代次补拷贝应推进名册版本一次", rosterBefore + 1, StoreFiles.rosterVersion());
        assertFalse("新代次自己的 finally 应清掉在途标记",
            restorePending().containsKey(id.hex()));
        CatalogRegistry.applyRestoredEntities();
        assertEquals("新代次结果应改正索引时长", 5000L, CatalogStore.entryOf(id).durationMs());
        assertEquals(Long.valueOf(5000L), CatalogMediaProbe.SERVER_DURATIONS.get(id));
    }

    /** 旧代次哈希任务：不落实体、不动名册，结果在 drain 时按代次丢弃；新世界可重新扫描登记。 */
    @Test
    public void staleHashTaskDoesNotSettleEntityOrRegister() throws Exception {
        byte[] page = vorbisPage5s();
        File music = CatalogStore.musicDir();
        assertTrue(music.isDirectory() || music.mkdirs());
        writeFile(new File(music, "late.ogg"), page);
        ManualTasks.HashQueue hashes = new ManualTasks.HashQueue();
        HashPipeline.setTaskQueueForTest(hashes);

        assertTrue(CatalogStore.refreshIfChanged());
        CatalogStore.pumpHashQueue(true);
        assertEquals("应投出一个哈希任务", 1, hashes.size());

        int rosterBefore = StoreFiles.rosterVersion();
        CatalogStore.reset();
        hashes.runNext();

        MessageDigest digest = Hasher.newDigest();
        digest.update(page);
        TrackId id = Hasher.finish(digest);
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        assertFalse("旧代次哈希任务不得把临时副本落成实体", target.isFile());
        assertEquals("旧代次哈希任务不得推进名册版本", rosterBefore, StoreFiles.rosterVersion());
        CatalogStore.pumpHashQueue(true);
        assertEquals("旧代次结果不得登记进新世界", 0, CatalogStore.size());

        assertTrue("新世界重新扫描应能发现原件", CatalogStore.refreshIfChanged());
        CatalogStore.pumpHashQueue(true);
        assertEquals("新代次应投出一个哈希任务", 1, hashes.size());
        hashes.runNext();
        CatalogStore.pumpHashQueue(true);
        assertEquals("新代次任务应正常登记", 1, CatalogStore.size());
        assertTrue(target.isFile());
    }

    /** 旧代次缓存认领复制任务：不落实体、不动名册、不交付回调，缓存原件仍留在原处。 */
    @Test
    public void staleCacheCopyTaskDoesNotWriteEntityOrDeliverResult() throws Exception {
        File cache = new File(configDir(), "cache");
        assertTrue(cache.isDirectory() || cache.mkdirs());
        writeFile(new File(cache, HEX_B + ".ogg"), vorbisPage5s());
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        final AtomicReference<CatalogStore.CacheAdoptResult> first =
            new AtomicReference<CatalogStore.CacheAdoptResult>();
        CatalogStore.adoptCacheAsync(new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult result) {
                first.set(result);
            }
        });
        assertEquals(1, queue.size());
        queue.runNext();
        CatalogStore.applyAdoptions();
        assertEquals("扫描出候选后应排复制任务", 1, queue.size());
        assertTrue("复制任务已排队", CatalogAdoption.cacheAdoptRunning);

        File target = new File(CatalogStore.audioDir(), HEX_B + ".ogg");
        int rosterBefore = StoreFiles.rosterVersion();
        CatalogStore.reset();
        queue.runNext();
        CatalogStore.applyAdoptions();

        assertNull("旧代次认领结果不得交付回调", first.get());
        assertFalse("旧代次复制任务不得落成实体", target.isFile());
        assertEquals("旧代次复制任务不得推进名册版本", rosterBefore, StoreFiles.rosterVersion());
        assertTrue("旧代次复制任务不得删掉缓存原件",
            new File(cache, HEX_B + ".ogg").isFile());
    }

    /** 旧代次上传收尾与中途取消的复制：不移动残片、不落实体、不推进名册版本，残留临时副本清掉。 */
    @Test
    public void staleFinalizeAndCancelledCopyLeaveNoEntityOrRosterChange() throws Exception {
        byte[] page = vorbisPage5s();
        File store = CatalogStore.audioDir();
        assertTrue(store.isDirectory() || store.mkdirs());
        TrackId id = TrackId.parseOrNull(HEX_A);
        File part = new File(store, id.hex() + ".part");
        writeFile(part, page);
        File target = new File(store, id.hex() + ".ogg");
        int rosterBefore = StoreFiles.rosterVersion();

        UploadStore.FileResult result = UploadStore.finalizeUploadFile(
            part, target, page.length, ServerSessionEpoch.current() - 1);
        assertEquals(UploadStore.FINALIZE_STALE, result.outcome);
        assertFalse("旧代次收尾不得落成实体", target.isFile());
        assertTrue("旧代次收尾不得移动或删除残片", part.isFile());
        assertFalse("旧代次收尾不应标记已移出目标", result.movedTarget);
        assertEquals("旧代次收尾不得推进名册版本", rosterBefore, StoreFiles.rosterVersion());

        File source = new File(store, "source.ogg");
        writeFile(source, page);
        File copyTarget = new File(store, HEX_B + ".ogg");
        final int[] checks = {0};
        boolean ok = StoreFiles.copyIfCurrent(source, copyTarget, new StoreFiles.Cancel() {
            @Override
            public boolean cancelled() {
                checks[0]++;
                // 第一次放行进入复制，读块前取消：验证中止后不落成实体且清掉临时副本
                return checks[0] >= 2;
            }
        });
        assertFalse("取消后复制不得报告成功", ok);
        assertFalse("取消后不得落成目标实体", copyTarget.isFile());
        assertFalse("取消后临时副本应被清理",
            new File(store, HEX_B + ".ogg" + StoreFiles.COPY_SUFFIX).isFile());
        assertEquals("取消的复制不得推进名册版本", rosterBefore, StoreFiles.rosterVersion());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Integer> restorePending() throws Exception {
        Field field = CatalogRegistry.class.getDeclaredField("RESTORES");
        field.setAccessible(true);
        return (Map<String, Integer>) field.get(null);
    }

    private static void writeFile(File file, byte[] bytes) throws Exception {
        Files.write(file.toPath(), bytes);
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
