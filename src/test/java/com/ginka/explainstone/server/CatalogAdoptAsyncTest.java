package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 批次 5 的后台认领 / 时长解析管线：重 IO 在后台线程做，主线程每 tick 用
 * {@link CatalogStore#applyAdoptions()} / {@link CatalogStore#applyDurationSyncs()} 回填。
 *
 * <p>后台调度走手动队列 seam，提交 / 后台完成 / 主线程应用按确定步骤推进，不依赖 sleep 轮询。
 */
public class CatalogAdoptAsyncTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    /** 手动调度队列：只收任务，测试按需要逐个跑。 */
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

    @BeforeClass
    public static void setUp() throws Exception {
        root = CONFIG.root();
    }

    @After
    public void tearDown() {
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.reset();
    }

    @AfterClass
    public static void tearDownClass() {
        CatalogStore.reset();
    }

    private static File configDir() {
        return new File(root, Explainstone.MODID);
    }

    private static void clean() {
        CatalogStore.reset();
        File dir = configDir();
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

    /** 一页最小 Vorbis：采样率 44100、granule = 44100×5 → 5000ms（同 UploadStoreFinalizeTest）。 */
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

    private static void write(File file, byte[] content) throws Exception {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content);
    }

    @Test
    public void adoptStoreAsyncClaimsOnBackgroundAndAppliesOnMain() throws Exception {
        clean();
        File store = new File(configDir(), "store");
        write(new File(store, HEX_A + ".ogg"), vorbisPage5s());
        write(new File(store, "not-a-hash.ogg"), vorbisPage5s());
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        final AtomicReference<CatalogStore.AdoptResult> got =
            new AtomicReference<CatalogStore.AdoptResult>();
        CatalogStore.adoptStoreAsync(new java.util.function.Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
                got.set(result);
            }
        });
        assertEquals("认领任务应交给后台队列", 1, queue.size());
        queue.runNext();
        CatalogStore.applyAdoptions();

        CatalogStore.AdoptResult result = got.get();
        assertNotNull(result);
        assertTrue(result.ok);
        assertEquals(1, result.adopted);
        assertEquals(1, result.dropped);
        assertEquals("时长由后台解析（5 秒），主线程不读盘", 5000L,
            entryOf("33f2ab75fae29b5853150cd06e1f203cab5e06c4.ogg").durationMs());
        assertNotNull(CatalogStore.idOf(HEX_A + ".ogg"));
        assertFalse("不合规的名字在后台被删掉", new File(store, "not-a-hash.ogg").isFile());

        WriteQueue.flushAndWait(5000L);
        String text = new String(Files.readAllBytes(new File(configDir(), "index.ndjson").toPath()),
            StandardCharsets.UTF_8);
        assertTrue(text.contains("\"op\":\"put\""));
    }

    @Test
    public void adoptCacheAsyncCopiesInBackgroundAndAppliesOnMain() throws Exception {
        clean();
        File cache = new File(configDir(), "cache");
        write(new File(cache, HEX_B + ".ogg"), vorbisPage5s());
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        final AtomicReference<CatalogStore.CacheAdoptResult> got =
            new AtomicReference<CatalogStore.CacheAdoptResult>();
        CatalogStore.adoptCacheAsync(
            new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
                @Override
                public void accept(CatalogStore.CacheAdoptResult result) {
                    got.set(result);
                }
            });
        assertEquals("缓存认领先跑扫描任务", 1, queue.size());
        queue.runNext();
        CatalogStore.applyAdoptions();
        assertEquals("扫描出候选后逐个复制落在后台任务", 1, queue.size());
        queue.runNext();
        CatalogStore.applyAdoptions();

        CatalogStore.CacheAdoptResult result = got.get();
        assertNotNull(result);
        assertTrue(result.ok);
        assertEquals(1, result.scanned);
        assertEquals(1, result.adopted);
        assertEquals(1, result.moved);
        assertTrue("实体已由后台复制到 store/", new File(configDir(), "store/" + HEX_B + ".ogg").isFile());
        assertFalse("缓存那份已删（移动语义）", new File(cache, HEX_B + ".ogg").isFile());
        assertNotNull(CatalogStore.idOf(HEX_B + ".ogg"));
        assertEquals(5000L, entryOf(HEX_B + ".ogg").durationMs());
        WriteQueue.flushAndWait(5000L);
    }

    @Test
    public void durationSyncOnCacheMissRunsInBackgroundThenRevisesIndex() throws Exception {
        clean();
        File store = new File(configDir(), "store");
        write(new File(store, HEX_A + ".ogg"), vorbisPage5s());
        String index = "{\"op\":\"v\",\"v\":1}\n"
            + "{\"op\":\"put\",\"id\":\"" + HEX_A + "\",\"name\":\"old.ogg\",\"size\":58,"
            + "\"durationMs\":1000,\"codec\":\"vorbis\",\"mtimeMs\":0,\"addedAt\":0}\n";
        write(new File(configDir(), "index.ndjson"), index.getBytes(StandardCharsets.UTF_8));
        CatalogStore.reset();
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        // 进程内时长缓存是空的：同步入口不读盘，只排后台解析并返回 false
        assertFalse(CatalogStore.syncDurationFromFile("old.ogg"));
        assertEquals("缓存未命中应排一个后台解析任务", 1, queue.size());
        queue.runNext();
        CatalogStore.applyDurationSyncs();

        assertEquals("后台解析完成后应把索引从旧值 1000 改为文件权威值 5000", 5000L,
            entryOf("old.ogg").durationMs());
        assertTrue("缓存回填后同步入口立刻认", CatalogStore.syncDurationFromFile("old.ogg"));
        assertEquals(5000L, entryOf("old.ogg").durationMs());
        WriteQueue.flushAndWait(5000L);
    }

    private static TrackEntry entryOf(String name) {
        for (TrackEntry entry : CatalogStore.entries()) {
            if (entry.name().equals(name)) {
                return entry;
            }
        }
        return null;
    }
}
