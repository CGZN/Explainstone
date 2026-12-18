package com.ginka.explainstone.server;

import com.ginka.explainstone.media.TestOggPages;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 时长的信任边界：
 * <ul>
 *   <li>服务端能从 {@code store/&lt;id&gt;.ogg} 页头算时长时，以文件为权威值，同步入口可校正索引；</li>
 *   <li>服务端读不出时长时，客户端上报**不写全局索引**（只由 {@code REPORT_DURATION} 分支
 *       交给当前方块自己的时间轴兜底），索引保持 0 或旧值，反复上报也不会被写成 30 分钟。</li>
 * </ul>
 */
public class DurationReportTest {

    private static final String HEX_A = "1111111111111111111111111111111111111111";
    private static final String HEX_B = "2222222222222222222222222222222222222222";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    @Before
    public void setUp() throws Exception {
        clean();
    }

    @AfterClass
    public static void tearDown() {
        CatalogStore.reset();
    }

    private static File configDir() {
        return new File(CONFIG.root(), Explainstone.MODID);
    }

    private static void clean() {
        CatalogStore.reset();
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

    private static File writeStore(String hex, byte[] bytes) throws Exception {
        File dir = CatalogStore.audioDir();
        dir.mkdirs();
        File file = new File(dir, hex + ".ogg");
        Files.write(file.toPath(), bytes);
        return file;
    }

    /**
     * 一页最小 Vorbis 文件：采样率写在标识头第 12–15 字节，granulepos 写在页头第 6–13 字节。
     * granule 为 0 时 OggCodec 认得出编码，但 OggDuration 算不出时长（退回客户端首报路径）。
     */
    private static byte[] vorbisPage(int sampleRate, long granule) {
        byte[] bytes = new byte[58];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;
        bytes[5] = 0x02; // BOS
        for (int i = 0; i < 8; i++) {
            bytes[6 + i] = (byte) (granule >>> (8 * i));
        }
        bytes[14] = 1; // serial
        bytes[26] = 1; // 1 segment
        bytes[27] = 30; // packet length
        bytes[28] = 1;
        byte[] magic = "vorbis".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, bytes, 29, magic.length);
        bytes[39] = 2; // channels
        bytes[40] = (byte) sampleRate;
        bytes[41] = (byte) (sampleRate >>> 8);
        bytes[42] = (byte) (sampleRate >>> 16);
        bytes[43] = (byte) (sampleRate >>> 24);
        bytes[56] = (byte) 0xB8; // blocksize
        bytes[57] = 1; // framing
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

    @Test
    public void serverParsesDurationAndIgnoresClientClaims() throws Exception {
        TrackId id = TrackId.parseOrNull(HEX_A);
        byte[] bytes = vorbisPage(44100, 44100L * 5L); // 5 秒
        writeStore(HEX_A, bytes);
        CatalogStore.registerUploaded(id, "five.ogg", bytes.length, "alice",
            "uuid-a", 1L, true);
        TrackEntry entry = entryOf("five.ogg");
        assertEquals("文件页头算出的 5 秒应直接进索引", 5_000L, entry.durationMs());

        // 上报到达触发"按文件同步"：文件解析出的权威值保持 5 秒，不受任何客户端值影响
        assertTrue(CatalogStore.syncDurationFromFile("five.ogg"));
        assertEquals(5_000L, entryOf("five.ogg").durationMs());
        assertTrue(CatalogStore.syncDurationFromFile("five.ogg"));
        assertEquals(5_000L, entryOf("five.ogg").durationMs());
    }

    @Test
    public void clientReportNeverPersistsWhenServerCannotParseDuration() throws Exception {
        TrackId id = TrackId.parseOrNull(HEX_B);
        byte[] bytes = vorbisPage(44100, 0L); // 页结构认得出 Vorbis，但缺 granule => 解析不出时长
        writeStore(HEX_B, bytes);
        CatalogStore.registerUploaded(id, "unknown.ogg", bytes.length, "bob",
            "uuid-b", 1L, true);
        assertEquals(0L, entryOf("unknown.ogg").durationMs());

        // 解析不出：同步入口返回 false，索引保持 0，不再写"首个客户端上报值"
        assertFalse(CatalogStore.syncDurationFromFile("unknown.ogg"));
        assertEquals("客户端上报不得持久成全局索引时长", 0L, entryOf("unknown.ogg").durationMs());
        assertFalse(CatalogStore.syncDurationFromFile("unknown.ogg"));
        assertEquals(0L, entryOf("unknown.ogg").durationMs());
    }
}
