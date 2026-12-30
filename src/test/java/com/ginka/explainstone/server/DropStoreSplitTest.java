package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.media.CatalogScan;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * PLAN §4.13 U67 拆分后的等价性单测：{@link DropStore} 门面与 {@link DropUsage} /
 * {@link DropEviction} / {@link DropPurge} 三块职责行为不变。
 *
 * <p>覆盖三件：用量计算与缓存失效、淘汰候选顺序与上限、清空取消与代次守卫。
 */
public class DropStoreSplitTest {

    private static final long OLD_MS = 60L * 1000L;
    private static final long MIB = 1024L * 1024L;

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private File root;

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        DropStore.setTaskQueueForTest(null);
        DropStore.setPurgeHookForTest(null);
        ServerSettings.setTaskQueueForTest(null);
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        wipe();
    }

    @After
    public void tearDown() {
        DropStore.setTaskQueueForTest(null);
        DropStore.setPurgeHookForTest(null);
        ServerSettings.setTaskQueueForTest(null);
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
    }

    // ------------------------------------------------------------------ 用量与缓存

    @Test
    public void usageCountsManagedFilesAndCacheIsInvalidatedExplicitly() throws Exception {
        File music = musicDir();
        writeFile(new File(music, "a.ogg"), 3);
        writeFile(new File(music, "b.ogg.copy"), 4);
        writeFile(new File(music, "notes.txt"), 5);

        DropStore.Usage usage = DropStore.usage();
        assertEquals("只统计 .ogg 与 .ogg.copy", 2, usage.files);
        assertEquals(7L, usage.bytes);
        assertEquals(ServerSettings.bytes(), usage.limitBytes);

        // 目录内容变了但目录 mtime 被还原：TTL 内缓存命中，仍返回旧值
        long musicMtime = music.lastModified();
        assertTrue(new File(music, "a.ogg").delete());
        assertTrue(music.setLastModified(musicMtime));
        assertEquals("目录指纹不变且未过 TTL 时应命中缓存", 2, DropStore.usage().files);

        DropUsage.invalidateUsageCache();
        DropStore.Usage fresh = DropStore.usage();
        assertEquals("缓存作废后必须重新列目录", 1, fresh.files);
        assertEquals(4L, fresh.bytes);
    }

    @Test
    public void rejectUsageCountsAllRegularFilesAndIgnoresSubdirectories() throws Exception {
        File reject = rejectDir();
        writeFile(new File(reject, "x.mp3"), 5);
        writeFile(new File(reject, "y.ogg"), 6);
        File sub = new File(reject, "sub");
        assertTrue(sub.isDirectory() || sub.mkdirs());
        writeFile(new File(sub, "inner.mp3"), 7);

        DropStore.Usage usage = DropStore.rejectUsage();
        assertEquals("拒收区所有普通文件都算", 2, usage.files);
        assertEquals(11L, usage.bytes);
        assertEquals(ServerSettings.rejectBytes(), usage.limitBytes);
    }

    @Test
    public void purgeAndMoveToRejectInvalidateBothUsageCaches() throws Exception {
        File music = musicDir();
        File reject = rejectDir();
        writeFile(new File(music, "keep.ogg"), 10);
        writeFile(new File(reject, "bad.mp3"), 2);
        assertEquals(1, DropStore.usage().files);
        assertEquals(1, DropStore.rejectUsage().files);

        DropStore.PurgeResult purged = DropStore.purge();
        assertEquals(1, purged.files);
        assertEquals(1, purged.rejectFiles);
        assertEquals("purge 后 usage 缓存必须作废", 0, DropStore.usage().files);
        assertEquals("purge 后 rejectUsage 缓存必须作废", 0, DropStore.rejectUsage().files);

        writeFile(new File(music, "keep.ogg"), 10);
        writeFile(new File(reject, "bad.mp3"), 2);
        // 目录 mtime 只到毫秒：清空与同名重建可能落在同一毫秒而使指纹不变。显式拨到过去，
        // 让“重建后重新列目录”这条路可稳定命中；随后还原同一时刻用来验证 moveToReject 的显式作废。
        long musicMtime = System.currentTimeMillis() - 60000L;
        long rejectMtime = System.currentTimeMillis() - 60000L;
        assertTrue(music.setLastModified(musicMtime));
        assertTrue(reject.setLastModified(rejectMtime));
        assertEquals(1, DropStore.usage().files);
        assertEquals(1, DropStore.rejectUsage().files);

        File stored = writeFile(new File(storeDir(), "moved.ogg"), 5);
        assertTrue(DropStore.moveToReject(stored, "split-test"));
        // 还原两个目录的 mtime：若 moveToReject 没显式作废缓存，下面会读到旧值
        assertTrue(music.setLastModified(musicMtime));
        assertTrue(reject.setLastModified(rejectMtime));

        DropStore.Usage rejectAfter = DropStore.rejectUsage();
        assertEquals("moveToReject 后拒收区缓存必须作废", 2, rejectAfter.files);
        assertEquals(7L, rejectAfter.bytes);
        assertEquals("投放口的受管文件没有变化", 1, DropStore.usage().files);
    }

    // ------------------------------------------------------------------ 淘汰候选顺序与上限

    @Test
    public void enforceLimitEvictsOldestCandidatesUntilUnderLimit() throws Exception {
        File music = musicDir();
        long size = 400L * 1024L;
        File a = oldSparse(new File(music, "a.ogg"), size, OLD_MS);
        File b = oldSparse(new File(music, "b.ogg"), size, OLD_MS);
        File c = oldSparse(new File(music, "c.ogg"), size, OLD_MS);
        File d = oldSparse(new File(music, "d.ogg"), size, OLD_MS);
        List<CatalogScan.FileInfo> facts = CatalogScan.listFiles(music);
        assertEquals(4, facts.size());

        // 总量 1600 KiB 降到 1 MiB：按名字定序，删最老的 a、b 两份
        DropStore.Eviction eviction = DropStore.enforceLimit(facts, DropCapacity.MIN_BYTES);
        assertEquals(2, eviction.files);
        assertEquals(2L * size, eviction.bytes);
        assertFalse(a.isFile());
        assertFalse(b.isFile());
        assertTrue(c.isFile());
        assertTrue(d.isFile());
    }

    @Test
    public void dropEvictionEnforceLimitSkipsCopiesAndSettleFiles() throws Exception {
        File music = musicDir();
        long size = 400L * 1024L;
        File a = oldSparse(new File(music, "a.ogg"), size, OLD_MS);
        File b = oldSparse(new File(music, "b.ogg"), size, OLD_MS);
        File c = oldSparse(new File(music, "c.ogg"), size, OLD_MS);
        File copy = oldSparse(new File(music, "d.ogg.copy"), size, OLD_MS);
        File fresh = writeSparse(new File(music, "e.ogg"), size);

        List<CatalogScan.FileInfo> facts = CatalogScan.listFiles(music);
        DropStore.Eviction eviction = DropEviction.enforceLimit(facts, DropCapacity.MIN_BYTES);
        // 候选只有 a、b、c（1200 KiB > 1 MiB）：删 a 后 800 KiB 已够；.ogg.copy 与 settle 内的不动
        assertEquals(1, eviction.files);
        assertEquals(size, eviction.bytes);
        assertFalse(a.isFile());
        assertTrue(b.isFile());
        assertTrue(c.isFile());
        assertTrue(copy.isFile());
        assertTrue(fresh.isFile());
    }

    @Test
    public void enforceLimitEvictsNothingWhenOnlyCopiesAreOverLimit() throws Exception {
        File music = musicDir();
        long size = 600L * 1024L;
        File c1 = oldSparse(new File(music, "p.ogg.copy"), size, OLD_MS);
        File c2 = oldSparse(new File(music, "q.ogg.copy"), size, OLD_MS);
        List<CatalogScan.FileInfo> facts = CatalogScan.listFiles(music);

        DropStore.Eviction eviction = DropStore.enforceLimit(facts, DropCapacity.MIN_BYTES);
        assertEquals(0, eviction.files);
        assertTrue("半成品不参与淘汰", c1.isFile());
        assertTrue("半成品不参与淘汰", c2.isFile());
    }

    @Test
    public void enforceLimitSkipsFilesInSettleWindow() throws Exception {
        File music = musicDir();
        long size = 600L * 1024L;
        File a = writeSparse(new File(music, "a.ogg"), size);
        File b = writeSparse(new File(music, "b.ogg"), size);
        List<CatalogScan.FileInfo> facts = CatalogScan.listFiles(music);

        DropStore.Eviction eviction = DropStore.enforceLimit(facts, DropCapacity.MIN_BYTES);
        assertEquals(0, eviction.files);
        assertTrue(a.isFile());
        assertTrue(b.isFile());
    }

    @Test
    public void rejectInvalidMovesBadFormatAndOversizeAndHonoursSettleWindow() throws Exception {
        File music = musicDir();
        File badFormat = oldFile(new File(music, "song.mp3"), 8, OLD_MS);
        File oversize = oldFile(new File(music, "big.ogg"), 16, OLD_MS);
        File fresh = writeFile(new File(music, "fresh.mp3"), 8);
        File fine = oldFile(new File(music, "fine.ogg"), 8, OLD_MS);
        List<CatalogScan.FileInfo> facts = CatalogScan.listFiles(music);

        int moved = DropEviction.rejectInvalid(facts, 10L, ServerSettings.formats());
        assertEquals(2, moved);
        assertFalse(badFormat.isFile());
        assertFalse(oversize.isFile());
        assertTrue(new File(DropStore.rejectDir(), "song.mp3").isFile());
        assertTrue(new File(DropStore.rejectDir(), "big.ogg").isFile());
        assertTrue("settle 窗口内的文件这一轮不碰", fresh.isFile());
        assertTrue("合格文件不受影响", fine.isFile());
    }

    @Test
    public void rejectTargetForwarderMatchesDropEviction() throws Exception {
        File reject = DropStore.rejectDir();
        assertTrue(reject.isDirectory() || reject.mkdirs());
        assertTrue(new File(reject, "dup.mp3").createNewFile());
        long now = 1700000000000L;
        assertEquals("dup-1700000000000.mp3", DropStore.rejectTarget("dup.mp3", now).getName());
        assertEquals(DropEviction.rejectTarget("dup.mp3", now).getName(),
            DropStore.rejectTarget("dup.mp3", now).getName());
    }

    @Test
    public void enforceRejectLimitEvictsOldestRejectionFirst() throws Exception {
        File dir = configDir();
        assertTrue(dir.isDirectory() || dir.mkdirs());
        Files.write(new File(dir, "settings.json").toPath(),
            "{ \"rejectLimitBytes\": 16777216 }".getBytes(StandardCharsets.UTF_8));
        ManualTasks.ManualQueue settingsQueue = new ManualTasks.ManualQueue();
        ServerSettings.setTaskQueueForTest(settingsQueue);
        ServerSettings.reset();
        ServerSettings.loadAsync();
        settingsQueue.runAll();
        ServerSettings.applyLoaded();
        assertEquals(16L * MIB, ServerSettings.rejectBytes());

        File reject = rejectDir();
        long size = 6L * MIB;
        File old = oldSparse(new File(reject, "old.ogg"), size, 3L * 60_000L);
        File mid = oldSparse(new File(reject, "mid.ogg"), size, 2L * 60_000L);
        File newest = oldSparse(new File(reject, "new.ogg"), size, OLD_MS);

        // 18 MiB > 16 MiB：只删最久以前被拒的那一份，最近两份留下
        DropStore.Eviction eviction = DropStore.enforceRejectLimit();
        assertEquals(1, eviction.files);
        assertEquals(size, eviction.bytes);
        assertFalse(old.isFile());
        assertTrue(mid.isFile());
        assertTrue(newest.isFile());
    }

    // ------------------------------------------------------------------ 清空：顺序、取消与代次守卫

    @Test
    public void applyPurgeResultsDeliversCallbacksInSubmissionOrderOnCallingThread() throws Exception {
        File music = musicDir();
        writeFile(new File(music, "a.ogg"), 3);
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        DropStore.setTaskQueueForTest(queue);
        final List<String> order = new ArrayList<String>();
        final AtomicReference<Thread> callbackThread = new AtomicReference<Thread>();
        DropStore.purgeAsync(new java.util.function.Consumer<DropStore.PurgeResult>() {
            @Override
            public void accept(DropStore.PurgeResult value) {
                order.add("first");
                callbackThread.set(Thread.currentThread());
            }
        });
        DropStore.purgeAsync(new java.util.function.Consumer<DropStore.PurgeResult>() {
            @Override
            public void accept(DropStore.PurgeResult value) {
                order.add("second");
            }
        });
        assertEquals(2, queue.size());
        assertTrue("提交后还没删文件", new File(music, "a.ogg").isFile());
        assertTrue(order.isEmpty());

        queue.runAll();
        assertFalse("后台删除已执行", new File(music, "a.ogg").isFile());
        assertTrue("回调要等主线程 apply", order.isEmpty());

        DropStore.applyPurgeResults();
        assertEquals(Arrays.asList("first", "second"), order);
        assertEquals("回调在 apply 的调用线程执行", Thread.currentThread(), callbackThread.get());
    }

    @Test
    public void purgeAsyncOldEpochGetsFailureCallbackAndKeepsFiles() throws Exception {
        File music = musicDir();
        File musicFile = writeFile(new File(music, "a.ogg"), 3);
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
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
        assertTrue(result.get().clearedNothing());
        assertTrue("旧代次任务不应再删文件", musicFile.isFile());
    }

    @Test
    public void purgeAsyncResetDuringBackgroundAbortsDeletesAndGivesFailureCallback() throws Exception {
        File music = musicDir();
        final File oldFile = writeFile(new File(music, "old.ogg"), 3);
        final ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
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
        }, "drop-split-purge-worker");
        worker.setDaemon(true);
        worker.start();
        assertTrue("后台清空应停在投放口检查点", entered.await(5, TimeUnit.SECONDS));

        ServerSessionEpoch.advance();
        DropStore.reset();
        File newFile = writeFile(new File(music, "new.ogg"), 3);
        release.countDown();
        worker.join(5000L);
        assertNull("后台任务不应抛异常", failure.get());

        DropStore.applyPurgeResults();
        assertNotNull("被 reset 丢弃的清空请求必须收到确定失败回调", result.get());
        assertTrue(result.get().clearedNothing());
        assertTrue("reset 后旧后台清空不能删新世界投放口文件", newFile.isFile());
        assertTrue("reset 后旧后台清空不能继续删旧世界文件", oldFile.isFile());
    }

    // ------------------------------------------------------------------ 工具

    private void wipe() {
        File dir = configDir();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                deleteTree(file);
            }
        }
        dir.mkdirs();
    }

    private static void deleteTree(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteTree(child);
                }
            }
        }
        file.delete();
    }

    private File configDir() {
        return new File(root, Explainstone.MODID);
    }

    private File musicDir() {
        File dir = new File(configDir(), "music");
        if (!dir.isDirectory()) {
            assertTrue(dir.mkdirs());
        }
        return dir;
    }

    private File rejectDir() {
        File dir = new File(configDir(), "rejected");
        if (!dir.isDirectory()) {
            assertTrue(dir.mkdirs());
        }
        return dir;
    }

    private File storeDir() {
        File dir = new File(configDir(), "store");
        if (!dir.isDirectory()) {
            assertTrue(dir.mkdirs());
        }
        return dir;
    }

    private static File writeFile(File file, int bytes) throws Exception {
        File parent = file.getParentFile();
        assertTrue("测试目录应当能建出来：" + parent, parent.isDirectory() || parent.mkdirs());
        Files.write(file.toPath(), new byte[bytes]);
        return file;
    }

    private static File oldFile(File file, int bytes, long ageMs) throws Exception {
        File result = writeFile(file, bytes);
        assertTrue(result.setLastModified(System.currentTimeMillis() - ageMs));
        return result;
    }

    private static File writeSparse(File file, long bytes) throws Exception {
        File parent = file.getParentFile();
        assertTrue("测试目录应当能建出来：" + parent, parent.isDirectory() || parent.mkdirs());
        RandomAccessFile raf = new RandomAccessFile(file, "rw");
        try {
            raf.setLength(bytes);
        } finally {
            raf.close();
        }
        return file;
    }

    private static File oldSparse(File file, long bytes, long ageMs) throws Exception {
        File result = writeSparse(file, bytes);
        assertTrue(result.setLastModified(System.currentTimeMillis() - ageMs));
        return result;
    }
}
