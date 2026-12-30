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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 批次 11（附录 G.8 B3/B4/B5）：
 * <ul>
 *   <li>B5：重扫 / 清空 / 首次登录补扫 / 登录下线孤儿清扫都不在 tick 线程做 IO，改为后台任务 +
 *       主线程 apply 回调；</li>
 *   <li>B5：旧索引缺 codec 字段的条目不在读盘阶段同步读 8KB 页头，改后台探测、主线程改正编码；</li>
 *   <li>B4：同步入口 `purge()` / `ensureScanned()` 保持原签名与行为。</li>
 * </ul>
 */
public class ServerAsyncIoTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    private static final class ManualCatalogQueue implements CatalogStore.TaskQueue {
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

    private static final class ManualDropQueue implements DropStore.TaskQueue {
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
    public static void setUp() {
        root = CONFIG.root();
    }

    @After
    public void tearDown() {
        CatalogStore.setTaskQueueForTest(null);
        CatalogStore.setCodecProbeForTest(null);
        DropStore.setTaskQueueForTest(null);
        DropStore.setPurgeHookForTest(null);
        StoreFiles.setSweepProbeForTest(null);
        CatalogStore.reset();
        DropStore.reset();
    }

    @AfterClass
    public static void tearDownClass() {
        StoreFiles.setSweepProbeForTest(null);
        DropStore.setPurgeHookForTest(null);
        CatalogStore.reset();
        DropStore.reset();
    }

    // ------------------------------------------------------------------ B5：异步重扫

    @Test
    public void rescanAsyncSubmitsBackgroundScanAndCallsBackOnApply() throws Exception {
        clean();
        File music = new File(configDir(), "music");
        write(new File(music, "one.ogg"), vorbisPage5s());
        CatalogStore.reset();
        ManualCatalogQueue queue = new ManualCatalogQueue();
        CatalogStore.setTaskQueueForTest(queue);

        final AtomicReference<CatalogStore.RescanResult> result =
            new AtomicReference<CatalogStore.RescanResult>();
        CatalogStore.rescanAsync(new java.util.function.Consumer<CatalogStore.RescanResult>() {
            @Override
            public void accept(CatalogStore.RescanResult value) {
                result.set(value);
            }
        });

        assertEquals("重扫应提交给后台扫描而不是就地执行", 1, queue.size());
        assertNull("回调要等主线程 apply", result.get());

        queue.runNext();
        assertNull("后台刚跑完还没 apply", result.get());
        CatalogStore.applyScanned();
        assertNotNull(result.get());
        assertTrue(result.get().ok);
        assertEquals(1, result.get().files);
        assertEquals(1, result.get().queued);
        WriteQueue.flushAndWait(5000L);
    }

    @Test
    public void rescanAsyncCallsBackImmediatelyWhenIndexUntrusted() throws Exception {
        clean();
        write(new File(new File(configDir(), "store"), HEX_A + ".ogg"), vorbisPage5s());
        CatalogStore.reset();
        ManualCatalogQueue queue = new ManualCatalogQueue();
        CatalogStore.setTaskQueueForTest(queue);

        final AtomicReference<CatalogStore.RescanResult> result =
            new AtomicReference<CatalogStore.RescanResult>();
        CatalogStore.rescanAsync(new java.util.function.Consumer<CatalogStore.RescanResult>() {
            @Override
            public void accept(CatalogStore.RescanResult value) {
                result.set(value);
            }
        });

        assertNotNull("不可信时直接回调失败结果", result.get());
        assertFalse(result.get().ok);
        assertTrue(result.get().indexMissing);
        assertEquals("不可信时不提交后台扫描", 0, queue.size());
    }

    // ------------------------------------------------------------------ B5：异步清空

    @Test
    public void purgeAsyncDeletesInBackgroundAndCallsBackOnApply() throws Exception {
        clean();
        File musicFile = write(new File(CatalogStore.musicDir(), "a.ogg"), "aaa".getBytes(StandardCharsets.UTF_8));
        File rejectFile = write(new File(DropStore.rejectDir(), "bad.mp3"), "xx".getBytes(StandardCharsets.UTF_8));
        ManualDropQueue queue = new ManualDropQueue();
        DropStore.setTaskQueueForTest(queue);

        final AtomicReference<DropStore.PurgeResult> result =
            new AtomicReference<DropStore.PurgeResult>();
        DropStore.purgeAsync(new java.util.function.Consumer<DropStore.PurgeResult>() {
            @Override
            public void accept(DropStore.PurgeResult value) {
                result.set(value);
            }
        });

        assertEquals(1, queue.size());
        assertTrue("提交后还没删文件", musicFile.exists());
        assertNull("回调要等主线程 apply", result.get());

        queue.runNext();
        assertFalse("后台任务删掉投放口受管文件", musicFile.exists());
        assertFalse("后台任务删掉拒收区普通文件", rejectFile.exists());
        assertNull("后台完成还没 apply", result.get());

        DropStore.applyPurgeResults();
        assertNotNull(result.get());
        assertEquals(1, result.get().files);
        assertEquals(1, result.get().rejectFiles);
    }

