package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * U50 批次 4：CatalogAdoption 的直接行为（认领入口边界与重置代次）。
 *
 * <p>完整认领 / 收缓存链路已有 StoreAdoptTest、CacheAdoptTest、CatalogAdoptAsyncTest
 * 从 CatalogStore 入口验证；这里钉住新类自己的边界：
 * <ol>
 *   <li>索引没缺口时 adoptStore 直接回"不需要认领"，不动 store/ 里的文件；</li>
 *   <li>store 认领异步入口在途时再提交回 busy；重置代次后旧扫描结果丢弃，可重新提交；</li>
 *   <li>cache 认领重置代次后旧扫描不触发复制，新提交能走完扫描 + 复制并移动缓存；</li>
 *   <li>cache 目录不在时同步入口回空结果。</li>
 * </ol>
 */
public class CatalogAdoptionTest {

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

    /** 索引能读出来时：没有缺口，adoptStore 回不需要认领，store/ 里的文件原样保留。 */
    @Test
    public void adoptStoreWhenIndexPresentReturnsNotNeeded() throws Exception {
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());
        File entity = new File(store, HEX_A + ".ogg");
        Files.write(entity.toPath(), vorbisPage5s());
        String entry = "{\"op\":\"put\",\"id\":\"" + HEX_A + "\",\"name\":\"old.ogg\","
            + "\"size\":58,\"durationMs\":5000,\"codec\":\"vorbis\",\"mtimeMs\":0,\"addedAt\":0}\n";
        String index = "{\"op\":\"v\",\"v\":1}\n" + entry;
        Files.write(new File(configDir(), "index.ndjson").toPath(), index.getBytes(StandardCharsets.UTF_8));

