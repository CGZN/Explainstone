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

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.ginka.explainstone.util.Log;

/**
 * U53 第 1 批（决策 DN）：**异步下架**（/es delete）——主线程只取名字快照并提交后台删除，
 * 文件删除在后台线程，主线程在 {@link CatalogStore#applyDeletes()} 摘条目、记日志并回调。
 *
 * <p>用 {@link ManualTasks.ManualQueue} 手动推进调度，不靠真实线程与 sleep：
 * <ol>
 *   <li>调用立即返回，文件与条目在后台任务跑完前不动；</li>
 *   <li>后台删完文件后主线程应用才摘条目并只回调一次；</li>
 *   <li>换世界（{@link CatalogStore#reset()}）后的旧代次任务不删文件、不回调；</li>
 *   <li>未知 id 走立即失败结果，不占后台任务。</li>
 * </ol>
 */
public class CatalogDeleteAsyncTest {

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
        Log.clearSinkForTest();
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
        Log.clearSinkForTest();
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        WriteQueue.flushAndWait(5000L);
    }

    @Test
    public void asyncDeleteRemovesFilesInBackgroundThenAppliesAndCallsBackOnce() throws Exception {
        byte[] page = vorbisPage5s();
        TrackId id = TrackId.parseOrNull(HEX_A);
        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogRegistry.registerUploadedKnown(id, "gone.ogg", page.length, "alice", "uuid-a",
                1L, true, Codec.VORBIS, 5000L));
        File music = CatalogStore.musicDir();
        File store = CatalogStore.audioDir();
        assertTrue(music.isDirectory() || music.mkdirs());
        assertTrue(store.isDirectory() || store.mkdirs());
        File dropFile = new File(music, "gone.ogg");
        File entityFile = new File(store, id.hex() + ".ogg");
        Files.write(dropFile.toPath(), page);
        Files.write(entityFile.toPath(), page);

        final List<String> logs = new ArrayList<String>();
        Log.setSinkForTest(new Log.Sink() {
            @Override
            public void log(String level, String message, Throwable error) {
                logs.add(message);
            }
        });
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        final List<CatalogStore.DeleteResult> results = new ArrayList<CatalogStore.DeleteResult>();
        CatalogStore.deleteTrackAsync(id, "admin", new java.util.function.Consumer<CatalogStore.DeleteResult>() {
            @Override
            public void accept(CatalogStore.DeleteResult result) {
                results.add(result);
            }
        });

        assertEquals("下架任务应交给注入的后台队列", 1, queue.size());
        assertTrue("调用后回调还未到", results.isEmpty());
        assertTrue("后台任务未跑前投放口原件不动", dropFile.isFile());
        assertTrue("后台任务未跑前实体不动", entityFile.isFile());
        assertNotNull("后台任务未跑前条目仍在列表里", CatalogStore.entryOf(id));

        queue.runNext();
        assertFalse("后台应删掉投放口原件", dropFile.isFile());
        assertFalse("后台应删掉 store/ 实体", entityFile.isFile());
        assertTrue("后台任务完成后等主线程应用才回调", results.isEmpty());
        assertNotNull("主线程未应用前条目仍在列表里", CatalogStore.entryOf(id));

        CatalogStore.applyDeletes();
        assertEquals("主线程应用后应只回调一次", 1, results.size());
        CatalogStore.DeleteResult result = results.get(0);
        assertTrue(result.ok);
        assertEquals("gone.ogg", result.name);
        assertEquals(page.length * 2L, result.bytes);
        assertTrue(result.dropRemoved);
        assertTrue(result.entityRemoved);
        assertNull("应用后条目应被摘掉", CatalogStore.entryOf(id));
        assertTrue("下架应记入删除账本", CatalogStore.isDeleted(id));
        boolean logged = false;
        for (String line : logs) {
            if (line.contains("catalog delete name=gone.ogg")) {
                logged = true;
            }
        }
        assertTrue("应保留原 catalog delete 稳定日志关键字", logged);

        CatalogStore.applyDeletes();
        assertEquals("重复应用不得再次回调", 1, results.size());
    }

    @Test
    public void staleDeleteGenerationIsDiscardedOnReset() throws Exception {
        byte[] page = vorbisPage5s();
        TrackId id = TrackId.parseOrNull(HEX_A);
        assertEquals(TrackCatalog.AddResult.ADDED,
            CatalogRegistry.registerUploadedKnown(id, "gone.ogg", page.length, "alice", "uuid-a",
                1L, true, Codec.VORBIS, 5000L));
        File music = CatalogStore.musicDir();
        File store = CatalogStore.audioDir();
        assertTrue(music.isDirectory() || music.mkdirs());
        assertTrue(store.isDirectory() || store.mkdirs());
        File dropFile = new File(music, "gone.ogg");
        File entityFile = new File(store, id.hex() + ".ogg");
        Files.write(dropFile.toPath(), page);
        Files.write(entityFile.toPath(), page);

        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        final List<CatalogStore.DeleteResult> results = new ArrayList<CatalogStore.DeleteResult>();
        CatalogStore.deleteTrackAsync(id, "admin", new java.util.function.Consumer<CatalogStore.DeleteResult>() {
            @Override
            public void accept(CatalogStore.DeleteResult result) {
                results.add(result);
            }
        });
        assertEquals(1, queue.size());

        // 换世界：推进下架代次并清结果队列；旧任务晚到时不得删文件
        CatalogStore.reset();
        queue.runNext();
        CatalogStore.applyDeletes();
        assertTrue("旧代次任务不得删投放口原件", dropFile.isFile());
        assertTrue("旧代次任务不得删 store/ 实体", entityFile.isFile());
        assertTrue("旧代次结果不得回调", results.isEmpty());
    }

    @Test
    public void unknownIdFailsImmediatelyWithoutBackgroundTask() {
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        final List<CatalogStore.DeleteResult> results = new ArrayList<CatalogStore.DeleteResult>();
        TrackId id = TrackId.parseOrNull(HEX_A);
        CatalogStore.deleteTrackAsync(id, "admin", new java.util.function.Consumer<CatalogStore.DeleteResult>() {
            @Override
            public void accept(CatalogStore.DeleteResult result) {
                results.add(result);
            }
        });
        assertEquals("未知 id 不该提交后台删文件任务", 0, queue.size());
        CatalogStore.applyDeletes();
        assertEquals(1, results.size());
        assertFalse(results.get(0).ok);
        assertNull(results.get(0).name);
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