    @Test
    public void purgeAsyncRequestFromOldEpochGetsFailureCallbackAndKeepsFiles() throws Exception {
        clean();
        File musicFile = write(new File(CatalogStore.musicDir(), "a.ogg"), "aaa".getBytes(StandardCharsets.UTF_8));
        ManualDropQueue queue = new ManualDropQueue();
        DropStore.setTaskQueueForTest(queue);

        final AtomicReference<DropStore.PurgeResult> result =
            new AtomicReference<DropStore.PurgeResult>();
        DropStore.purgeAsync(new java.util.function.Consumer<DropStore.PurgeResult>() {
            @Override
            public void accept(DropStore.PurgeResult value) {
                result.set(value);
            }
        });
        assertEquals(1, queue.size());
        ServerSessionEpoch.advance();
        DropStore.reset();

        queue.runNext();
        DropStore.applyPurgeResults();
        assertNotNull("reset 必须给被丢弃的清空请求确定的失败回调", result.get());
        assertTrue("失败回话要落到 purge_failed（不能假装清空成功）",
            result.get().clearedNothing());
        assertTrue("旧代次任务不应再删文件", musicFile.exists());
    }

    /**
     * G9-S2：后台清空已经开始后 reset，再放行——不能在 reset 之后继续删投放口 / 拒收区里的
     * 新世界文件；发起者仍会收到确定失败回调。
     */
    @Test
    public void purgeAsyncResetDuringBackgroundAbortsDeletesAndKeepsNewFile() throws Exception {
        clean();
        File oldFile = write(new File(CatalogStore.musicDir(), "old.ogg"),
            "aaa".getBytes(StandardCharsets.UTF_8));
        final ManualDropQueue queue = new ManualDropQueue();
        DropStore.setTaskQueueForTest(queue);
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        DropStore.setPurgeHookForTest(new DropStore.PurgeHook() {
            @Override
            public void checkpoint(File target) {
                if (target != null && target.equals(CatalogStore.musicDir())) {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });

        final AtomicReference<DropStore.PurgeResult> result =
            new AtomicReference<DropStore.PurgeResult>();
        DropStore.purgeAsync(new java.util.function.Consumer<DropStore.PurgeResult>() {
            @Override
            public void accept(DropStore.PurgeResult value) {
                result.set(value);
            }
        });
        assertEquals(1, queue.size());
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    queue.runNext();
                } catch (Throwable t) {
                    failure.set(t);
                }
            }
        }, "purge-test-worker");
        worker.start();
        assertTrue("后台清空应已开始并停在投放口检查点", entered.await(5, TimeUnit.SECONDS));

        ServerSessionEpoch.advance();
        DropStore.reset();
        File newFile = write(new File(CatalogStore.musicDir(), "new.ogg"),
            "bbb".getBytes(StandardCharsets.UTF_8));
        release.countDown();
        worker.join(5000L);
        assertNull("后台任务不应抛异常", failure.get());