        CatalogStore.bootstrap();
        assertTrue(CatalogStore.isTrusted());
        CatalogStore.AdoptResult result = CatalogStore.adoptStore();
        assertFalse(result.ok);
        assertFalse(result.unreadable);
        assertFalse(result.busy);
        assertEquals(0, result.adopted);
        assertEquals(0, result.dropped);
        assertEquals(0, result.cleared);
        assertEquals(0, result.named);
        assertTrue("不需要认领时不得动 store/ 里的实体", entity.isFile());
    }

    /** store 认领在途时再提交回 busy；重置代次后旧扫描结果丢弃，重新提交能认领成功。 */
    @Test
    public void adoptStoreAsyncReportsBusyAndResetEpochDropsStaleScan() throws Exception {
        File store = new File(configDir(), "store");
        store.mkdirs();
        Files.write(new File(store, HEX_A + ".ogg").toPath(), vorbisPage5s());
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        final AtomicReference<CatalogStore.AdoptResult> first =
            new AtomicReference<CatalogStore.AdoptResult>();
        CatalogStore.adoptStoreAsync(new java.util.function.Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
                first.set(result);
            }
        });
        assertEquals(1, queue.size());
        assertTrue(CatalogAdoption.storeAdoptRunning);

        final AtomicReference<CatalogStore.AdoptResult> second =
            new AtomicReference<CatalogStore.AdoptResult>();
        CatalogStore.adoptStoreAsync(new java.util.function.Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
                second.set(result);
            }
        });
        CatalogStore.applyAdoptions();
        CatalogStore.AdoptResult busy = second.get();
        assertNotNull(busy);
        assertFalse(busy.ok);
        assertFalse(busy.unreadable);
        assertTrue("在途时再提交应回 busy", busy.busy);
        assertEquals("忙分支不该再排后台任务", 1, queue.size());
        assertNull(first.get());

        // 重置代次：在途标志清掉、结果队列清空，旧任务回来后作废
        ServerSessionEpoch.advance();
        synchronized (CatalogStore.class) {
            CatalogAdoption.resetStoreAdoptState();
        }
        assertFalse(CatalogAdoption.storeAdoptRunning);
        assertTrue(CatalogAdoption.STORE_ADOPT_DONE.isEmpty());
        queue.runNext();
        CatalogStore.applyAdoptions();
        assertNull("旧代次的扫描结果应被丢弃", first.get());

        final AtomicReference<CatalogStore.AdoptResult> fresh =
            new AtomicReference<CatalogStore.AdoptResult>();
        CatalogStore.adoptStoreAsync(new java.util.function.Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
                fresh.set(result);
            }
        });
        assertEquals(1, queue.size());
        queue.runNext();
        CatalogStore.applyAdoptions();
        CatalogStore.AdoptResult ok = fresh.get();
        assertNotNull(ok);
        assertTrue(ok.ok);
        assertEquals(1, ok.adopted);
        assertNotNull(CatalogStore.idOf(HEX_A + ".ogg"));
    }

    /** cache 认领重置代次后旧扫描不触发复制；新提交能走完扫描 + 复制并把缓存移进 store/。 */
    @Test
    public void adoptCacheResetEpochDropsStaleScanAndAllowsResubmit() throws Exception {
        File cache = new File(configDir(), "cache");
        cache.mkdirs();
        Files.write(new File(cache, HEX_B + ".ogg").toPath(), vorbisPage5s());
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        final AtomicReference<CatalogStore.CacheAdoptResult> first =
            new AtomicReference<CatalogStore.CacheAdoptResult>();
        CatalogStore.adoptCacheAsync(
            new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
                @Override
                public void accept(CatalogStore.CacheAdoptResult result) {
                    first.set(result);
                }
            });
        assertEquals(1, queue.size());
        assertTrue(CatalogAdoption.cacheAdoptRunning);

        ServerSessionEpoch.advance();
        synchronized (CatalogStore.class) {
            CatalogAdoption.resetCacheAdoptState();
        }
        assertFalse(CatalogAdoption.cacheAdoptRunning);
        assertNull(CatalogAdoption.activeCacheJob);
        assertTrue(CatalogAdoption.CACHE_SCAN_DONE.isEmpty());
        assertTrue(CatalogAdoption.CACHE_COPY_DONE.isEmpty());

        queue.runNext();
        CatalogStore.applyAdoptions();
        assertNull("旧代次的扫描结果应被丢弃", first.get());
        assertEquals("旧代次扫描不应触发复制任务", 0, queue.size());

        final AtomicReference<CatalogStore.CacheAdoptResult> fresh =
            new AtomicReference<CatalogStore.CacheAdoptResult>();
        CatalogStore.adoptCacheAsync(
            new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
                @Override
                public void accept(CatalogStore.CacheAdoptResult result) {
                    fresh.set(result);
                }
            });
        assertEquals(1, queue.size());
        queue.runNext();
        CatalogStore.applyAdoptions();
        assertEquals("扫描出候选后应排复制任务", 1, queue.size());
        queue.runNext();
        CatalogStore.applyAdoptions();

        CatalogStore.CacheAdoptResult ok = fresh.get();
        assertNotNull(ok);
        assertTrue(ok.ok);
        assertEquals(1, ok.scanned);
        assertEquals(1, ok.adopted);
        assertEquals(1, ok.moved);
        assertTrue(new File(configDir(), "store/" + HEX_B + ".ogg").isFile());
        assertFalse("缓存那份应已移走", new File(cache, HEX_B + ".ogg").isFile());
        assertNotNull(CatalogStore.idOf(HEX_B + ".ogg"));
    }

    /** cache 目录不在：同步入口回 ok=true 的空结果，不报错。 */
    @Test
    public void adoptCacheWhenCacheDirMissingReturnsEmptyResult() {
        CatalogStore.bootstrap();
        CatalogStore.CacheAdoptResult result = CatalogStore.adoptCache();
        assertTrue(result.ok);
        assertFalse(result.indexMissing);
        assertFalse(result.busy);
        assertEquals(0, result.scanned);
        assertEquals(0, result.adopted);
        assertEquals(0, result.moved);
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
