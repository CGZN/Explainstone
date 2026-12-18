package com.ginka.explainstone.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.net.ChunkPlan;

/**
 * 下载状态机。核心保证只有一条：**没下完不许播**。
 *
 * <p>0.7.x 里"点了播放没声音、也不报错"的一大来源就是"文件没下完就建了声源"。把这件事变成
 * {@link DownloadJob#isReady()} 一个布尔量之后，界面和引擎都不可能绕过它。
 */
public class DownloadJobTest {

    private static final int CHUNK = 1024;
    /** 两片整：1024 + 1024。 */
    private static final long TWO_CHUNKS = CHUNK * 2L;

    private static DownloadJob job() {
        return new DownloadJob("a1b2", TWO_CHUNKS, CHUNK);
    }

    @Test
    public void startsQueued() {
        DownloadJob job = job();
        assertEquals(DownloadJob.State.QUEUED, job.state());
        assertEquals(0, job.progressPercent());
        assertEquals(0, job.expectedChunkIndex());
        assertEquals(2, job.totalChunks());
        assertFalse(job.isReady());
        assertFalse(job.canRetry());
    }

    @Test
    public void beginStartsDownloading() {
        DownloadJob job = job();
        assertTrue(job.begin());
        assertEquals(DownloadJob.State.DOWNLOADING, job.state());
        assertFalse("重复点击不该重开", job.begin());
    }

    @Test
    public void sequentialChunksReachReady() {
        DownloadJob job = job();
        job.begin();

        assertTrue(job.acceptChunk(0, CHUNK));
        assertEquals(50, job.progressPercent());
        assertEquals(1, job.expectedChunkIndex());

        assertTrue(job.acceptChunk(1, CHUNK));
        assertEquals(100, job.progressPercent());
        assertTrue(job.complete());
        assertTrue(job.isReady());
        assertEquals(TWO_CHUNKS, job.receivedBytes());
    }

    /** 乱序立刻判失败：我们的传输本来就是串行的，重排只会让校验与内存都变复杂。 */
    @Test
    public void outOfOrderChunkFails() {
        DownloadJob job = job();
        job.begin();

        assertFalse(job.acceptChunk(1, CHUNK));
        assertTrue(job.lastError().contains("乱序"));
        assertEquals(1, job.attempts());
        assertEquals(DownloadJob.State.QUEUED, job.state());
    }

    @Test
    public void wrongLengthFails() {
        DownloadJob job = job();
        job.begin();

        assertFalse(job.acceptChunk(0, CHUNK - 1));
        assertTrue(job.lastError().contains("长度不符"));
        assertEquals(0, job.receivedChunks());
    }

    /** 三次失败后停在 FAILED，不再自动重试——坏文件不该无限占带宽。 */
    @Test
    public void threeFailuresStopTheJob() {
        DownloadJob job = job();
        job.begin();
        job.acceptChunk(1, CHUNK);   // 第 1 次
        job.begin();
        job.acceptChunk(1, CHUNK);   // 第 2 次
        job.begin();
        job.acceptChunk(1, CHUNK);   // 第 3 次

        assertEquals(DownloadJob.MAX_ATTEMPTS, job.attempts());
        assertEquals(DownloadJob.State.FAILED, job.state());
        assertTrue(job.canRetry());
    }

    @Test
    public void retryClearsFailureButKeepsProgress() {
        DownloadJob job = job();
        job.begin();
        job.acceptChunk(0, CHUNK);
        job.fail("网络断了");
        job.fail("网络断了");
        job.fail("网络断了");
        assertTrue(job.isFailed());

        assertTrue(job.retry());
        assertEquals(DownloadJob.State.QUEUED, job.state());
        assertEquals(0, job.attempts());
        assertEquals("", job.lastError());
        assertEquals(CHUNK, job.receivedBytes());
        assertEquals(1, job.expectedChunkIndex());
        assertFalse(job.retry());
    }

    /** 没下完就点"完成"：必须失败，不能进 READY。 */
    @Test
    public void completeWithMissingBytesFails() {
        DownloadJob job = job();
        job.begin();
        job.acceptChunk(0, CHUNK);

        assertFalse(job.complete());
        assertFalse(job.isReady());
        assertTrue(job.lastError().contains("数据不完整"));
    }

    /** 空文件：没有分片，直接 READY（否则界面永远停在"下载中 0%"）。 */
    @Test
    public void emptyFileIsReadyImmediately() {
        DownloadJob job = new DownloadJob("empty", 0L, CHUNK);
        assertEquals(100, job.progressPercent());
        assertTrue(job.begin());
        assertTrue(job.isReady());
    }

    @Test
    public void abortClearsPartialData() {
        DownloadJob job = job();
        job.begin();
        job.acceptChunk(0, CHUNK);

        job.abort();

        assertTrue(job.isFailed());
        assertEquals(0L, job.receivedBytes());
        assertEquals(0, job.receivedChunks());
        assertTrue(job.lastError().contains("取消"));
    }

    @Test
    public void errorTextIsTruncatedForUi() {
        DownloadJob job = job();
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            huge.append('x');
        }
        job.fail(huge.toString());
        assertEquals(DownloadJob.MAX_ERROR_LENGTH, job.lastError().length());
    }

    @Test
    public void chunkBeforeBeginFails() {
        DownloadJob job = job();
        assertFalse(job.acceptChunk(0, CHUNK));
        assertTrue(job.lastError().contains("不在下载状态"));
    }

    @Test
    public void oversizedTotalRejected() {
        try {
            new DownloadJob("k", TransferLimits.MAX_TRACK_BYTES + 1L, CHUNK);
            fail("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("totalBytes"));
        }
        try {
            new DownloadJob("k", Long.MAX_VALUE, CHUNK);
            fail("Long.MAX_VALUE 也应当被拒");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("totalBytes"));
        }
        DownloadJob max = new DownloadJob("max", TransferLimits.MAX_TRACK_BYTES,
            ChunkPlan.CHUNK_BYTES);
        assertTrue("恰好等于上限应被接受", max.begin());
        assertTrue(max.totalChunks() > 0);
    }

    @Test
    public void chunkLongerThanChunkSizeFails() {
        DownloadJob job = job();
        job.begin();
        assertFalse(job.acceptChunk(0, CHUNK + 1));
        assertTrue(job.lastError().contains("长度不符"));
        assertEquals(0, job.receivedChunks());
        assertEquals(0L, job.receivedBytes());
    }

    @Test
    public void constructorValidatesInput() {
        try {
            new DownloadJob("", 10L, CHUNK);
            fail("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("trackKey"));
        }
        try {
            new DownloadJob("k", -1L, CHUNK);
            fail("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("totalBytes"));
        }
        try {
            new DownloadJob("k", 10L, 0);
            fail("应当抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("chunkBytes"));
        }
    }
}
