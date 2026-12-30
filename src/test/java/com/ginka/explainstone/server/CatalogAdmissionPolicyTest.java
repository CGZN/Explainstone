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
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.ginka.explainstone.util.Log;

/**
 * U50 批次 0：**三入口各自对 {@code UNDECIDED}（读不到）的处置钉死**。
 *
 * <p>为什么先钉这个：拆分 `CatalogStore` 的根因是"合不合格"的判定散在多个入口。6.2.27 起判据
 * 统一由 {@code logic/AdmissionRules} 给三态，但三个入口对"读不到"的处理是场景差异（允许不同，
 * 但必须显式且不再变）：投放口放行（不替人删文件）、上传落盘拒收（残片读不到就是坏上传）、
 * 认领跳过不删（读不到不是判不合格）。批 1 把入口收进 `CatalogAdmission` 前，先把这三条口径
 * 用行为测试钉在现有入口上，拆分后必须原样绿。
 */
public class CatalogAdmissionPolicyTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        CatalogStore.setTaskQueueForTest(null);
        UploadStore.setTaskQueueForTest(null);
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.setAdmissionProbeForTest(null);
        CatalogStore.reset();
        UploadStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
    }

    @After
    public void tearDown() throws Exception {
        Log.clearSinkForTest();
        CatalogStore.setTaskQueueForTest(null);
        UploadStore.setTaskQueueForTest(null);
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.setAdmissionProbeForTest(null);
        UploadStore.reset();
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        WriteQueue.flushAndWait(5000L);
    }

    /** 投放口登记：读不到只算判不了 → 放行（登记进曲库，不替管理员删原件）。 */
    @Test
    public void dropEntryUndecidedIsAdmitted() throws Exception {
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        write(new File(music, "locked.ogg"), vorbisPage5s());
        CatalogStore.reset();

        ManualTasks.HashQueue hashes = new ManualTasks.HashQueue();
        HashPipeline.setTaskQueueForTest(hashes);
        HashPipeline.setEntityProbeForTest(new HashPipeline.EntityProbe() {
            @Override
            public OggCodec.Head headOf(File entity) {
                // 读不到：探一个不存在的路径，得到 readable=false 的结论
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

        assertEquals("投放口遇到 UNDECIDED 应放行登记", 1, CatalogStore.size());
        assertEquals("locked.ogg", CatalogStore.entries().get(0).name());
    }

    /** 上传落盘：残片是我们自己写的，读不到就是坏上传 → 拒收且打 why=unreadable。 */
    @Test
    public void uploadUndecidedIsRejected() throws Exception {
        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());
        File part = new File(store, HEX_A + ".ogg.part");
        File target = new File(store, HEX_A + ".ogg");
        assertFalse("夹具前提：残片不存在（探测结论是读不到）", part.exists());

        final List<String> lines = new ArrayList<String>();
        Log.setSinkForTest(new Log.Sink() {
            @Override
            public void log(String level, String message, Throwable error) {
                lines.add(level + "|" + message);
            }
        });
        UploadStore.FileResult result;
        try {
            result = UploadStore.finalizeUploadFile(part, target, 64L);
        } finally {
            Log.clearSinkForTest();
        }

        assertEquals("上传落盘遇到 UNDECIDED 必须拒收", UploadStore.FINALIZE_NOT_OGG, result.outcome);
        assertFalse("读不到的残片不得变成 store/ 实体", target.isFile());
        boolean logged = false;
        for (String line : lines) {
            if (line.startsWith("warn|upload reject ") && line.contains("why=unreadable")) {
                logged = true;
            }
        }
        assertTrue("上传 UNDECIDED 必须打 upload reject … why=unreadable，实际=" + lines, logged);
    }

    /** 认领 store：读不到只是判不了 → 跳过不认领、也不删实体（删了就丢一首好歌）。 */
    @Test
    public void storeAdoptUndecidedIsSkippedWithoutDeleting() throws Exception {
        File store = new File(configDir(), "store");
        File entity = new File(store, HEX_A + ".ogg");
        byte[] page = vorbisPage5s();
        write(entity, page);
        CatalogStore.reset();

        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        CatalogStore.setAdmissionProbeForTest(unreadableProbe());

        final AtomicReference<CatalogStore.AdoptResult> result =
            new AtomicReference<CatalogStore.AdoptResult>();
        CatalogStore.adoptStoreAsync(new java.util.function.Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult value) {
                result.set(value);
            }
        });
        while (!queue.isEmpty()) {
            queue.runNext();
            CatalogStore.applyAdoptions();
        }

        assertNotNull("认领应交付结果", result.get());
        assertTrue("这一轮认领应正常执行", result.get().ok);
        assertEquals("UNDECIDED 不得把文件认领进列表", 0, result.get().adopted);
        assertEquals("UNDECIDED 不得当成不合规删掉", 0, result.get().dropped);
        assertEquals(0, CatalogStore.size());
        assertTrue("UNDECIDED 必须保留 store 实体原样", entity.isFile());
        assertEquals(page.length, entity.length());
    }

    /** 认领 cache：读不到只是判不了 → 跳过不认领，cache 那份留在原地（cache/ 不是我们的目录）。 */
    @Test
    public void cacheAdoptUndecidedIsSkippedWithoutDeleting() throws Exception {
        File cache = new File(configDir(), "cache");
        File cached = new File(cache, HEX_B + ".ogg");
        byte[] page = vorbisPage5s();
        write(cached, page);
        CatalogStore.reset();

        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        CatalogStore.setAdmissionProbeForTest(unreadableProbe());

        final AtomicReference<CatalogStore.CacheAdoptResult> result =
            new AtomicReference<CatalogStore.CacheAdoptResult>();
        CatalogStore.adoptCacheAsync(new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult value) {
                result.set(value);
            }
        });
        while (!queue.isEmpty()) {
            queue.runNext();
            CatalogStore.applyAdoptions();
        }

        assertNotNull("收缓存应交付结果", result.get());
        assertTrue("这一轮收缓存应正常执行", result.get().ok);
        assertEquals(1, result.get().scanned);
        assertEquals("UNDECIDED 不得把缓存实体认领进列表", 0, result.get().adopted);
        assertEquals("UNDECIDED 应记入 skipped", 1, result.get().skipped);
        assertEquals(0, result.get().moved);
        assertEquals(0, CatalogStore.size());
        assertTrue("UNDECIDED 必须保留 cache 原文件", cached.isFile());
        assertEquals(page.length, cached.length());
        assertFalse("不得复制出 store/ 实体",
            new File(CatalogStore.audioDir(), HEX_B + ".ogg").isFile());
    }

    private static CatalogStore.AdmissionProbe unreadableProbe() {
        return new CatalogStore.AdmissionProbe() {
            @Override
            public OggCodec.Head probe(File file) {
                return OggCodec.probe(new File(file.getParentFile(), "no-such-head"));
            }
        };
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
}
