package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.media.CatalogScan;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 投放口治理（拒收 / 超限淘汰）改吃"一次扫描列好的目录属性"之后，规则本身的行为校验：
 * 拒收仍按格式 / 大小 / settle 窗口，淘汰仍按总量与名字顺序，**不再自己重新列目录**。
 */
public class DropStoreFactsTest {

    private static final long OLD_MS = 60L * 1000L;

    private static File root;

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    @BeforeClass
    public static void setUp() throws Exception {
        root = CONFIG.root();
    }

    @AfterClass
    public static void tearDown() {
        CatalogStore.reset();
    }

    @Test
    public void rejectInvalidFromPrelistedFactsMovesBadFormatAndHonoursSettleWindow() throws Exception {
        clean();
        File mp3 = writeFile(new File(musicDir(), "song.mp3"), 8);
        File freshMp3 = writeFile(new File(musicDir(), "fresh.mp3"), 8);
        File ogg = writeFile(new File(musicDir(), "ok.ogg"), 64);
        assertTrue(mp3.setLastModified(System.currentTimeMillis() - OLD_MS));
        assertTrue(ogg.setLastModified(System.currentTimeMillis() - OLD_MS));
        // freshMp3 的 mtime = 现在：在 5 秒 settle 窗口内，这一轮不动

        List<CatalogScan.FileInfo> facts = CatalogScan.listFiles(musicDir());
        assertEquals(3, facts.size());
        int moved = DropStore.rejectInvalid(facts,
            DropCapacity.singleFileLimit(ServerSettings.bytes()), ServerSettings.formats());

        assertEquals("只有拨老的 mp3 被挪走", 1, moved);
        assertFalse(mp3.isFile());
        assertTrue(new File(rejectDir(), "song.mp3").isFile());
        assertTrue("settle 窗口内的文件这一轮不碰", freshMp3.isFile());
        assertTrue("ogg 原件不受影响", ogg.isFile());
    }

    @Test
    public void enforceLimitFromPrelistedFactsEvictsOldestByNameWhenTimesTie() throws Exception {
        clean();
        // 两个 600 KiB 的 .ogg，总 1.2 MiB > 下限 1 MiB；都没有 addedAt 记录 → 按名字定序，先删 a.ogg
        File a = writeSparse(new File(musicDir(), "a.ogg"), 600L * 1024L);
        File b = writeSparse(new File(musicDir(), "b.ogg"), 600L * 1024L);
        long old = System.currentTimeMillis() - OLD_MS;
        assertTrue(a.setLastModified(old));
        assertTrue(b.setLastModified(old));

        List<CatalogScan.FileInfo> facts = CatalogScan.listFiles(musicDir());
        assertEquals(2, facts.size());
        DropStore.Eviction eviction = DropStore.enforceLimit(facts, DropCapacity.MIN_BYTES);

        assertEquals(1, eviction.files);
        assertEquals(600L * 1024L, eviction.bytes);
        assertFalse("a.ogg 被淘汰", a.isFile());
        assertTrue("b.ogg 留下", b.isFile());
    }

    @Test
    public void enforceLimitSkipsFilesStillInSettleWindow() throws Exception {
        clean();
        // 刚写入的两个文件（mtime=现在）不参与淘汰：总量 1.2 MiB 超限也不该删任何东西
        File a = writeSparse(new File(musicDir(), "a.ogg"), 600L * 1024L);
        File b = writeSparse(new File(musicDir(), "b.ogg"), 600L * 1024L);

        List<CatalogScan.FileInfo> facts = CatalogScan.listFiles(musicDir());
        DropStore.Eviction eviction = DropStore.enforceLimit(facts, DropCapacity.MIN_BYTES);
        assertEquals(0, eviction.files);
        assertTrue(a.isFile());
        assertTrue(b.isFile());
    }

