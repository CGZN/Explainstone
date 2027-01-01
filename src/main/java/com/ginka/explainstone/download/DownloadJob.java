package com.ginka.explainstone.download;

import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.net.ChunkPlan;

/**
 * 一个曲目下载任务的状态机（纯逻辑，不碰网络与磁盘）。
 *
 * <p>它存在的理由：下载是"慢慢发生 + 随时可能断"的东西，而"没下完就播"的表现是
 * **点了播放没声音、也不报错**。把状态机独立出来之后，"什么时候可以播"是一个可断言的条件
 * （{@link #isReady()}），而不是散落在界面里的若干 if。
 *
 * <p>规则（对应 PLAN §4.4 的 12/13 号分片包与 §4.6 的下载约定）：
 * <ul>
 *   <li>只有 {@code READY} 才能进播放引擎；其余状态界面显示"下载中 n%"或失败原因；</li>
 *   <li>分片必须**按顺序**到达；跳片即判失败（乱序重排会让内存与校验都变复杂，而我们的传输本来就是串行的）；</li>
 *   <li>失败可重试 {@link #MAX_ATTEMPTS} 次，之后停在 {@code FAILED}，等玩家点 Retry 才重新开始；</li>
 *   <li>失败原因截断到 {@link #MAX_ERROR_LENGTH}，因为它会被画在界面上。</li>
 * </ul>
 */
public final class DownloadJob {

    public enum State {
        /** 排队中（含等待重试）。 */
        QUEUED,
        /** 正在收分片。 */
        DOWNLOADING,
        /** 收齐且长度对上，可以播。 */
        READY,
        /** 连续失败达到上限，等玩家手动重试。 */
        FAILED
    }

    /** 自动重试次数上限。再多就变成刷屏，不如让玩家自己点。 */
    public static final int MAX_ATTEMPTS = 3;
    /** 失败原因的最大长度（界面一行）。 */
    public static final int MAX_ERROR_LENGTH = 96;

    private final String trackKey;
    private final long totalBytes;
    private final int chunkBytes;

    private State state = State.QUEUED;
    private int receivedChunks;
    private long receivedBytes;
    private int attempts;
    private String lastError = "";

    public DownloadJob(String trackKey, long totalBytes, int chunkBytes) {
        if (trackKey == null || trackKey.isEmpty()) {
            throw new IllegalArgumentException("trackKey 不能为空");
        }
        if (totalBytes < 0L || totalBytes > TransferLimits.MAX_TRACK_BYTES) {
            throw new IllegalArgumentException("totalBytes 超出合法范围（0.."
                + TransferLimits.MAX_TRACK_BYTES + "）: " + totalBytes);
        }
        if (chunkBytes <= 0) {
            throw new IllegalArgumentException("chunkBytes 必须 > 0");
        }
        this.trackKey = trackKey;
        this.totalBytes = totalBytes;
        this.chunkBytes = chunkBytes;
    }

    public String trackKey() {
        return trackKey;
    }

    public long totalBytes() {
        return totalBytes;
    }

    public State state() {
        return state;
    }

    public int attempts() {
        return attempts;
    }

    public String lastError() {
        return lastError;
    }

    public long receivedBytes() {
        return receivedBytes;
    }

    public int receivedChunks() {
        return receivedChunks;
    }

    public int totalChunks() {
        return ChunkPlan.chunkCount(totalBytes, chunkBytes);
    }

    public int progressPercent() {
        // 空文件没有内容可传，直接算完成——否则界面会永远停在 0%
        return ChunkPlan.progressPercent(receivedBytes, totalBytes);
    }

    /** 只有 READY 允许进播放引擎。 */
    public boolean isReady() {
        return state == State.READY;
    }

    public boolean isFailed() {
        return state == State.FAILED;
    }

    /** 界面 Retry 按钮是否可点：只有 {@link State#FAILED} 可点（排队/下载中的重试由上层自己排）。 */
    public boolean canRetry() {
        return state == State.FAILED;
    }

