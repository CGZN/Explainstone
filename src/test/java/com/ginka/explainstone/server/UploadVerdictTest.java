package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.ginka.explainstone.logic.UploadQuota;
import com.ginka.explainstone.media.TrackId;

/**
 * U63：UploadStore 抽出的纯裁决（上限 / 配额 / 会话 / 所有权 / 状态校验）与旧内联口径等价。
 */
public class UploadVerdictTest {

    private static final long MB = 1024L * 1024L;

    @Test
    public void overStoreLimitMatchesAdmissionAndBoundaries() {
        assertFalse(UploadVerdict.overStoreLimit(600L, 300L, 100L, 1000L));
        assertTrue(UploadVerdict.overStoreLimit(600L, 300L, 101L, 1000L));
        assertFalse("limit <= 0 表示不限", UploadVerdict.overStoreLimit(Long.MAX_VALUE / 4L, 0L,
            100L, 0L));
        assertFalse(UploadVerdict.overStoreLimit(600L, 300L, 101L, 1001L));
        assertTrue(UploadVerdict.overStoreLimit(600L, 300L, 102L, 1001L));
        long[][] samples = {
            {0L, 0L, 1L, 1L},
            {1L, 0L, 0L, 1L},
            {10L, 20L, 30L, 59L},
            {10L, 20L, 30L, 60L},
            {10L, 20L, 30L, 0L}
        };
        for (int i = 0; i < samples.length; i++) {
            long[] s = samples[i];
            assertEquals("样本 " + i + " 应与 CatalogAdmission 一致",
                CatalogAdmission.overStoreLimit(s[0], s[1], s[2], s[3]),
                UploadVerdict.overStoreLimit(s[0], s[1], s[2], s[3]));
        }
    }

    @Test
    public void singleFileBytesAndNameRules() {
        assertTrue(UploadVerdict.positiveBytes(1L));
        assertFalse(UploadVerdict.positiveBytes(0L));
        assertFalse(UploadVerdict.positiveBytes(-1L));

        assertFalse(UploadVerdict.overSingleFileLimit(100L, 100L));
        assertTrue(UploadVerdict.overSingleFileLimit(101L, 100L));
        assertTrue(UploadVerdict.overSingleFileLimit(10L, 0L));

        assertTrue(UploadVerdict.validName("a.ogg"));
        assertFalse("路径分隔符必须拒收", UploadVerdict.validName("dir/a.ogg"));
        assertFalse("路径穿越必须拒收", UploadVerdict.validName("../x.ogg"));
        assertFalse("非 .ogg 后缀必须拒收", UploadVerdict.validName("a.txt"));
        assertFalse("空名字必须拒收", UploadVerdict.validName(""));
        assertFalse("null 名字必须拒收", UploadVerdict.validName(null));
    }

    @Test
    public void storeVerdictSkipsAlreadyPresentAndUnlimited() {
        UploadVerdict.StoreVerdict already = UploadVerdict.checkStoreLimit(true, false, 100L,
            900L, 100L, 1000L);
        assertFalse("目标已在盘上不占新空间", already.over);

        UploadVerdict.StoreVerdict inCatalog = UploadVerdict.checkStoreLimit(false, true, 100L,
            900L, 100L, 1000L);
        assertFalse("索引已有不占新空间", inCatalog.over);

        UploadVerdict.StoreVerdict unlimited = UploadVerdict.checkStoreLimit(false, false, 100L,
            900L, 100L, 0L);
        assertFalse("未设置上限不拦", unlimited.over);

        UploadVerdict.StoreVerdict exact = UploadVerdict.checkStoreLimit(false, false, 100L,
            800L, 100L, 1000L);
        assertFalse("恰好等于上限不超", exact.over);

        UploadVerdict.StoreVerdict over = UploadVerdict.checkStoreLimit(false, false, 101L,
            800L, 100L, 1000L);
        assertTrue(over.over);
        assertEquals(1001L, over.usedAndPending);
        assertEquals(1000L, over.limit);
    }

