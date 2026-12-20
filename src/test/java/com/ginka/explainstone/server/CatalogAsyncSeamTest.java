package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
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
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 批次 10（附录 G.8 A1/A2/A4/A5 + 决策 CR/CS）：
 * <ul>
 *   <li>A1：旧扫描的 `store/` 名字集合不能把刚收进来的曲目误下架；</li>
 *   <li>A2：实体页头解析抛异常只回落 UNKNOWN / 0，已落盘的曲目仍要登记；</li>
 *   <li>A4：认领进行中返回单独的 busy 结果，不与"不需要认领 / 索引不可信"混用；</li>
 *   <li>A5：`music/` 里的同名目录算原件还在，不被实体审计下架；</li>
 *   <li>CR：`reset()` 经五套状态机的统一重置入口清状态、推进各自代次；</li>
 *   <li>CS：后台调度口子可注入，提交 / 后台完成 / 主线程应用按测试的步骤确定地推进。</li>
 * </ul>
 */
public class CatalogAsyncSeamTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    /** 手动调度队列：只收任务，测试按需要逐个跑，不依赖真实线程与轮询。 */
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

    private static final class ManualHashQueue implements HashPipeline.TaskQueue {
        final List<Runnable> tasks = new ArrayList<Runnable>();

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }

        void runNext() {
            assertFalse("没有待执行的哈希任务", tasks.isEmpty());
            tasks.remove(0).run();
        }
    }

    @BeforeClass
    public static void setUp() {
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

    // ------------------------------------------------------------------ A1

    @Test
    public void staleScanStoreViewDoesNotDropTrackAdoptedBeforeApply() throws Exception {
        clean();
        File cache = new File(configDir(), "cache");
        write(new File(cache, HEX_A + ".ogg"), vorbisPage5s());
        CatalogStore.reset();
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        // 前四轮普通扫描把 scanCount 推到 4（第 5 轮才触发实体审计）
        for (int i = 0; i < 4; i++) {
            assertTrue(CatalogStore.requestRefreshAsync());
            queue.runNext();
            CatalogStore.applyScanned();
        }

        // 第 5 轮：后台扫描先产出"store/ 里还没有实体"的旧名字集合，暂不应用
        assertTrue(CatalogStore.requestRefreshAsync());
        queue.runNext();

        // 应用之前先收 cache：复制实体到 store/，主线程登记条目
        final AtomicReference<CatalogStore.CacheAdoptResult> adopted =
            new AtomicReference<CatalogStore.CacheAdoptResult>();
        CatalogStore.adoptCacheAsync(new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult result) {
                adopted.set(result);
            }
        });
        queue.runNext();
        CatalogStore.applyAdoptions();
        queue.runNext();
        CatalogStore.applyAdoptions();
        assertNotNull(adopted.get());
        assertEquals(1, adopted.get().adopted);
        assertEquals(1, CatalogStore.size());

        // 应用那份旧扫描结果：名册版本已变，这一轮审计必须不下结论
        CatalogStore.applyScanned();
        assertEquals("刚收进来的曲目不能被旧扫描的 store 名字集合误下架", 1, CatalogStore.size());
        assertNotNull(CatalogStore.idOf(HEX_A + ".ogg"));
        WriteQueue.flushAndWait(5000L);
    }

    // ------------------------------------------------------------------ A2

    @Test
    public void parseFailureFallsBackToUnknownAndStillRegisters() throws Exception {
        clean();
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        write(new File(music, "parse.ogg"), vorbisPage5s());
        CatalogStore.reset();

        ManualHashQueue hashes = new ManualHashQueue();
        HashPipeline.setTaskQueueForTest(hashes);
        HashPipeline.setEntityProbeForTest(new HashPipeline.EntityProbe() {
            @Override
            public OggCodec.Head headOf(File entity) {
                throw new IllegalStateException("probe boom");
            }

            @Override
            public long durationMsOf(File entity) {
                throw new IllegalStateException("probe boom");
            }
        });

        assertTrue(CatalogStore.refreshIfChanged());
        CatalogStore.pumpHashQueue(true);
        hashes.runNext();
        CatalogStore.pumpHashQueue(true);

        assertEquals("解析抛异常不能把已落盘的条目判死", 1, CatalogStore.size());
        TrackEntry entry = CatalogStore.entries().get(0);
        assertEquals("parse.ogg", entry.name());
        assertEquals("解析失败回落 UNKNOWN", Codec.UNKNOWN, entry.codec());
        assertTrue(CatalogStore.hashQueueIdle());
        WriteQueue.flushAndWait(5000L);
    }

    /**
     * U55：探针说"读不到"时**不得**拒收——只有"确定认不出"才是确定不合格。
     *
     * <p>三种结论（认得出 / 确定认不出 / 读不到判不了）由 {@code logic/AdmissionRules} 统一给出。
     * "读不到"只算判不了：磁盘抖动、杀软锁文件都会这样，一次读盘失败不该把好歌踢出曲库。
     */
    @Test
    public void unreadableProbeIsUndecidedAndStillRegisters() throws Exception {
        clean();
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        write(new File(music, "locked.ogg"), vorbisPage5s());
        CatalogStore.reset();

        ManualHashQueue hashes = new ManualHashQueue();
        HashPipeline.setTaskQueueForTest(hashes);
        HashPipeline.setEntityProbeForTest(new HashPipeline.EntityProbe() {
            @Override
            public OggCodec.Head headOf(File entity) {
                // 探不到：给一份"读不到"的结论（读一个不存在的文件即是）
                return OggCodec.probe(new File(entity.getParentFile(), "no-such-head"));
            }

            @Override
            public long durationMsOf(File entity) {
                return 0L;
            }
        });

        assertTrue(CatalogStore.refreshIfChanged());
        CatalogStore.pumpHashQueue(true);
        hashes.runNext();
        CatalogStore.pumpHashQueue(true);

        assertEquals("读不到只算判不了，不该拒收", 1, CatalogStore.size());
        TrackEntry entry = CatalogStore.entries().get(0);
        assertEquals("locked.ogg", entry.name());
        assertEquals("判不了时编码回落 UNKNOWN", Codec.UNKNOWN, entry.codec());
        assertTrue(CatalogStore.hashQueueIdle());
        WriteQueue.flushAndWait(5000L);
    }

    // ------------------------------------------------------------------ A4

    @Test
    public void busyAdoptStoreReportsBusyInsteadOfNotNeeded() throws Exception {
        clean();
        File store = new File(configDir(), "store");
        write(new File(store, HEX_A + ".ogg"), vorbisPage5s());
        CatalogStore.reset();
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
        assertEquals("第一次应提交后台扫描", 1, queue.size());

        final AtomicReference<CatalogStore.AdoptResult> busy =
            new AtomicReference<CatalogStore.AdoptResult>();
        CatalogStore.adoptStoreAsync(new java.util.function.Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
                busy.set(result);
            }
        });
        CatalogStore.applyAdoptions();
        assertNotNull(busy.get());
        assertFalse(busy.get().ok);
        assertTrue("忙应是单独的 busy 结果", busy.get().busy);
        assertFalse(busy.get().unreadable);
        assertNull("第一次的回调还没完成", first.get());

        queue.runNext();
        CatalogStore.applyAdoptions();
        assertNotNull(first.get());
        assertTrue(first.get().ok);
        assertFalse(first.get().busy);
        WriteQueue.flushAndWait(5000L);
    }

    @Test
    public void busyAdoptCacheReportsBusyInsteadOfIndexMissing() throws Exception {
        clean();
        File cache = new File(configDir(), "cache");
        write(new File(cache, HEX_B + ".ogg"), vorbisPage5s());
        CatalogStore.reset();
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        ManualQueue queue = new ManualQueue();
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

        final AtomicReference<CatalogStore.CacheAdoptResult> busy =
            new AtomicReference<CatalogStore.CacheAdoptResult>();
        CatalogStore.adoptCacheAsync(new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult result) {
                busy.set(result);
            }
        });
        CatalogStore.applyAdoptions();
        assertNotNull(busy.get());
        assertFalse(busy.get().ok);
        assertTrue("忙应是单独的 busy 结果", busy.get().busy);
        assertFalse("busy 不该被当成索引不可信", busy.get().indexMissing);
        assertNull(first.get());

        queue.runNext();
        CatalogStore.applyAdoptions();
        queue.runNext();
        CatalogStore.applyAdoptions();
        assertNotNull(first.get());
        assertTrue(first.get().ok);
        assertEquals(1, first.get().adopted);
        WriteQueue.flushAndWait(5000L);
    }

    // ------------------------------------------------------------------ A5

    @Test
    public void auditTreatsSameNameDirectoryInMusicAsOriginalPresent() throws Exception {
        clean();
        String name = "held.ogg";
        String index = "{\"op\":\"v\",\"v\":1}\n"
            + "{\"op\":\"put\",\"id\":\"" + HEX_A + "\",\"name\":\"" + name + "\","
            + "\"size\":58,\"durationMs\":5000,\"codec\":\"vorbis\",\"mtimeMs\":0,\"addedAt\":0}\n";
        write(new File(configDir(), "index.ndjson"), index.getBytes(StandardCharsets.UTF_8));
        File dirAsOriginal = new File(new File(configDir(), "music"), name);
        assertTrue(dirAsOriginal.mkdirs());
        CatalogStore.reset();

        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        for (int i = 0; i < 5; i++) {
            assertTrue(CatalogStore.requestRefreshAsync());
            queue.runNext();
            CatalogStore.applyScanned();
        }
        assertTrue("同名目录算原件还在，条目不能被实体审计下架", CatalogStore.contains(name));
        assertEquals(1, CatalogStore.size());
    }

    // ------------------------------------------------------------------ CR: 重置入口与代次

    @Test
    public void resetClearsScanInFlightAndIgnoresStaleResult() throws Exception {
        clean();
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        assertTrue(CatalogStore.requestRefreshAsync());
        assertFalse("在途时不重复提交", CatalogStore.requestRefreshAsync());
        CatalogStore.reset();

        assertTrue("reset 清掉在途标志后可重新提交", CatalogStore.requestRefreshAsync());
        queue.runNext(); // reset 前提交的旧任务：结果带旧代次
        CatalogStore.applyScanned();
        assertFalse("旧代次结果不能把新扫描的在途标志清掉", CatalogStore.requestRefreshAsync());

        queue.runNext(); // 新代次的扫描
        CatalogStore.applyScanned();
        assertTrue("新一轮应用完可以再提交", CatalogStore.requestRefreshAsync());
    }

    @Test
    public void resetClearsRestoreInFlight() throws Exception {
        clean();
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        write(new File(music, "orig.ogg"), vorbisPage5s());
        CatalogStore.reset();
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        TrackId id = idOf("restore-id");
        assertTrue(CatalogStore.ensureEntity(id, "orig.ogg"));
        assertEquals(1, queue.size());
        assertTrue(CatalogStore.ensureEntity(id, "orig.ogg"));
        assertEquals("同一 id 在途时不重复排", 1, queue.size());

        CatalogStore.reset();
        assertTrue(CatalogStore.ensureEntity(id, "orig.ogg"));
        assertEquals("reset 清掉在途登记后应重新排队", 2, queue.size());
    }

    @Test
    public void resetClearsDurationPendingAndDropsStaleProbeResult() throws Exception {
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

        assertFalse("缓存未命中只排后台解析", CatalogStore.syncDurationFromFile("old.ogg"));
        assertEquals(1, queue.size());
        CatalogStore.reset();

        assertFalse(CatalogStore.syncDurationFromFile("old.ogg"));
        assertEquals("reset 清过 pending，同一 id 应能重新排探测", 2, queue.size());

        queue.runNext(); // reset 前的旧探测结果迟到（代次对不上）
        CatalogStore.applyDurationSyncs();
        assertEquals("旧代次的时长结果应丢弃", 1000L, entryOf("old.ogg").durationMs());
    }

    @Test
    public void resetDropsStaleAdoptCallbackAndClearsCacheBusy() throws Exception {
        clean();
        File store = new File(configDir(), "store");
        write(new File(store, HEX_A + ".ogg"), vorbisPage5s());
        CatalogStore.reset();
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        final AtomicReference<CatalogStore.AdoptResult> stale =
            new AtomicReference<CatalogStore.AdoptResult>();
        CatalogStore.adoptStoreAsync(new java.util.function.Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
                stale.set(result);
            }
        });
        assertEquals(1, queue.size());
        CatalogStore.reset();

        queue.runNext();
        CatalogStore.applyAdoptions();
        assertNull("reset 前的认领回调不应在新世界触发", stale.get());

        CatalogStore.adoptStoreAsync(new java.util.function.Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
            }
        });
        assertEquals("reset 清掉 running 后同状态应能重新提交", 1, queue.size());
    }

    @Test
    public void resetClearsCacheAdoptRunningFlag() throws Exception {
        clean();
        File cache = new File(configDir(), "cache");
        write(new File(cache, HEX_B + ".ogg"), vorbisPage5s());
        CatalogStore.reset();
        assertTrue(CatalogStore.isTrusted());
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        CatalogStore.adoptCacheAsync(new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult result) {
            }
        });
        assertEquals(1, queue.size());
        CatalogStore.reset();
        CatalogStore.adoptCacheAsync(new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult result) {
            }
        });
        assertEquals("reset 清掉 cache 认领的在途标志后应重新提交", 2, queue.size());
    }

    // ------------------------------------------------------------------ 夹具

    private static TrackId idOf(String text) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(text.getBytes(StandardCharsets.UTF_8));
        return Hasher.finish(digest);
    }

    private static File configDir() {
        return new File(root, Explainstone.MODID);
    }

    private static void clean() {
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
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

    private static void write(File file, byte[] content) throws Exception {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content);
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

    private static TrackEntry entryOf(String name) {
        for (TrackEntry entry : CatalogStore.entries()) {
            if (entry.name().equals(name)) {
                return entry;
            }
        }
        return null;
    }
}
