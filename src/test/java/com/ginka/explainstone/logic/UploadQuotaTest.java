package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 队列准入的那点算术：**都传完之后不超配额**。
 *
 * <p>这一条判错的两个方向都很难看：太松 → 排进去的挨个被服务端拒收；太紧 → 明明还能传却排不进队。
 * 所以边界（正好等于上限）单独成条。
 */
public class UploadQuotaTest {

    private static final long MB = 1024L * 1024L;

    @Test
    public void fitsWhenThereIsRoom() {
        assertEquals(UploadQuota.Verdict.FITS,
            UploadQuota.admit(0L, 0, 5L * MB));
    }

    @Test
    public void exactlyAtTheByteLimitStillFits() {
        // 服务端判的是 used + total > limit，等于上限是收的；这边必须同一套口径
        assertEquals(UploadQuota.Verdict.FITS,
            UploadQuota.admit(UploadQuota.PER_PLAYER_BYTES - 5L * MB, 1, 5L * MB));
    }

    @Test
    public void oneByteOverIsRefused() {
        assertEquals(UploadQuota.Verdict.BYTES,
            UploadQuota.admit(UploadQuota.PER_PLAYER_BYTES - 5L * MB, 1, 5L * MB + 1L));
    }

    @Test
    public void lastTrackStillFits() {
        assertEquals(UploadQuota.Verdict.FITS,
            UploadQuota.admit(0L, UploadQuota.PER_PLAYER_TRACKS - 1, 1L));
    }

    @Test
    public void oneTrackTooManyIsRefused() {
        assertEquals(UploadQuota.Verdict.TRACKS,
            UploadQuota.admit(0L, UploadQuota.PER_PLAYER_TRACKS, 1L));
    }

    @Test
    public void bytesAreJudgedBeforeTracks() {
        // 两边都满时先报哪一条：与服务端一致，先字节——玩家先看到的就是真正拦下他的那一条
        assertEquals(UploadQuota.Verdict.BYTES,
            UploadQuota.admit(UploadQuota.PER_PLAYER_BYTES, UploadQuota.PER_PLAYER_TRACKS, 1L));
    }

    @Test
    public void negativeSizeCountsAsZero() {
        assertEquals(UploadQuota.Verdict.FITS,
            UploadQuota.admit(UploadQuota.PER_PLAYER_BYTES, 0, -1L));
    }

    // ---- 队列剪枝：哪些还排得下 ----

    @Test
    public void keepableKeepsEverythingWhenItFits() {
        long[] sizes = {10L, 20L, 30L};
        int[] keep = UploadQuota.keepable(sizes, 0L, 0);
        assertEquals(3, keep.length);
        assertEquals(0, keep[0]);
        assertEquals(2, keep[2]);
    }

    @Test
    public void keepableSkipsOneBigFileButKeepsSmallerOnesAfterIt() {
        // 贪心，不是前缀截断：第 1 首放不下，第 2 首更小、仍然放得下
        long[] sizes = {UploadQuota.PER_PLAYER_BYTES + 1L, 1L, 2L};
        int[] keep = UploadQuota.keepable(sizes, 0L, 0);
        assertEquals(2, keep.length);
        assertEquals(1, keep[0]);
        assertEquals(2, keep[1]);
    }

    @Test
    public void keepableStopsAtTrackLimit() {
        long[] sizes = {1L, 1L, 1L};
        int[] keep = UploadQuota.keepable(sizes, 0L, UploadQuota.PER_PLAYER_TRACKS - 1);
        // 只剩最后一个名额：只有第一首留下
        assertEquals(1, keep.length);
        assertEquals(0, keep[0]);
    }

    @Test
    public void keepableCountsCumulativeBytes() {
        // 已用 + 队里的累计跨过上限：前面的留下、再后面的超了
        long held = UploadQuota.PER_PLAYER_BYTES - 10L;
        long[] sizes = {4L, 4L, 4L};
        int[] keep = UploadQuota.keepable(sizes, held, 0);
        assertEquals(2, keep.length);
        assertEquals(0, keep[0]);
        assertEquals(1, keep[1]);
    }

    @Test
    public void keepableOnEmptyQueue() {
        assertEquals(0, UploadQuota.keepable(new long[0], 0L, 0).length);
        assertEquals(0, UploadQuota.keepable(null, 0L, 0).length);
    }

    @Test
    public void zeroSizedTrackStillTakesASlot() {
        // 0 字节也占一个曲目名额
        long[] sizes = {0L, 0L};
        int[] keep = UploadQuota.keepable(sizes, 0L, UploadQuota.PER_PLAYER_TRACKS - 1);
        assertEquals(1, keep.length);
    }
}