        DropStore.applyPurgeResults();
        assertNotNull("被 reset 丢弃的清空请求必须收到确定失败回调", result.get());
        assertTrue(result.get().clearedNothing());
        assertTrue("reset 后旧后台清空不能删新世界投放口文件", newFile.exists());
        assertTrue("reset 后旧后台清空不能继续删旧世界文件", oldFile.exists());
    }

    // ------------------------------------------------------------------ B5：异步孤儿清扫

    @Test
    public void sweepOrphansAsyncMovesOrphanInBackground() throws Exception {
        clean();
        write(new File(configDir(), "index.ndjson"),
            ("{\"op\":\"v\",\"v\":1}\n").getBytes(StandardCharsets.UTF_8));
        File orphan = write(new File(new File(configDir(), "store"), HEX_A + ".ogg"), vorbisPage5s());
        orphan.setLastModified(System.currentTimeMillis() - 60_000L);
        CatalogStore.reset();
        ManualCatalogQueue queue = new ManualCatalogQueue();
        CatalogStore.setTaskQueueForTest(queue);

        CatalogStore.sweepOrphansAsync("test");
        assertEquals("清扫应提交给后台线程", 1, queue.size());
        assertTrue("提交后不能就地挪文件", orphan.exists());

        queue.runNext();
        assertFalse("后台清扫应把孤儿挪出 store/", orphan.exists());
        assertTrue("孤儿进 rejected/",
            new File(DropStore.rejectDir(), HEX_A + ".ogg").exists());
    }

    @Test
    public void sweepOrphansAsyncIgnoresTaskFromOldEpoch() throws Exception {
        clean();
        write(new File(configDir(), "index.ndjson"),
            ("{\"op\":\"v\",\"v\":1}\n").getBytes(StandardCharsets.UTF_8));
        File orphan = write(new File(new File(configDir(), "store"), HEX_B + ".ogg"), vorbisPage5s());
        orphan.setLastModified(System.currentTimeMillis() - 60_000L);
        CatalogStore.reset();
        ManualCatalogQueue queue = new ManualCatalogQueue();
        CatalogStore.setTaskQueueForTest(queue);

        CatalogStore.sweepOrphansAsync("first");
        assertEquals(1, queue.size());
        CatalogStore.reset();

        queue.runNext();
        assertTrue("reset 前提交的清扫任务应自行放弃", orphan.exists());

        CatalogStore.sweepOrphansAsync("second");
        assertEquals(1, queue.size());
        queue.runNext();
        assertFalse("新代次的清扫正常执行", orphan.exists());
    }

    /**
     * G9-S3：旧世界清扫已列完目录、卡在移动前时 reset 并出现新世界实体（同名替换 + 新增），
     * 放行后旧任务必须中止，不能把新世界实体挪进 rejected/。
     */
    @Test
    public void sweepOrphansAsyncStopsAfterResetDuringTraversalAndKeepsNewEntities() throws Exception {
        clean();
        write(new File(configDir(), "index.ndjson"),
            ("{\"op\":\"v\",\"v\":1}\n").getBytes(StandardCharsets.UTF_8));
        long old = System.currentTimeMillis() - 60_000L;
        File replaced = write(new File(new File(configDir(), "store"), HEX_B + ".ogg"), vorbisPage5s());
        replaced.setLastModified(old);
        CatalogStore.reset();
        ManualCatalogQueue queue = new ManualCatalogQueue();
        CatalogStore.setTaskQueueForTest(queue);

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger probes = new AtomicInteger();
        StoreFiles.setSweepProbeForTest(new Runnable() {
            @Override
            public void run() {
                // 第 1 次在列出目录前；第 2 次在第一个候选真正移动前（遍历中段）
                if (probes.incrementAndGet() == 2) {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
        CatalogStore.sweepOrphansAsync("old");
        assertEquals(1, queue.size());
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    queue.runNext();
                } catch (Throwable t) {
                    failure.set(t);
                }
            }
        }, "sweep-test-worker");
        worker.start();
        assertTrue("旧清扫应已列目录并停在移动前", entered.await(5, TimeUnit.SECONDS));

        CatalogStore.reset();
        File newWorldAtOldName = write(new File(new File(configDir(), "store"), HEX_B + ".ogg"),
            "new-world".getBytes(StandardCharsets.UTF_8));
        newWorldAtOldName.setLastModified(old);
        File newEntity = write(new File(new File(configDir(), "store"), HEX_A + ".ogg"), vorbisPage5s());
        newEntity.setLastModified(old);
        release.countDown();
        worker.join(5000L);
        assertNull("后台清扫不应抛异常", failure.get());

        assertTrue("旧清扫不能挪走新世界同名实体", newWorldAtOldName.isFile());
        assertEquals("new-world", new String(Files.readAllBytes(newWorldAtOldName.toPath()),
            StandardCharsets.UTF_8));
        assertTrue("旧清扫不能挪走新世界新增实体", newEntity.isFile());
        assertFalse("被拒收区不该出现这两个实体",
            new File(DropStore.rejectDir(), HEX_B + ".ogg").isFile());
    }

    // ------------------------------------------------------------------ B5：codec 后台回填

    @Test
    public void codecBackfillRunsInBackgroundAndAppliesOnMainThread() throws Exception {
        clean();
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        write(new File(new File(configDir(), "store"), HEX_A + ".ogg"), vorbisPage5s());
        write(new File(new File(configDir(), "store"), HEX_B + ".ogg"), vorbisPage5s());
        String index = "{\"op\":\"v\",\"v\":1}\n"
            + "{\"op\":\"put\",\"id\":\"" + HEX_A + "\",\"name\":\"a.ogg\",\"size\":58,"
            + "\"durationMs\":5000,\"mtimeMs\":0,\"addedAt\":0}\n"
            + "{\"op\":\"put\",\"id\":\"" + HEX_B + "\",\"name\":\"b.ogg\",\"size\":58,"
            + "\"durationMs\":5000,\"codec\":\"vorbis\",\"mtimeMs\":0,\"addedAt\":0}\n";
        write(new File(configDir(), "index.ndjson"), index.getBytes(StandardCharsets.UTF_8));
        CatalogStore.reset();
        ManualCatalogQueue queue = new ManualCatalogQueue();
        CatalogStore.setTaskQueueForTest(queue);
        final AtomicInteger probes = new AtomicInteger();
        CatalogStore.setCodecProbeForTest(new CatalogStore.CodecProbe() {
            @Override
            public Codec detect(File entity) {
                probes.incrementAndGet();
                return Codec.OPUS;
            }
        });

        CatalogStore.bootstrap();
        assertEquals("读盘阶段不碰磁盘做页头探测", 0, probes.get());
        assertEquals("只有缺 codec 的那一行排进后台", 1, queue.size());
        assertEquals(Codec.VORBIS, entryOf("a.ogg").codec());
        assertEquals(Codec.VORBIS, entryOf("b.ogg").codec());
        CatalogStore.takeDirty();

        queue.runNext();
        assertEquals(1, probes.get());
        assertEquals("后台完成前保持 Vorbis 兜底", Codec.VORBIS, entryOf("a.ogg").codec());

        CatalogStore.applyCodecProbes();
        assertEquals("主线程用探测结果改正编码", Codec.OPUS, entryOf("a.ogg").codec());
        assertTrue("编码改正要记脏以便广播", CatalogStore.takeDirty());
        WriteQueue.flushAndWait(5000L);
    }

    @Test
    public void resetClearsCodecProbePendingAndDropsStaleResult() throws Exception {
        clean();
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        write(new File(new File(configDir(), "store"), HEX_A + ".ogg"), vorbisPage5s());
        String index = "{\"op\":\"v\",\"v\":1}\n"
            + "{\"op\":\"put\",\"id\":\"" + HEX_A + "\",\"name\":\"a.ogg\",\"size\":58,"
            + "\"durationMs\":5000,\"mtimeMs\":0,\"addedAt\":0}\n";
        write(new File(configDir(), "index.ndjson"), index.getBytes(StandardCharsets.UTF_8));
        CatalogStore.reset();
        ManualCatalogQueue queue = new ManualCatalogQueue();
        CatalogStore.setTaskQueueForTest(queue);
        CatalogStore.setCodecProbeForTest(new CatalogStore.CodecProbe() {
            @Override
            public Codec detect(File entity) {
                return Codec.OPUS;
            }
        });

        CatalogStore.bootstrap();
        assertEquals(1, queue.size());
        CatalogStore.reset();

        queue.runNext();
        CatalogStore.applyCodecProbes();
        CatalogStore.bootstrap();
        assertEquals("reset 清过 pending，同一 id 应能重新排探测", 1, queue.size());
        assertEquals("旧代次结果被丢弃，条目仍为兜底值", Codec.VORBIS, entryOf("a.ogg").codec());
    }

    // ------------------------------------------------------------------ B5：登录补扫

    @Test
    public void requestEnsureScannedAsyncSubmitsScanWithoutBlockingCaller() throws Exception {
        clean();
        File music = new File(configDir(), "music");
        write(new File(music, "song.ogg"), vorbisPage5s());
        CatalogStore.reset();
        ManualCatalogQueue queue = new ManualCatalogQueue();
        CatalogStore.setTaskQueueForTest(queue);

        assertTrue(CatalogStore.requestEnsureScannedAsync());
        assertEquals("登录补扫只提交后台扫描", 1, queue.size());
        assertEquals(0, CatalogStore.trackCount());
        assertFalse("在途时不重复提交", CatalogStore.requestEnsureScannedAsync());

        queue.runNext();
        CatalogStore.applyScanned();
        assertFalse("扫描应用后已有指纹，不再重复提交", CatalogStore.requestEnsureScannedAsync());
        assertEquals("不重复提交，队列保持为空", 0, queue.size());
    }

    // ------------------------------------------------------------------ 夹具

    private static File configDir() {
        return new File(root, Explainstone.MODID);
    }

    private static void clean() {
        CatalogStore.setTaskQueueForTest(null);
        CatalogStore.setCodecProbeForTest(null);
        DropStore.setTaskQueueForTest(null);
        DropStore.setPurgeHookForTest(null);
        StoreFiles.setSweepProbeForTest(null);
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

    private static File write(File file, byte[] content) throws Exception {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content);
        return file;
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
