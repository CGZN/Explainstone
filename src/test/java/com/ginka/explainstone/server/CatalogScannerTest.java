package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * U50 批次 2：CatalogScanner 的直接行为（store/ 名单检查与扫描状态机重置）。
 *
 * <p>周期扫描 / 手动重扫的完整链路已有 CatalogScanAsyncTest、CatalogAsyncSeamTest、
 * ServerAsyncIoTest 从 CatalogStore 入口验证；这里补两类新类自己的边界：
 * 后台线程只读的 store/ 名单列举（只认放错的 .ogg、不 stat 子目录与非 ogg），以及
 * 代次重置后旧扫描结果不再生效、在途标志可以重新提交。
 */
public class CatalogScannerTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
    }

    @After
    public void tearDown() throws Exception {
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        WriteQueue.flushAndWait(5000L);
    }

    /** store/ 名单：只报"普通文件 + .ogg 结尾 + 不是实体名"的放错文件。 */
    @Test
    public void inspectStoreCountsOnlyStrayOggFiles() throws Exception {
        File store = CatalogStore.audioDir();
        assertTrue(store.isDirectory() || store.mkdirs());
        File entity = new File(store, HEX_A + ".ogg");
        Files.write(entity.toPath(), new byte[] {1});
        File stray = new File(store, "stray.ogg");
        Files.write(stray.toPath(), new byte[] {1});
        File upper = new File(store, "LOOSE.OGG");
        Files.write(upper.toPath(), new byte[] {1});
        File dirLike = new File(store, "dir.ogg");
        assertTrue(dirLike.isDirectory() || dirLike.mkdirs());
        File note = new File(store, "note.txt");
        Files.write(note.toPath(), new byte[] {1});

        CatalogScanner.StoreView view = CatalogScanner.inspectStore(store);
        assertNotNull(view.names);
        assertEquals(5, view.names.length);
        assertEquals(2, view.strayCount);
        assertTrue(view.strayFound.contains(stray.getAbsolutePath()));
        assertTrue(view.strayFound.contains(upper.getAbsolutePath()));
        assertFalse(view.strayFound.contains(entity.getAbsolutePath()));
        assertFalse(view.strayFound.contains(dirLike.getAbsolutePath()));
        assertFalse(view.strayFound.contains(note.getAbsolutePath()));

        CatalogScanner.StoreView missing =
            CatalogScanner.inspectStore(new File(configDir(), "missing-store"));
        assertNotNull(missing.names);
        assertEquals(0, missing.names.length);
        assertEquals(0, missing.strayCount);
        assertEquals("", missing.strayFound);
    }

    /** store/ 放错目录提示按文本去重：文本变了才更新，没变保持原样。 */
    @Test
    public void applyStoreViewLogsOnlyChangedText() throws Exception {
        CatalogScanner.applyStoreView(new CatalogScanner.StoreView(new String[0], 0, ""));
        assertEquals("0:", CatalogScanner.lastStrayLog);
        CatalogScanner.StoreView stray =
            new CatalogScanner.StoreView(new String[] {"x.ogg"}, 1, "/tmp/x.ogg");
        CatalogScanner.applyStoreView(stray);
        assertEquals("1:/tmp/x.ogg", CatalogScanner.lastStrayLog);
        CatalogScanner.applyStoreView(stray);
        assertEquals("1:/tmp/x.ogg", CatalogScanner.lastStrayLog);
        CatalogScanner.applyStoreView(new CatalogScanner.StoreView(new String[0], 0, ""));
        assertEquals("0:", CatalogScanner.lastStrayLog);
    }

    /** 推进代次并 resetScanState 清结果队列 / 在途标志：旧任务回来不生效，新提交可再受理。 */
    @Test
    public void resetScanStateDropsStaleResultAndClearsInFlight() throws Exception {
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        Files.write(new File(music, "ok.ogg").toPath(), vorbisPage());
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        assertTrue(CatalogStore.requestRefreshAsync());
        assertEquals(1, queue.size());
        assertTrue(CatalogScanner.scanInFlight);
        ServerSessionEpoch.advance();
        synchronized (CatalogStore.class) {
            CatalogScanner.resetScanState();
        }
        assertFalse(CatalogScanner.scanInFlight);
        assertTrue(CatalogScanner.SCAN_RESULTS.isEmpty());
        assertTrue(CatalogScanner.PENDING_RESCANS.isEmpty());

        queue.runNext();
        CatalogStore.applyScanned();
        assertEquals("旧代次结果应被丢弃，不推进扫描计数", 0, CatalogScanner.scanCount);
        assertEquals(Long.MIN_VALUE, CatalogScanner.lastFingerprint);

        assertTrue("重置清掉在途标志后应能重新提交", CatalogStore.requestRefreshAsync());
        queue.runNext();
        CatalogStore.applyScanned();
        assertEquals(1, CatalogScanner.scanCount);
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