    /**
     * G9-S6：扫描列出属性之后同名文件被替换，拒收治理必须重读当前属性并跳过，
     * 不能拿旧 Listing 的大小 / mtime 去挪当前这份新文件。
     */
    @Test
    public void rejectInvalidSkipsSameNameReplacedAfterListing() throws Exception {
        clean();
        long old = System.currentTimeMillis() - OLD_MS;
        File original = writeFile(new File(musicDir(), "song.mp3"), 8);
        assertTrue(original.setLastModified(old));
        List<CatalogScan.FileInfo> facts = CatalogScan.listFiles(musicDir());
        assertEquals(1, facts.size());

        File replacement = new File(musicDir(), "song.mp3");
        Files.write(replacement.toPath(), new byte[16]);
        assertTrue(replacement.setLastModified(old));

        int moved = DropStore.rejectInvalid(facts,
            DropCapacity.singleFileLimit(ServerSettings.bytes()), ServerSettings.formats());

        assertEquals("旧属性不能用来挪走替换后的同名文件", 0, moved);
        assertTrue(replacement.isFile());
        assertEquals(16L, replacement.length());
    }

    /**
     * G9-S6：超限淘汰同样要在删除前重读当前属性；列举后被替换的文件即使仍在旧
     * 淘汰名单里也必须跳过。
     */
    @Test
    public void enforceLimitSkipsFileReplacedAfterListing() throws Exception {
        clean();
        long old = System.currentTimeMillis() - OLD_MS;
        File a = writeSparse(new File(musicDir(), "a.ogg"), 600L * 1024L);
        File b = writeSparse(new File(musicDir(), "b.ogg"), 600L * 1024L);
        assertTrue(a.setLastModified(old));
        assertTrue(b.setLastModified(old));
        List<CatalogScan.FileInfo> facts = CatalogScan.listFiles(musicDir());
        assertEquals(2, facts.size());

        RandomAccessFile raf = new RandomAccessFile(a, "rw");
        try {
            raf.setLength(1024L);
        } finally {
            raf.close();
        }
        assertTrue(a.setLastModified(old));

        DropStore.Eviction eviction = DropStore.enforceLimit(facts, DropCapacity.MIN_BYTES);

        assertEquals("当前文件与列举快照不一致时不能淘汰", 0, eviction.files);
        assertTrue(a.isFile());
        assertTrue(b.isFile());
        assertEquals(1024L, a.length());
    }

    /**
     * 占用统计按目录指纹 + 5 秒 TTL 缓存；本类动过目录内容（这里走 purge）之后必须**显式**作废，
     * 否则目录 mtime 被还原时会把旧占用值继续报出来（TTL 还没过）。
     */
    @Test
    public void usageCacheIsInvalidatedByPurge() throws Exception {
        clean();
        File ogg = writeFile(new File(musicDir(), "a.ogg"), 128);
        assertTrue(ogg.isFile());
        File reject = new File(rejectDir(), "bad.mp3");
        assertTrue(rejectDir().isDirectory() || rejectDir().mkdirs());
        writeFile(reject, 16);
        long musicMtime = musicDir().lastModified();
        long rejectMtime = rejectDir().lastModified();

        DropStore.Usage before = DropStore.usage();
        DropStore.Usage rejectBefore = DropStore.rejectUsage();
        assertEquals(1, before.files);
        assertEquals(128L, before.bytes);
        assertEquals(1, rejectBefore.files);
        assertEquals(16L, rejectBefore.bytes);

        DropStore.PurgeResult purged = DropStore.purge();
        assertEquals(1, purged.files);
        assertEquals(1, purged.rejectFiles);

        // 把目录 mtime 还原：若缓存没被显式作废，指纹与 TTL 都还在，会读到旧的 1 个文件
        musicDir().setLastModified(musicMtime);
        rejectDir().setLastModified(rejectMtime);

        DropStore.Usage after = DropStore.usage();
        assertEquals("purge 后 usage 缓存必须被作废", 0, after.files);
        assertEquals(0L, after.bytes);
        assertEquals("purge 后 rejectUsage 缓存必须被作废", 0, DropStore.rejectUsage().files);
    }