    /** 下一片应该是什么索引；传输层用它决定请求哪一片。 */
    public int expectedChunkIndex() {
        return receivedChunks;
    }

    /** QUEUED → DOWNLOADING。已经在下载时返回 false（防重复点击）。 */
    public boolean begin() {
        if (state != State.QUEUED) {
            return false;
        }
        if (totalBytes == 0L) {
            state = State.READY;
            return true;
        }
        state = State.DOWNLOADING;
        return true;
    }

    /**
     * 收一片。
     *
     * @return true = 收下；false = 拒收（索引错位或长度不符），此时 {@link #lastError()} 有原因
     */
    public boolean acceptChunk(int index, int length) {
        if (state != State.DOWNLOADING) {
            fail("不在下载状态却收到分片");
            return false;
        }
        if (index != receivedChunks) {
            fail("分片乱序：期望 " + receivedChunks + "，收到 " + index);
            return false;
        }
        if (length < 0 || length > chunkBytes) {
            fail("分片长度不符：第 " + index + " 片长度 " + length
                + " 超出单片上限 " + chunkBytes);
            return false;
        }
        int expectedLength = ChunkPlan.chunkLength(index, totalBytes, chunkBytes);
        if (length != expectedLength) {
            fail("分片长度不符：第 " + index + " 片应为 " + expectedLength + "，实际 " + length);
            return false;
        }
        if (receivedBytes + (long) length > totalBytes) {
            fail("累计字节超限：已收 " + receivedBytes + "，再收 " + length
                + " 超过总长 " + totalBytes);
            return false;
        }
        receivedChunks++;
        receivedBytes += length;
        return true;
    }

    /**
     * 收完最后一片后调用：长度对上才进 READY。
     *
     * <p>为什么还要校验一次长度：分片全部"按序且长度合法"在理论上已经保证总数正确，但网络层
     * 可能重发、也可能有人伪造"最后一片"，多一道等值判断很便宜。
     */
    public boolean complete() {
        if (state != State.DOWNLOADING && state != State.QUEUED) {
            return false;
        }
        if (!ChunkPlan.isComplete(receivedBytes, totalBytes)) {
            fail("数据不完整：" + receivedBytes + "/" + totalBytes + " 字节");
            return false;
        }
        state = State.READY;
        lastError = "";
        return true;
    }

    /**
     * 记一次失败。
     *
     * <p>没到次数上限就退回 {@code QUEUED} 等自动重试，到了就停在 {@code FAILED}，等玩家点
     * Retry——**不无限重试**，否则坏文件会一直占着带宽。
     *
     * <p>状态机自身不清已收计数（单测可继续从 {@link #expectedChunkIndex()} 观察），但生产取回
     * 调度器（{@code FetchScheduler}）在失败时直接丢弃任务与 {@code .part}（D.29 硬错误删现场），
     * 下一次从第 0 片重新开始，**不会发生跨任务续传**（AUD-C2-5）。
     */
    public void fail(String reason) {
        attempts++;
        lastError = shorten(reason);
        state = attempts >= MAX_ATTEMPTS ? State.FAILED : State.QUEUED;
    }

    /** 玩家点 Retry：清掉失败状态与错误；已收计数在这里保留，但生产路径失败即删现场、从第 0 片重下（AUD-C2-5）。 */
    public boolean retry() {
        if (state != State.FAILED) {
            return false;
        }
        attempts = 0;
        lastError = "";
        state = State.QUEUED;
        return true;
    }

    /** 放弃（玩家关界面 / 文件被删）。已收字节清空。 */
    public void abort() {
        state = State.FAILED;
        lastError = shorten("已取消");
        receivedChunks = 0;
        receivedBytes = 0L;
    }

    private static String shorten(String reason) {
        if (reason == null) {
            return "";
        }
        if (reason.length() <= MAX_ERROR_LENGTH) {
            return reason;
        }
        return reason.substring(0, MAX_ERROR_LENGTH);
    }

    @Override
    public String toString() {
        return "DownloadJob{" + trackKey + ", " + state + ", " + progressPercent() + "%, attempt "
            + attempts + "}";
    }
}
