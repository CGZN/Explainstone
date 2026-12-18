package com.ginka.explainstone.server;

import com.ginka.explainstone.media.TestOggPages;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 上传收尾搬到后台后的两段纯逻辑：
 * <ol>
 *   <li>{@link UploadStore#finalizeUploadFile}：页头校验 → 移动 → 解析编码 / 时长，失败清残片；</li>
 *   <li>{@link CatalogStore#registerUploadedKnown}：主线程用后台预解析好的 facts 登记，不再读盘。</li>
 * </ol>
 */
public class UploadStoreFinalizeTest {

    private static final String HEX_A = "1111111111111111111111111111111111111111";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    @BeforeClass
    public static void setUp() throws Exception {
        root = CONFIG.root();
    }

    @AfterClass
    public static void tearDown() {
        CatalogStore.reset();
    }

    /** 一页最小 Vorbis：采样率 44100、granule = 44100×5 → 时长 5000ms（与 RestoreDurationTest 同构）。 */
    private static byte[] vorbisPage5s() {
        byte[] bytes = new byte[44];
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
        bytes[27] = 16;
        bytes[28] = 1;
        byte[] magic = "vorbis".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, bytes, 29, magic.length);
        bytes[39] = 2;
        bytes[40] = (byte) 44100;
        bytes[41] = (byte) (44100 >>> 8);
        bytes[42] = (byte) (44100 >>> 16);
        bytes[43] = (byte) (44100 >>> 24);
        return TestOggPages.seal(bytes);
    }

    private static File workDir() {
        File dir = new File(root, "finalize-work");
        dir.mkdirs();
        return dir;
    }

    @Test
    public void finalizeMovesValidOggAndParsesFacts() throws Exception {
        File dir = workDir();
        byte[] page = vorbisPage5s();
        File part = new File(dir, "a.part");
        Files.write(part.toPath(), page);
        File target = new File(dir, "store-a.ogg");

        UploadStore.FileResult result = UploadStore.finalizeUploadFile(part, target, page.length);

        assertEquals(UploadStore.FINALIZE_OK, result.outcome);
        assertFalse("残片应已移动走", part.isFile());
        assertTrue(target.isFile());
        assertEquals(page.length, target.length());
        assertEquals(Codec.VORBIS, result.codec);
        assertEquals(5000L, result.durationMs);
    }

    @Test
    public void finalizeRejectsNotOggAndDeletesPart() throws Exception {
        File dir = workDir();
        File part = new File(dir, "b.part");
        Files.write(part.toPath(), new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        File target = new File(dir, "store-b.ogg");

        UploadStore.FileResult result = UploadStore.finalizeUploadFile(part, target, 8L);

        assertEquals(UploadStore.FINALIZE_NOT_OGG, result.outcome);
        assertFalse("不合格的上传残片必须删掉", part.isFile());
        assertFalse("不合格内容不能落成实体", target.isFile());
    }

    @Test
    public void finalizeReusesExistingSameSizeEntity() throws Exception {
        File dir = workDir();
        byte[] page = vorbisPage5s();
        File target = new File(dir, "store-c.ogg");
        Files.write(target.toPath(), page);
        File part = new File(dir, "c.part");
        Files.write(part.toPath(), page);

        UploadStore.FileResult result = UploadStore.finalizeUploadFile(part, target, page.length);

        assertEquals(UploadStore.FINALIZE_OK, result.outcome);
        assertFalse("内容已在实体上：临时文件丢弃", part.isFile());
        assertTrue(target.isFile());
        assertEquals(5000L, result.durationMs);
    }

    @Test
    public void registerUploadedKnownTrustsFactsWithoutDiskRead() throws Exception {
        clean();
        TrackId id = TrackId.parseOrNull(HEX_A);
        // 盘上故意没有 store/<id>.ogg：若实现仍去读文件，时长会变成 0 / 编码变成 UNKNOWN
        CatalogStore.registerUploadedKnown(id, "known.ogg", 1234L, "alice", "uuid-a", 1L,
            true, Codec.OPUS, 4321L);

        TrackEntry entry = null;
        for (TrackEntry candidate : CatalogStore.entries()) {
            if (candidate.id().equals(id)) {
                entry = candidate;
            }
        }
        assertTrue("条目应已登记", entry != null);
        assertEquals(4321L, entry.durationMs());
        assertEquals(Codec.OPUS, entry.codec());
        assertTrue("预解析结果进缓存：同步入口不读盘也能认", CatalogStore.syncDurationFromFile("known.ogg"));
    }

    private static void clean() {
        CatalogStore.reset();
        File dir = new File(root, Explainstone.MODID);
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
}
