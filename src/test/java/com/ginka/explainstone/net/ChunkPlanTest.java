package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * 分片算术。上传与下载共用一套规则，所以这里错一次会同时坏两个方向。
 *
 * <p>重点在三个边界：**空文件**（0 片，不是 1 片）、**整除**（别多出一片空包）、
 * **最后一片不满**（长度必须按剩余字节算，否则接收端会等一堆永远不来的数据）。
 */
public class ChunkPlanTest {

    private static final int CHUNK = ChunkPlan.CHUNK_BYTES;

    @Test
    public void emptyFileHasNoChunks() {
        assertEquals(0, ChunkPlan.chunkCount(0L, CHUNK));
        assertEquals(0, ChunkPlan.chunkCount(-1L, CHUNK));
    }

    @Test
    public void singleByteNeedsOneChunk() {
        assertEquals(1, ChunkPlan.chunkCount(1L, CHUNK));
        assertEquals(1, ChunkPlan.chunkLength(0, 1L, CHUNK));
    }

    @Test
    public void exactMultipleDoesNotAddEmptyChunk() {
        long total = CHUNK * 3L;
        assertEquals(3, ChunkPlan.chunkCount(total, CHUNK));
        assertEquals(CHUNK, ChunkPlan.chunkLength(2, total, CHUNK));
    }

    @Test
    public void remainderAddsOneChunk() {
        long total = CHUNK * 3L + 1L;
        assertEquals(4, ChunkPlan.chunkCount(total, CHUNK));
        assertEquals(1, ChunkPlan.chunkLength(3, total, CHUNK));
    }

    /** totalBytes 接近 Long.MAX_VALUE 时先减 1 再除，不能让加法溢出成负数（G9-I1）。 */
    @Test
    public void hugeTotalDoesNotOverflowChunkCount() {
        assertEquals(Integer.MAX_VALUE, ChunkPlan.chunkCount(Long.MAX_VALUE, CHUNK));
        assertEquals(Integer.MAX_VALUE, ChunkPlan.chunkCount(Long.MAX_VALUE, 1));
        assertTrue(ChunkPlan.chunkCount(Long.MAX_VALUE, CHUNK) > 0);
    }

    @Test
    public void chunkStartIsIndexTimesSize() {
        assertEquals(0L, ChunkPlan.chunkStart(0, CHUNK));
        assertEquals((long) CHUNK, ChunkPlan.chunkStart(1, CHUNK));
        assertEquals((long) CHUNK * 4L, ChunkPlan.chunkStart(4, CHUNK));
        try {
            ChunkPlan.chunkStart(-1, CHUNK);
            fail("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("index"));
        }
    }

    /** 越界索引返回 0 长度：调用方据此判"读完了"，而不是抛异常打断整条传输。 */
    @Test
    public void outOfRangeChunkLengthIsZero() {
        long total = CHUNK * 2L;
        assertEquals(0, ChunkPlan.chunkLength(2, total, CHUNK));
        assertEquals(0, ChunkPlan.chunkLength(-1, total, CHUNK));
        assertEquals(0, ChunkPlan.chunkLength(0, 0L, CHUNK));
    }

    @Test
    public void invalidChunkSizeRejected() {
        try {
            ChunkPlan.chunkCount(100L, 0);
            fail("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("chunkBytes"));
        }
    }

    @Test
    public void validIndexBoundaries() {
        long total = CHUNK * 2L;
        assertTrue(ChunkPlan.isValidIndex(0, total, CHUNK));
        assertTrue(ChunkPlan.isValidIndex(1, total, CHUNK));
        assertFalse(ChunkPlan.isValidIndex(2, total, CHUNK));
        assertFalse(ChunkPlan.isValidIndex(-1, total, CHUNK));
    }

    @Test
    public void progressPercentBasic() {
        assertEquals(0, ChunkPlan.progressPercent(0L, 1000L));
        assertEquals(50, ChunkPlan.progressPercent(500L, 1000L));
        assertEquals(100, ChunkPlan.progressPercent(1000L, 1000L));
        assertEquals(0, ChunkPlan.progressPercent(-5L, 1000L));
    }

    /** 收多了也夹在 100：进度条画到 103% 是界面事故。 */
    @Test
    public void progressPercentClamps() {
        assertEquals(100, ChunkPlan.progressPercent(1200L, 1000L));
    }

    /** 总量未知（0）时返回 100——"没有东西要等"，别永远停在 0% 让玩家以为卡住了。 */
    @Test
    public void unknownTotalMeansDone() {
        assertEquals(100, ChunkPlan.progressPercent(0L, 0L));
    }

    @Test
    public void completeOnlyWhenEnough() {
        assertFalse(ChunkPlan.isComplete(999L, 1000L));
        assertTrue(ChunkPlan.isComplete(1000L, 1000L));
        assertTrue(ChunkPlan.isComplete(0L, 0L));
    }

    @Test
    public void resumeFromWhereWeStopped() {
        long total = CHUNK * 4L;
        assertTrue(ChunkPlan.isResumable(2, 2, total, CHUNK));
        // 从头再来也允许：对端缓存被清了
        assertTrue(ChunkPlan.isResumable(0, 2, total, CHUNK));
    }

    /** 请求比已有更早的分片没有意义，还会重复占带宽。 */
    @Test
    public void resumeBeforeReceivedIsRejected() {
        long total = CHUNK * 4L;
        assertFalse(ChunkPlan.isResumable(1, 3, total, CHUNK));
    }

    @Test
    public void resumeOutOfRangeIsRejected() {
        long total = CHUNK * 2L;
        assertFalse(ChunkPlan.isResumable(2, 0, total, CHUNK));
        assertFalse(ChunkPlan.isResumable(-1, 0, total, CHUNK));
    }
}