    @Test
    public void quotaVerdictsMatchLegacyUploadQuotaMath() {
        // 字节优先于曲目数
        UploadVerdict.QuotaVerdict both = UploadVerdict.checkQuota(UploadQuota.PER_PLAYER_BYTES, 60,
            1L);
        assertTrue("同时超两项时先判字节", both.overBytes);
        assertFalse("字节命中时不再判曲目数", both.overTracks);
        assertEquals(UploadQuota.PER_PLAYER_BYTES + 1L, both.usedBytes);
        assertEquals(61, both.usedTracks);

        long[][] byteSamples = {
            {0L, 0, MB},
            {199L * MB, 10, MB},
            {200L * MB, 0, 1L},
            {200L * MB, 0, 0L}
        };
        for (int i = 0; i < byteSamples.length; i++) {
            long[] s = byteSamples[i];
            UploadVerdict.QuotaVerdict got = UploadVerdict.checkQuota(s[0], (int) s[1], s[2]);
            CatalogAdmission.QuotaCheck expected = CatalogAdmission.uploadQuota(s[0] + s[2],
                (int) s[1] + 1);
            assertEquals("样本 " + i + " overBytes", expected.overBytes(), got.overBytes);
            assertEquals("样本 " + i + " overTracks", expected.overTracks(), got.overTracks);
            assertEquals("样本 " + i + " usedBytes", expected.usedBytes, got.usedBytes);
            assertEquals("样本 " + i + " usedTracks", expected.usedTracks, got.usedTracks);
        }

        // 恰好第 50 首放行，第 51 首超曲目数
        UploadVerdict.QuotaVerdict fit = UploadVerdict.checkQuota(0L,
            UploadQuota.PER_PLAYER_TRACKS - 1, 1L);
        assertFalse(fit.overBytes);
        assertFalse(fit.overTracks);
        assertEquals(UploadQuota.PER_PLAYER_TRACKS, fit.usedTracks);

        UploadVerdict.QuotaVerdict overTracks = UploadVerdict.checkQuota(0L,
            UploadQuota.PER_PLAYER_TRACKS, 1L);
        assertTrue(overTracks.overTracks);
        assertEquals(UploadQuota.PER_PLAYER_TRACKS + 1, overTracks.usedTracks);

        // 收尾登记前复核：入参已在途已含当前这一份（不再 +1 首）
        UploadVerdict.QuotaVerdict held = UploadVerdict.checkHeldQuota(
            199L * MB + 2L * MB, UploadQuota.PER_PLAYER_TRACKS);
        assertTrue(held.overBytes);
        assertFalse(held.overTracks);
        assertEquals(199L * MB + 2L * MB, held.usedBytes);
        assertEquals(UploadQuota.PER_PLAYER_TRACKS, held.usedTracks);
    }

    @Test
    public void sessionOwnershipAndTimedOutChecks() {
        assertFalse(UploadVerdict.sessionUsable(false, true, false));
        assertFalse(UploadVerdict.sessionUsable(true, false, false));
        assertFalse(UploadVerdict.sessionUsable(true, true, true));
        assertTrue(UploadVerdict.sessionUsable(true, true, false));

        TrackId a = TrackId.fromDigest(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14,
            15, 16, 17, 18, 19, 20});
        TrackId b = TrackId.fromDigest(new byte[] {2, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14,
            15, 16, 17, 18, 19, 20});
        assertTrue(UploadVerdict.sameTrack(a, a));
        assertFalse(UploadVerdict.sameTrack(a, b));
        assertFalse("声称 id 为 null 不匹配任何会话", UploadVerdict.sameTrack(null, a));

        assertTrue(UploadVerdict.eventActive(false, false));
        assertFalse(UploadVerdict.eventActive(true, false));
        assertFalse(UploadVerdict.eventActive(false, true));

        assertFalse(UploadVerdict.sessionTimedOut(600L, 0L, 600));
        assertTrue(UploadVerdict.sessionTimedOut(601L, 0L, 600));
        assertFalse(UploadVerdict.sessionTimedOut(260L, 0L, 600));
    }
}
