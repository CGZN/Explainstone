package com.ginka.explainstone.server;

import com.ginka.explainstone.media.TestOggPages;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 6.2.11 的周期扫描：目录列举与属性读取搬到后台线程后，**交回主线程的结果仍按原规则生效**
 * （新文件入哈希队列、不合格文件挪进 rejected/、下架的重扫会把目录里新放的东西登记上）。
 *
 * <p>用临时目录 + 真实文件跑：后台线程确实在跑 `CatalogScan.inspect`，不是只测一个空壳。
 */
public class CatalogScanAsyncTest {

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
    public void backgroundScanQueuesAndRegistersNewFiles() throws Exception {
        clean();
        writeVorbis(new File(musicDir(), "ok.ogg"), 1);

        assertTrue("基线可信且有目录可扫：应受理后台扫描", CatalogStore.requestRefreshAsync());
        pollUntil(new Condition() {
            @Override
            public boolean done() {
                return CatalogStore.size() == 1 && CatalogStore.hashQueueIdle();
            }
        });
        assertEquals("ok.ogg", CatalogStore.entries().get(0).name());
    }

    @Test
    public void backgroundScanRejectsInvalidAndNextBeatRegistersTheRest() throws Exception {
        clean();
        File mp3 = new File(musicDir(), "song.mp3");
        Files.write(mp3.toPath(), new byte[] {1, 2, 3});
        // 挪进 rejected/ 前有 5 秒 settle 窗口：把它拨老，模拟管理员拷进来的文件
        assertTrue(mp3.setLastModified(System.currentTimeMillis() - OLD_MS));
        writeVorbis(new File(musicDir(), "ok.ogg"), 2);

        assertTrue(CatalogStore.requestRefreshAsync());
        final File rejected = new File(rejectDir(), "song.mp3");
        pollUntil(new Condition() {
            @Override
            public boolean done() {
                return rejected.isFile();
            }
        });
        assertFalse("不合格文件应从投放口挪走", mp3.isFile());
        assertEquals("治理动过文件的这一拍不应用旧快照，等下一拍重扫", 0, CatalogStore.size());

        assertTrue("治理之后应能立刻再提交一次扫描", CatalogStore.requestRefreshAsync());
        pollUntil(new Condition() {
            @Override
            public boolean done() {
                return CatalogStore.size() == 1 && CatalogStore.hashQueueIdle();
            }
        });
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

    private interface Condition {
        boolean done();
    }

    /** 反复在主线程应用扫描结果 + 推哈希队列，直到条件成立或超时。 */
    private static void pollUntil(Condition condition) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            CatalogStore.applyScanned();
            CatalogStore.pumpHashQueue(true);
            if (condition.done()) {
                return;
            }
            Thread.sleep(5L);
        }
        fail("15 秒内没有等到后台扫描结果应用");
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
        bytes[40] = (byte) marker;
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
        bytes[27] = 7;
        byte[] packet = {1, 'v', 'o', 'r', 'b', 'i', 's'};
        System.arraycopy(packet, 0, bytes, 28, packet.length);
        return TestOggPages.seal(bytes, 35);
    }
}
