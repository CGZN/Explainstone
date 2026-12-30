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

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.ginka.explainstone.util.Log;

/**
 * U50 批次 3：CatalogPersistence 的直接行为（读盘编排、禁写门禁、重置与写回）。
 *
 * <p>完整读盘 / 认领 / 清扫链路已有 StoreAdoptTest、CatalogAsyncSeamTest、ServerAsyncIoTest
 * 从 CatalogStore 入口验证；这里钉住新类自己的边界：
 * <ol>
 *   <li>正常索引读取成功时门禁打开，写入被禁期删除回 {@code ok=false}，只打一次 error 日志；</li>
 *   <li>缺索引但 store 有实体时进禁写闸，日志只在每次读盘触发时打一次，reset 清掉去重位与退避；</li>
 *   <li>认领基线（adoptBaseline）关闭缺口、重开写入、版本严格大于闸前值并记脏；</li>
 *   <li>reset 先把攒着的延迟写盘交出去并等落完，再清内存与门禁状态。</li>
 * </ol>
 */
public class CatalogPersistenceTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;
    private Capture capture;

    /** 捕获口子：存 `level|message`，按前缀计数与查找。 */
    private static final class Capture implements Log.Sink {
        final List<String> lines = new ArrayList<String>();

        @Override
        public void log(String level, String message, Throwable error) {
            lines.add(level + "|" + message);
        }

        int count(String levelPrefix) {
            int n = 0;
            for (String raw : lines) {
                if (raw.startsWith(levelPrefix)) {
                    n++;
                }
            }
            return n;
        }
    }

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        capture = new Capture();
        Log.setSinkForTest(capture);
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
        capture.lines.clear();
    }

    @After
    public void tearDown() throws Exception {
        Log.clearSinkForTest();
        CatalogStore.setTaskQueueForTest(null);
        CatalogStore.setCodecProbeForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        WriteQueue.flushAndWait(5000L);
    }

    /** 有索引且能读出时：门禁打开，索引里没有缺口。 */
    @Test
    public void bootstrapLoadsIndexAndOpensWriteGate() throws Exception {
        writeFixture(1000L);
        CatalogStore.reset();
        CatalogStore.bootstrap();

        assertTrue(CatalogStore.isTrusted());
        assertTrue(CatalogStore.writesAllowed());
        assertFalse(CatalogStore.isIndexMissingRead());
        assertFalse(CatalogStore.indexMissing());
        TrackId id = TrackId.parseOrNull(HEX_A);
        assertNotNull(id);
        assertNotNull(CatalogStore.entryOf(id));
        assertEquals(1, CatalogStore.version());
    }

    /** 缺索引但 store/ 有实体：禁写闸落下，日志每次读盘只打一次，删条目被拒；reset 清掉去重位与退避。 */
    @Test
    public void missingIndexBlocksWritesAndLogsOnceUntilReset() throws Exception {
        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());
        Files.write(new File(store, HEX_A + ".ogg").toPath(), vorbisPage5s());
        CatalogStore.reset();
        capture.lines.clear();

        CatalogStore.bootstrap();
        assertFalse(CatalogStore.isTrusted());
        assertFalse(CatalogStore.writesAllowed());
        assertTrue(CatalogStore.indexMissing());
        assertTrue(CatalogStore.isIndexMissingRead());
        assertEquals(1, capture.count("error|catalog index lost but store has entities count="));

        // 退避期内再跑一次 bootstrap 不会重复撞坏盘，也不会再打一行
        CatalogStore.bootstrap();
        assertEquals(1, capture.count("error|catalog index lost but store has entities count="));

        TrackId id = TrackId.parseOrNull(HEX_A);
        CatalogStore.DeleteResult del = CatalogStore.deleteTrack(id, "tester");
        assertFalse("基线不可信时删条目必须被拒", del.ok);

        // reset 清掉去重位与下次重试时刻：下一次 bootstrap 会再报一次
        CatalogStore.reset();
        assertFalse(CatalogStore.indexMissing());
        assertFalse(CatalogStore.isIndexMissingRead());
        assertFalse(CatalogStore.writesAllowed());
        capture.lines.clear();
        CatalogStore.bootstrap();
        assertEquals(1, capture.count("error|catalog index lost but store has entities count="));
    }

    /** 认领基线：关闭缺口、重开写入、版本取闸前最大 +1、按是否改过记脏。 */
    @Test
    public void adoptBaselineReopensGateAndBumpsVersionAboveLastLoaded() throws Exception {
        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());
        Files.write(new File(store, HEX_A + ".ogg").toPath(), vorbisPage5s());
        CatalogStore.reset();
        CatalogStore.bootstrap();
        assertTrue(CatalogStore.indexMissing());
        assertFalse(CatalogStore.writesAllowed());

        synchronized (CatalogStore.class) {
            CatalogPersistence.adoptBaseline(true);
        }
        assertFalse(CatalogStore.indexMissing());
        assertTrue(CatalogStore.isTrusted());
        assertTrue(CatalogStore.writesAllowed());
        assertEquals(1, CatalogStore.version());
        assertTrue("认领改过条目要记脏以便广播", CatalogStore.takeDirty());
        assertFalse(CatalogStore.takeDirty());
    }

    /** reset 先把攒着的延迟写盘交出去并等落完，再清内存与门禁状态；下一次 bootstrap 读回新时长。 */
    @Test
    public void resetFlushesDeferredWriteAndReloadsNewDuration() throws Exception {
        writeFixture(1000L);
        CatalogStore.reset();
        CatalogStore.bootstrap();
        TrackId id = TrackId.parseOrNull(HEX_A);
        int before = CatalogStore.version();

        synchronized (CatalogStore.class) {
            CatalogMediaProbe.correctDuration(id, "old.ogg", 5000L, false);
        }
        assertEquals(before + 1, CatalogStore.version());
        assertTrue(CatalogStore.takeDirty());

        CatalogStore.reset();
        String written = new String(Files.readAllBytes(
            new File(configDir(), "index.ndjson").toPath()), StandardCharsets.UTF_8);
        assertTrue("reset 应先把延迟写盘交出去，实际索引=" + written, written.contains("\"durationMs\":5000"));
        assertFalse(CatalogStore.indexMissing());
        assertFalse(CatalogStore.isIndexMissingRead());
        assertFalse(CatalogStore.writesAllowed());
        assertFalse(CatalogStore.takeDirty());
        assertEquals(0, IndexLedger.version());

        CatalogStore.bootstrap();
        assertTrue(CatalogStore.isTrusted());
        assertEquals(5000L, CatalogStore.entryOf(id).durationMs());
        assertEquals(before + 1, CatalogStore.version());
    }

    /** 写一份索引 + store 实体夹具：old.ogg 时长 1000ms 或由参数决定。 */
    private static void writeFixture(long durationMs) throws Exception {
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());
        Files.write(new File(store, HEX_A + ".ogg").toPath(), vorbisPage5s());
        String entry = "{\"op\":\"put\",\"id\":\"" + HEX_A + "\",\"name\":\"old.ogg\","
            + "\"size\":58,\"durationMs\":" + durationMs
            + ",\"codec\":\"vorbis\",\"mtimeMs\":0,\"addedAt\":0}\n";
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
