package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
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
 * 时长上报的信任边界：
 * <ul>
 *   <li>服务端能从 {@code store/<id>.ogg} 页头算时长时，客户端报什么都不作数（也不能把已有值顶大）；</li>
 *   <li>服务端读不出时长时，只认第一个有效上报，后来的更大/更小值都不能覆盖。</li>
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
     * {@code sampleRate == 0} 时 OggCodec 认得出编码，但 OggDuration 算不出时长（退回客户端首报路径）。
     */
    private static byte[] vorbisPage(int sampleRate, long granule) {
        byte[] bytes = new byte[44];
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
        bytes[27] = 16; // packet length
        bytes[28] = 1;
        byte[] magic = "vorbis".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, bytes, 29, magic.length);
        bytes[39] = 2; // channels
        bytes[40] = (byte) sampleRate;
        bytes[41] = (byte) (sampleRate >>> 8);
        bytes[42] = (byte) (sampleRate >>> 16);
        bytes[43] = (byte) (sampleRate >>> 24);
        return bytes;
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

        // 任意玩家上报 30 分钟上限 / 更短值：都不能改动服务端算出的权威时长
        assertTrue(CatalogStore.reportDuration("five.ogg", 1_800_000L));
        assertEquals(5_000L, entryOf("five.ogg").durationMs());
        assertTrue(CatalogStore.reportDuration("five.ogg", 1_000L));
        assertEquals(5_000L, entryOf("five.ogg").durationMs());
    }

    @Test
    public void firstClientReportWinsWhenServerCannotParseDuration() throws Exception {
        TrackId id = TrackId.parseOrNull(HEX_B);
        byte[] bytes = vorbisPage(0, 0L); // 页结构认得出 Vorbis，但采样率 0 => 解析不出时长
        writeStore(HEX_B, bytes);
        CatalogStore.registerUploaded(id, "unknown.ogg", bytes.length, "bob",
            "uuid-b", 1L, true);
        assertEquals(0L, entryOf("unknown.ogg").durationMs());

        assertTrue(CatalogStore.reportDuration("unknown.ogg", 12_000L));
        assertEquals(12_000L, entryOf("unknown.ogg").durationMs());

        // 旧实现"只朝更长修正"：第二条 30 分钟会把值永久顶到上限。现在只认第一个。
        assertTrue(CatalogStore.reportDuration("unknown.ogg", 1_800_000L));
        assertEquals(12_000L, entryOf("unknown.ogg").durationMs());
        assertTrue(CatalogStore.reportDuration("unknown.ogg", 3_000L));
        assertEquals(12_000L, entryOf("unknown.ogg").durationMs());
    }
}
