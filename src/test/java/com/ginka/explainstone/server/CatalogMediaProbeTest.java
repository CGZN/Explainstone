package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * U50 批次 2：CatalogMediaProbe 的直接行为（时长改正、时长 / 编码后台探测的 pending 与代次）。
 *
 * <p>完整读盘 / 回填链路已有 CatalogAdoptAsyncTest、ServerAsyncIoTest、CatalogAsyncSeamTest
 * 从 CatalogStore 入口验证；这里钉住新类自己的状态机：同 id 在途不重复排、重置推进代次后
 * 旧结果丢弃、新代次结果回填缓存与索引，以及时长改正只在值变化时涨版本 / 记脏。
 */
public class CatalogMediaProbeTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        CatalogStore.setTaskQueueForTest(null);
        CatalogStore.setCodecProbeForTest(null);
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
        CatalogStore.setCodecProbeForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        WriteQueue.flushAndWait(5000L);
    }

    /** 时长改正：值变了才改索引 / 涨版本 / 记脏；同值、非正值、空 id 都是空操作。 */
    @Test
    public void correctDurationUpdatesIndexAndDirtyOnlyWhenChanged() throws Exception {
        writeFixture(1000L, true);
        CatalogStore.reset();
        CatalogStore.bootstrap();
        TrackId id = TrackId.parseOrNull(HEX_A);
        assertNotNull(id);
        assertEquals(1000L, CatalogStore.entryOf(id).durationMs());
        CatalogStore.takeDirty();
        int before = CatalogStore.version();

        synchronized (CatalogStore.class) {
            CatalogMediaProbe.correctDuration(id, "old.ogg", 5000L, false);
        }
        assertEquals(5000L, CatalogStore.entryOf(id).durationMs());
        assertEquals(before + 1, CatalogStore.version());
        assertTrue(CatalogStore.takeDirty());

        int after = CatalogStore.version();
        synchronized (CatalogStore.class) {
            CatalogMediaProbe.correctDuration(id, "old.ogg", 5000L, false);
            CatalogMediaProbe.correctDuration(id, "old.ogg", 0L, false);
            CatalogMediaProbe.correctDuration(null, "old.ogg", 5000L, false);
        }
        assertEquals("同值 / 非正值 / 空 id 不应再涨版本", after, CatalogStore.version());
        assertFalse(CatalogStore.takeDirty());
    }

    /** 时长探测：同 id 在途不重复排；重置后旧代次结果丢弃，新代次回填缓存并改正索引。 */
    @Test
    public void durationProbeDedupesAndResetDropsStaleEpoch() throws Exception {
        writeFixture(1000L, true);
        CatalogStore.reset();
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        TrackId id = TrackId.parseOrNull(HEX_A);

        assertFalse(CatalogStore.syncDurationFromFile("old.ogg"));
        assertEquals(1, queue.size());
        assertFalse(CatalogStore.syncDurationFromFile("old.ogg"));
        assertEquals("同一 id 在途时不重复排", 1, queue.size());

        ServerSessionEpoch.advance();
        synchronized (CatalogStore.class) {
            CatalogMediaProbe.resetDurationProbeState();
        }
        assertTrue(CatalogMediaProbe.DURATION_PENDING.isEmpty());
        assertFalse(CatalogStore.syncDurationFromFile("old.ogg"));
        assertEquals("pending 清掉后同 id 可重新排探测", 2, queue.size());

        queue.runNext();
        CatalogStore.applyDurationSyncs();
        assertEquals("旧代次时长结果应丢弃", 1000L, CatalogStore.entryOf(id).durationMs());
        assertFalse(CatalogMediaProbe.SERVER_DURATIONS.containsKey(id));

        queue.runNext();
        CatalogStore.applyDurationSyncs();
        assertEquals(5000L, CatalogStore.entryOf(id).durationMs());
        assertEquals(Long.valueOf(5000L), CatalogMediaProbe.SERVER_DURATIONS.get(id));
    }

    /** 编码探测：重置后旧代次结果丢弃，新代次结果改正编码并记脏。 */
    @Test
    public void codecProbeResetDropsStaleEpochAndBackfillsNewOne() throws Exception {
        writeFixture(5000L, false);
        CatalogStore.reset();
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        CatalogStore.setCodecProbeForTest(new CatalogStore.CodecProbe() {
            @Override
            public Codec detect(File entity) {
                return Codec.OPUS;
            }
        });
        TrackId id = TrackId.parseOrNull(HEX_A);

        CatalogStore.bootstrap();
        assertEquals("缺 codec 的条目排一个后台探测", 1, queue.size());
        assertEquals(Codec.VORBIS, CatalogStore.entryOf(id).codec());

        ServerSessionEpoch.advance();
        synchronized (CatalogStore.class) {
            CatalogMediaProbe.resetCodecProbeState();
        }
        assertTrue(CatalogMediaProbe.CODEC_PENDING.isEmpty());
        synchronized (CatalogStore.class) {
            CatalogMediaProbe.scheduleCodecProbes(Collections.singletonList(id));
        }
        assertEquals(2, queue.size());
        CatalogStore.takeDirty();

        queue.runNext();
        CatalogStore.applyCodecProbes();
        assertEquals("旧代次结果丢弃，保持 Vorbis 兜底", Codec.VORBIS, CatalogStore.entryOf(id).codec());

        queue.runNext();
        CatalogStore.applyCodecProbes();
        assertEquals(Codec.OPUS, CatalogStore.entryOf(id).codec());
        assertTrue("编码改正要记脏以便广播", CatalogStore.takeDirty());
    }

    /** 写一份索引 + store 实体夹具：old.ogg 时长 / 是否带 codec 字段由参数决定。 */
    private static void writeFixture(long durationMs, boolean withCodec) throws Exception {
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());
        byte[] page = vorbisPage5s();
        Files.write(new File(store, HEX_A + ".ogg").toPath(), page);
        String entry = "{\"op\":\"put\",\"id\":\"" + HEX_A + "\",\"name\":\"old.ogg\","
            + "\"size\":58,\"durationMs\":" + durationMs
            + (withCodec ? ",\"codec\":\"vorbis\"" : "")
            + ",\"mtimeMs\":0,\"addedAt\":0}\n";
        String index = "{\"op\":\"v\",\"v\":1}\n" + entry;
        Files.write(new File(configDir(), "index.ndjson").toPath(), index.getBytes(StandardCharsets.UTF_8));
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
