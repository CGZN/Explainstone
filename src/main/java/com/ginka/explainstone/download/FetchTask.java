package com.ginka.explainstone.download;

import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ChunkPlan;

/**
 * 一个活动取回任务的状态；只由 {@link FetchScheduler} 在客户端主线程推进。
 *
 * <p>任务以内容 id 为身份；名字只用于显示与日志。分片元数据校验交给现有的
 * {@link DownloadJob}，这里补充“等哪一片、连续超时几次、是否在等收尾”这些调度层状态。
 * 真正的磁盘 IO 不在这个类里，收尾结果由外层通过 token 交回调度器。
 */
public final class FetchTask {

    private final TrackId id;
    private final String name;
    private final long token;

    private DownloadJob job;
    private int requestedIndex = -1;
    private int requests;
    private long lastChunkTick;
    private boolean waiting;
    private long retryAt;
    private int timeouts;
    private boolean finalizing;

    FetchTask(TrackId id, String name, long token, long nowTick) {
        if (id == null) {
            throw new IllegalArgumentException("id 不能为空");
        }
        this.id = id;
        this.name = name == null || name.isEmpty() ? id.hex() : name;
        this.token = token;
        this.lastChunkTick = nowTick;
    }

    public TrackId id() {
        return id;
    }

    public String name() {
        return name;
    }

    /** 任务令牌：reset / clearState / refetch 后旧 IO 结果用它被识别为迟到。 */
    public long token() {
        return token;
    }

    /** 尚未收到首片时为 -1；锁定后不再变化。 */
    public long totalBytes() {
        return job == null ? -1L : job.totalBytes();
    }

    public int receivedChunks() {
        return job == null ? 0 : job.receivedChunks();
    }

    public long receivedBytes() {
        return job == null ? 0L : job.receivedBytes();
    }

    /** 尚未收到首片时返回 0；下载中按已收字节算。 */
    public int progressPercent() {
        return job == null ? 0 : job.progressPercent();
    }

    /** 下一片应该请求的序号：首片之前恒为 0。 */
    public int expectedChunkIndex() {
        return job == null ? 0 : job.expectedChunkIndex();
    }

    /** 最近一次发出的请求片号；-1 表示还没发过。 */
    public int requestedIndex() {
        return requestedIndex;
    }

    public int requests() {
        return requests;
    }

    public long lastChunkTick() {
        return lastChunkTick;
    }

    public boolean waiting() {
        return waiting;
    }

    public long retryAt() {
        return retryAt;
    }

    public int timeouts() {
        return timeouts;
    }

    /** 最后一片已收下、正在等外层落盘收尾结果。 */
    public boolean finalizing() {
        return finalizing;
    }

    /** 记一次请求已发出：进入等待该片的状态。 */
    void markRequestSent(int index, long nowTick) {
        waiting = false;
        retryAt = 0L;
        requestedIndex = index;
        requests++;
        lastChunkTick = nowTick;
    }

    /** 无连接时冻结超时计时：把最后活动时刻拉到当前 tick。 */
    void touch(long nowTick) {
        lastChunkTick = nowTick;
    }

    int recordTimeout() {
        timeouts++;
        return timeouts;
    }

    void markWaiting(long retryAt) {
        waiting = true;
        this.retryAt = retryAt;
    }

    /**
     * 校验并收下一片（不碰字节本身）。
     *
     * @return null = 收下；否则是拒绝原因，调用方应让任务失败并清理现场
     */
    String acceptChunk(long totalBytes, int index, int length, long nowTick) {
        if (totalBytes <= 0L || totalBytes > TransferLimits.MAX_TRACK_BYTES) {
            return "服务端声明的文件大小非法：" + totalBytes;
        }
        if (job == null) {
            DownloadJob created = new DownloadJob(id.hex(), totalBytes, ChunkPlan.CHUNK_BYTES);
            if (!created.begin()) {
                return "无法开始下载";
            }
            job = created;
        } else if (job.totalBytes() != totalBytes) {
            return "分片总长与已开始下载不一致：期望 " + job.totalBytes() + "，收到 " + totalBytes;
        }
        int expected = job.expectedChunkIndex();
        if (requestedIndex < 0 || index != requestedIndex) {
            return "分片与最近一次请求不符：期望 "
                + (requestedIndex < 0 ? expected : requestedIndex) + "，收到 " + index;
        }
        if (index != expected) {
            return "分片乱序：期望 " + expected + "，收到 " + index;
        }
        if (!job.acceptChunk(index, length)) {
            return job.lastError();
        }
        lastChunkTick = nowTick;
        waiting = false;
        retryAt = 0L;
        timeouts = 0;
        if (ChunkPlan.isComplete(job.receivedBytes(), job.totalBytes())) {
            if (!job.complete()) {
                return job.lastError();
            }
            finalizing = true;
        }
        return null;
    }

    @Override
    public String toString() {
        return "FetchTask{" + id.shortHex() + ", requested=" + requestedIndex
            + ", received=" + receivedChunks() + ", waiting=" + waiting
            + ", finalizing=" + finalizing + "}";
    }
}
