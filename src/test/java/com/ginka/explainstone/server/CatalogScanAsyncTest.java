package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 6.2.11 的周期扫描：目录列举与属性读取搬到后台线程后，**交回主线程的结果仍按原规则生效**
 * （新文件入哈希队列、不合格文件挪进 rejected/、下架的重扫会把目录里新放的东西登记上）。
 *
 * <p>调度口子换成手动队列（{@link CatalogStore#setTaskQueueForTest} /
 * {@link HashPipeline#setTaskQueueForTest}），提交 / 后台完成 / 主线程应用按确定步骤推进，
 * 不靠真实线程与 sleep 轮询。
 */
public class CatalogScanAsyncTest {

    private static final long OLD_MS = 60L * 1000L;

    private static File root;

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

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
    public static void setUp() throws Exception {
        root = CONFIG.root();
    }

    @After
    public void tearDown() {
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
    }

    @AfterClass
    public static void tearDownClass() {
        CatalogStore.reset();
    }

    @Test
    public void backgroundScanQueuesAndRegistersNewFiles() throws Exception {
        clean();
        writeVorbis(new File(musicDir(), "ok.ogg"), 1);
        ManualQueue queue = new ManualQueue();
        ManualHashQueue hashes = new ManualHashQueue();
        CatalogStore.setTaskQueueForTest(queue);
        HashPipeline.setTaskQueueForTest(hashes);

        assertTrue("基线可信且有目录可扫：应受理后台扫描", CatalogStore.requestRefreshAsync());
        assertEquals("提交后应有一个后台扫描任务在排队", 1, queue.size());
        queue.runNext();
        CatalogStore.applyScanned();
        runHashQueue(hashes);

        assertEquals(1, CatalogStore.size());
        assertEquals("ok.ogg", CatalogStore.entries().get(0).name());
        assertTrue(CatalogStore.hashQueueIdle());
    }

    @Test
    public void backgroundScanRejectsInvalidAndNextBeatRegistersTheRest() throws Exception {
        clean();
        File mp3 = new File(musicDir(), "song.mp3");
        Files.write(mp3.toPath(), new byte[] {1, 2, 3});
        // 挪进 rejected/ 前有 5 秒 settle 窗口：把它拨老，模拟管理员拷进来的文件
        assertTrue(mp3.setLastModified(System.currentTimeMillis() - OLD_MS));
        writeVorbis(new File(musicDir(), "ok.ogg"), 2);
        ManualQueue queue = new ManualQueue();
        ManualHashQueue hashes = new ManualHashQueue();
        CatalogStore.setTaskQueueForTest(queue);
        HashPipeline.setTaskQueueForTest(hashes);

        assertTrue(CatalogStore.requestRefreshAsync());
        assertEquals(1, queue.size());
        queue.runNext();
        CatalogStore.applyScanned();

        final File rejected = new File(rejectDir(), "song.mp3");
        assertTrue("不合格文件应从投放口挪走", rejected.isFile());
        assertFalse(mp3.isFile());
        assertEquals("治理动过文件的这一拍不应用旧快照，等下一拍重扫", 0, CatalogStore.size());
        assertEquals("治理后当前调用已自动重排下一轮扫描（G.8 A3）", 1, queue.size());
        assertFalse("已自动重排下一轮扫描，不应重复提交", CatalogStore.requestRefreshAsync());

        queue.runNext();
        CatalogStore.applyScanned();
        runHashQueue(hashes);
        assertEquals(1, CatalogStore.size());
        assertEquals("ok.ogg", CatalogStore.entries().get(0).name());
    }

    /** 扫描被拒（基线不可信）时不该提交后台任务，也不该把结果应用上去。 */
    @Test
    public void requestIsRefusedWhenBaselineIsUntrusted() throws Exception {
        clean();
        // store 里放一个实体但没有索引：闸触发、基线不可信
        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());
        Files.write(new File(store, "33f2ab75fae29b5853150cd06e1f203cab5e06c4.ogg").toPath(), vorbisPage());
        writeVorbis(new File(musicDir(), "ok.ogg"), 3);
        CatalogStore.reset();
        assertFalse(CatalogStore.isTrusted());
        assertFalse("基线不可信时后台扫描不该被提交", CatalogStore.requestRefreshAsync());
        CatalogStore.applyScanned();
        assertEquals(0, CatalogStore.size());
    }

    /** 推进哈希队列：投后台任务 → 跑哈希 → 主线程登记。 */
    private static void runHashQueue(ManualHashQueue hashes) {
        for (int i = 0; i < 8; i++) {
            CatalogStore.pumpHashQueue(true);
            while (!hashes.tasks.isEmpty()) {
                hashes.runNext();
            }
            CatalogStore.pumpHashQueue(true);
            if (CatalogStore.hashQueueIdle()) {
                return;
            }
        }
        fail("哈希队列未能推进到空闲");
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

    private static void writeVorbis(File file, int marker) throws Exception {
        byte[] bytes = vorbisPage();
        bytes[60] = (byte) marker;
        Files.write(file.toPath(), bytes);
    }

    /** 一个能被 OggCodec 认出的最小 Vorbis 页（与其它单测同一份字节）。 */
    private static byte[] vorbisPage() {
        byte[] bytes = new byte[64];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;
        bytes[26] = 1;
        bytes[27] = 30;
        byte[] packet = TestOggPages.vorbisHead();
        System.arraycopy(packet, 0, bytes, 28, packet.length);
        return TestOggPages.seal(bytes, 58);
    }
}