    /**
     * G9-I6：同一毫秒里连续拒收同名失败品，落脚名不能撞；冲突时依次追加序号。
     */
    @Test
    public void rejectTargetSuffixesSameMillisecondCollisions() throws Exception {
        clean();
        File dir = rejectDir();
        assertTrue(dir.isDirectory() || dir.mkdirs());
        assertTrue(new File(dir, "dup.mp3").createNewFile());
        long now = 1700000000000L;

        File first = DropStore.rejectTarget("dup.mp3", now);
        assertEquals("dup-1700000000000.mp3", first.getName());
        assertTrue(first.createNewFile());

        File second = DropStore.rejectTarget("dup.mp3", now);
        assertEquals("dup-1700000000000-1.mp3", second.getName());
        assertTrue(second.createNewFile());

        File third = DropStore.rejectTarget("dup.mp3", now);
        assertEquals("dup-1700000000000-2.mp3", third.getName());
    }

    /**
     * G9-I6：同名文件连续挪进拒收区，两份都要留下，不能被后一次覆盖。
     */
    @Test
    public void moveToRejectKeepsBothSameNamedRejects() throws Exception {
        clean();
        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());

        File first = writeFile(new File(store, "same.ogg"), 3);
        assertTrue(DropStore.moveToReject(first, "test"));
        File second = writeFile(new File(store, "same.ogg"), 4);
        assertTrue(DropStore.moveToReject(second, "test"));

        File[] rejected = rejectDir().listFiles();
        assertEquals("两次同名拒收都应保留", 2, rejected.length);
        Set<String> sizes = new HashSet<String>();
        for (File file : rejected) {
            sizes.add(String.valueOf(file.length()));
        }
        assertTrue("第一份内容（3 字节）不能被覆盖", sizes.contains("3"));
        assertTrue("第二份内容（4 字节）应在", sizes.contains("4"));
    }

    /**
     * G9-S12：同步扫描（持 CatalogStore 锁）与超限淘汰（读 addedAt 要 CatalogStore 锁）
     * 并发运行时不能互相等死。两个线程各跑若干轮，超时 join 即判失败。
     */
    @Test
    public void concurrentRefreshAndEnforceLimitDoNotDeadlock() throws Exception {
        clean();
        File music = musicDir();
        for (int i = 0; i < 4; i++) {
            File file = writeFile(new File(music, "c" + i + ".ogg"), 64);
            assertTrue(file.setLastModified(System.currentTimeMillis() - OLD_MS));
        }
        assertTrue(CatalogStore.isTrusted());

        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread scanner = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    start.await();
                    for (int i = 0; i < 300; i++) {
                        CatalogStore.refreshIfChanged();
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        });
        Thread enforcer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    start.await();
                    for (int i = 0; i < 300; i++) {
                        DropStore.enforceLimit();
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        });
        scanner.setDaemon(true);
        enforcer.setDaemon(true);
        scanner.start();
        enforcer.start();
        start.countDown();
        scanner.join(10000L);
        enforcer.join(10000L);
        assertFalse("扫描线程未结束（疑似死锁）", scanner.isAlive());
        assertFalse("淘汰线程未结束（疑似死锁）", enforcer.isAlive());
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    private static void clean() {
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        File dir = configDir();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isDirectory()) {
                    deleteTree(file);
                } else {
                    file.delete();
                }
            }
        }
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

    private static File configDir() {
        return new File(root, Explainstone.MODID);
    }

    private static File musicDir() {
        File dir = new File(configDir(), "music");
        if (!dir.isDirectory()) {
            assertTrue(dir.mkdirs());
        }
        return dir;
    }

    private static File rejectDir() {
        return new File(configDir(), "rejected");
    }

    private static File writeFile(File file, int bytes) throws Exception {
        Files.write(file.toPath(), new byte[bytes]);
        return file;
    }

    private static File writeSparse(File file, long bytes) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(file, "rw");
        try {
            raf.setLength(bytes);
        } finally {
            raf.close();
        }
        return file;
    }
}
