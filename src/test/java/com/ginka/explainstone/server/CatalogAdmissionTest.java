package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.AdoptRules;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.logic.UploadQuota;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * U50 批次 1：{@code CatalogAdmission} 的行为矩阵。
 *
 * <p>三块口径：① 三入口 × 三态（投放口放行 / 上传拒收 / 认领跳过不删）必须只差在
 * {@code UNDECIDED} 上；② 命名冲突（首选取历史名，冲突退哈希名，哈希名也被占才失败）
 * 与实体名判定；③ 配额与上限（每人字节 / 首数、先字节后首数、全局 storeLimitBytes、
 * 单文件上限）。已有入口行为测试（{@code CatalogAdmissionPolicyTest} 等）继续从旧入口验证，
 * 这里直接验证收口后的唯一入口。
 */
public class CatalogAdmissionTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";
    private static final String HEX_C = "558b7f33f842e6529c7f73824050fa81685dfc3b";
    private static final UUID PLAYER_ID =
        UUID.fromString("00000000-0000-0000-0000-0000000000e1");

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

    /** 三入口 × 三态矩阵：ACCEPT / REJECT 三处一致，只有 UNDECIDED 的处置按入口分开。 */
    @Test
    public void threeEntryPoliciesDifferOnlyOnUndecided() throws Exception {
        File work = new File(configDir(), "admission-cases");
        assertTrue(work.isDirectory() || work.mkdirs());
        File accepted = new File(work, "accepted.ogg");
        write(accepted, vorbisPage5s());
        File rejected = new File(work, "rejected.ogg");
        write(rejected, bytes("not an ogg page"));
        File missing = new File(work, "missing.ogg");
        assertFalse(missing.exists());

        OggCodec.Head acceptedHead = OggCodec.probe(accepted);
        OggCodec.Head rejectedHead = OggCodec.probe(rejected);
        OggCodec.Head undecidedHead = OggCodec.probe(missing);
        assertTrue(acceptedHead.readable && acceptedHead.codec != Codec.UNKNOWN);
        assertTrue(rejectedHead.readable && rejectedHead.codec == Codec.UNKNOWN);
        assertFalse(undecidedHead.readable);

        // ACCEPT：三入口都收
        assertFalse(CatalogAdmission.dropRejects(acceptedHead));
        assertNull(CatalogAdmission.uploadRejectReason(accepted));
        assertEquals(AdoptRules.Verdict.CLAIM,
            CatalogAdmission.adoptVerdict(HEX_A + ".ogg", accepted.length(), acceptedHead));

        // REJECT：三入口都判不合格（投放口拒收 / 上传 why=not-ogg / 认领 DROP_NOT_OGG）
        assertTrue(CatalogAdmission.dropRejects(rejectedHead));
        assertEquals("not-ogg", CatalogAdmission.uploadRejectReason(rejected));
        assertEquals(AdoptRules.Verdict.DROP_NOT_OGG,
            CatalogAdmission.adoptVerdict(HEX_B + ".ogg", rejected.length(), rejectedHead));

        // UNDECIDED：投放口放行、上传拒收并保留 why=unreadable、认领跳过不删
        assertFalse(CatalogAdmission.dropRejects(undecidedHead));
        assertEquals("unreadable", CatalogAdmission.uploadRejectReason(missing));
        assertEquals(AdoptRules.Verdict.SKIP_UNREADABLE,
            CatalogAdmission.adoptVerdict(HEX_B + ".ogg", 1024L, undecidedHead));
    }

    /** 认领取名：首选（清洗后）可用就采用；被别的条目占用退回哈希名；哈希名也被占才失败。 */
    @Test
    public void namingRulesPreferHistoryThenHashAndDetectConflicts() throws Exception {
        HistoryLog.clear();
        TrackId idA = TrackId.parseOrNull(HEX_A);
        TrackId idB = TrackId.parseOrNull(HEX_B);
        TrackId idC = TrackId.parseOrNull(HEX_C);
        assertNull("没有历史时返回 null", CatalogAdmission.historyNameOf(idA));
        assertEquals("首选名不冲突时直接采用（并做清洗）", "fresh.ogg",
            CatalogAdmission.adoptedName(idB, "  fresh.ogg  "));
        assertEquals("非法首选名退回哈希名", HEX_B + ".ogg",
            CatalogAdmission.adoptedName(idB, "../bad.ogg"));

        assertEquals(TrackCatalog.AddResult.ADDED, CatalogStore.registerUploadedKnown(idA,
            "taken.ogg", 100L, "alice", PLAYER_ID.toString(), 1L, false, Codec.VORBIS, 5000L));
        assertEquals("首选名被别人占用时退回哈希名", HEX_B + ".ogg",
            CatalogAdmission.adoptedName(idB, "taken.ogg"));

        HistoryLog.record(idB, History.Kind.UPLOADED, "history.ogg", "alice");
        assertEquals("history.ogg", CatalogAdmission.historyNameOf(idB));
        assertEquals("历史名优先于哈希名", "history.ogg",
            CatalogAdmission.adoptedName(idB, CatalogAdmission.historyNameOf(idB)));

        assertEquals(TrackCatalog.AddResult.ADDED, CatalogStore.registerUploadedKnown(idC,
            HEX_B + ".ogg", 100L, "alice", PLAYER_ID.toString(), 2L, false, Codec.VORBIS, 5000L));
        assertNull("首选名与哈希名都被别人占用时返回 null",
            CatalogAdmission.adoptedName(idB, "taken.ogg"));
        assertEquals("历史名仍可用时不受哈希名冲突影响", "history.ogg",
            CatalogAdmission.adoptedName(idB, CatalogAdmission.historyNameOf(idB)));

        assertTrue(CatalogAdmission.isEntityName(HEX_A + ".ogg"));
        assertTrue(CatalogAdmission.isEntityName((HEX_A + ".ogg").toUpperCase(Locale.ROOT)));
        assertFalse(CatalogAdmission.isEntityName(null));
        assertFalse(CatalogAdmission.isEntityName("short.ogg"));
        assertFalse(CatalogAdmission.isEntityName(HEX_A + ".mp3"));
        assertFalse(CatalogAdmission.isEntityName("zzfab75fae29b5853150cd06e1f203cab5e06c4.ogg"));
    }

    /** 每人配额边界与优先顺序：含本次新增后等于上限可收，先报字节后报首数。 */
    @Test
    public void uploadQuotaKeepsBoundaryAndBytePriority() {
        CatalogAdmission.QuotaCheck fitsBytes = CatalogAdmission.uploadQuota(
            UploadQuota.PER_PLAYER_BYTES, 1);
        assertTrue(fitsBytes.fits());
        assertFalse(fitsBytes.overBytes());
        assertFalse(fitsBytes.overTracks());
        assertEquals(UploadQuota.PER_PLAYER_BYTES, fitsBytes.usedBytes);
        assertEquals(1, fitsBytes.usedTracks);

        CatalogAdmission.QuotaCheck overBytes = CatalogAdmission.uploadQuota(
            UploadQuota.PER_PLAYER_BYTES + 1L, 1);
        assertFalse(overBytes.fits());
        assertTrue(overBytes.overBytes());
        assertFalse(overBytes.overTracks());
        assertEquals(UploadQuota.PER_PLAYER_BYTES + 1L, overBytes.usedBytes);

        CatalogAdmission.QuotaCheck fitsTracks = CatalogAdmission.uploadQuota(0L,
            UploadQuota.PER_PLAYER_TRACKS);
        assertTrue(fitsTracks.fits());
        assertFalse(fitsTracks.overTracks());

        CatalogAdmission.QuotaCheck overTracks = CatalogAdmission.uploadQuota(0L,
            UploadQuota.PER_PLAYER_TRACKS + 1);
        assertFalse(overTracks.fits());
        assertFalse(overTracks.overBytes());
        assertTrue(overTracks.overTracks());
        assertEquals(UploadQuota.PER_PLAYER_TRACKS + 1, overTracks.usedTracks);

        CatalogAdmission.QuotaCheck both = CatalogAdmission.uploadQuota(
            UploadQuota.PER_PLAYER_BYTES + 1L, UploadQuota.PER_PLAYER_TRACKS + 1);
        assertTrue("两样都超时先报字节", both.overBytes());
        assertFalse(both.overTracks());
    }

    /** 全局上限（含在途）与单文件上限：边界、取值来源都只经 CatalogAdmission。 */
    @Test
    public void storeLimitAndSingleFileLimitUseTheSameBoundary() {
        assertFalse(CatalogAdmission.overStoreLimit(Long.MAX_VALUE / 4, 0L, 1L, 0L));
        assertFalse(CatalogAdmission.overStoreLimit(1L, 1L, 1L, -1L));
        assertFalse("恰好等于上限可以收",
            CatalogAdmission.overStoreLimit(600L, 300L, 100L, 1000L));
        assertTrue("多 1 字节就超",
            CatalogAdmission.overStoreLimit(600L, 300L, 101L, 1000L));

        long limit = CatalogAdmission.singleFileLimit();
        assertEquals(DropCapacity.singleFileLimit(ServerSettings.bytes()), limit);
        assertFalse("恰好等于单文件上限可以收",
            CatalogAdmission.overSingleFileLimit(limit, limit));
        assertTrue("超过单文件上限 1 字节就拒",
            CatalogAdmission.overSingleFileLimit(limit + 1L, limit));
        assertEquals(ServerSettings.storeBytes(), CatalogAdmission.storeLimitBytes());
    }

    /** 曲库 / 玩家用量计账经唯一入口，CatalogStore 公开方法保持原值转发。 */
    @Test
    public void uploadedAccountingFlowsThroughSingleEntry() throws Exception {
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        assertEquals(TrackCatalog.AddResult.ADDED, CatalogStore.registerUploadedKnown(id,
            "song.ogg", page.length, "alice", PLAYER_ID.toString(), 1L, true,
            Codec.VORBIS, 5000L));

        assertEquals(page.length, CatalogStore.storeBytes());
        assertEquals(page.length, CatalogAdmission.storeBytes());
        assertEquals(page.length, CatalogStore.uploadedBytesOf(PLAYER_ID.toString()));
        assertEquals(page.length, CatalogAdmission.uploadedBytesOf(PLAYER_ID.toString()));
        assertEquals(1, CatalogStore.uploadedCountOf(PLAYER_ID.toString()));
        assertEquals(1, CatalogAdmission.uploadedCountOf(PLAYER_ID.toString()));
        assertNull(CatalogAdmission.historyNameOf(null));
        assertEquals(0L, CatalogAdmission.uploadedBytesOf(UUID.randomUUID().toString()));
        assertEquals(0, CatalogAdmission.uploadedCountOf(UUID.randomUUID().toString()));
        assertEquals(0L, CatalogAdmission.uploadedBytesOf(""));
        assertEquals(0, CatalogAdmission.uploadedCountOf(null));
    }

    private static TrackId idOf(byte[] data) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(data);
        return Hasher.finish(digest);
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

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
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
