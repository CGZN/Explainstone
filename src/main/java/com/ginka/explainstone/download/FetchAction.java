package com.ginka.explainstone.download;

import com.ginka.explainstone.media.TrackId;

/**
 * 取回调度器交给外层的纯动作指令。
 *
 * <p>调度器不碰网络、文件、Minecraft 或线程：它只计算“该发生什么”，由 {@code FileFetcher}
 * 等协调层把动作翻译成发包、排写盘、释放临时文件与日志。因此这个类可以脱离游戏单测，
 * 也不会把数据字节或句柄带进纯逻辑层。
 */
public final class FetchAction {

    public enum Type {
        /** 向服务端请求某个 id 的某个分片。 */
        SEND_CHUNK,
        /** 一个分片已通过元数据校验，交给外层写入磁盘。 */
        WRITE_CHUNK,
        /** 一片等不到，任务挂起，稍后从同一片续要。 */
        STALL,
        /** 任务失败，已记一次失败并进入退避。 */
        FAIL,
        /** 服务端明确说没有这个 id，进入缺席冷却（不计失败）。 */
        ABSENT,
        /** 分片收齐且收尾成功，任务完成。 */
        COMPLETE,
        /** 任务被 reset / clearState / refetch 取消，外层释放磁盘现场。 */
        CANCEL
    }

    private final Type type;
    private final long token;
    private final TrackId id;
    private final String name;
    private final int index;
    private final int length;
    private final boolean last;
    private final String reason;
    private final int failures;
    private final long untilTick;
    private final int timeouts;
    private final long totalBytes;

    private FetchAction(Type type, long token, TrackId id, String name, int index, int length,
                        boolean last, String reason, int failures, long untilTick,
                        int timeouts, long totalBytes) {
        this.type = type;
        this.token = token;
        this.id = id;
        this.name = name == null ? "" : name;
        this.index = index;
        this.length = length;
        this.last = last;
        this.reason = reason == null ? "" : reason;
        this.failures = failures;
        this.untilTick = untilTick;
        this.timeouts = timeouts;
        this.totalBytes = totalBytes;
    }

    public static FetchAction sendChunk(long token, TrackId id, String name, int index) {
        return new FetchAction(Type.SEND_CHUNK, token, id, name, index, 0, false, "", 0, 0L, 0, 0L);
    }

    public static FetchAction writeChunk(long token, TrackId id, String name, int index, int length,
                                         boolean last) {
        return new FetchAction(Type.WRITE_CHUNK, token, id, name, index, length, last, "", 0, 0L, 0, 0L);
    }

    public static FetchAction stall(long token, TrackId id, String name, int timeouts, long retryAt) {
        return new FetchAction(Type.STALL, token, id, name, -1, 0, false, "", 0, retryAt, timeouts, 0L);
    }

    public static FetchAction fail(long token, TrackId id, String name, String reason, int failures,
                                   long retryAt) {
        return new FetchAction(Type.FAIL, token, id, name, -1, 0, false, reason, failures, retryAt, 0, 0L);
    }

    public static FetchAction absent(long token, TrackId id, String name, long absentUntil) {
        return new FetchAction(Type.ABSENT, token, id, name, -1, 0, false, "", 0, absentUntil, 0, 0L);
    }

    public static FetchAction complete(long token, TrackId id, String name, long totalBytes) {
        return new FetchAction(Type.COMPLETE, token, id, name, -1, 0, false, "", 0, 0L, 0, totalBytes);
    }

    public static FetchAction cancel(long token, TrackId id, String name, String reason) {
        return new FetchAction(Type.CANCEL, token, id, name, -1, 0, false, reason, 0, 0L, 0, 0L);
    }

    public Type type() {
        return type;
    }

    public long token() {
        return token;
    }

    public TrackId id() {
        return id;
    }

    public String name() {
        return name;
    }

    /** SEND_CHUNK / WRITE_CHUNK 的片号；其他动作为 -1。 */
    public int index() {
        return index;
    }

    /** WRITE_CHUNK 的片长度；其他动作为 0。 */
    public int length() {
        return length;
    }

    /** WRITE_CHUNK 是否为最后一片。 */
    public boolean last() {
        return last;
    }

    /** FAIL / CANCEL 的原因。 */
    public String reason() {
        return reason;
    }

    /** FAIL 后累计的连续失败次数；其他动作为 0。 */
    public int failures() {
        return failures;
    }

    /** STALL / FAIL 的下次重试 tick，或 ABSENT 的缺席冷却截止 tick；其他动作为 0。 */
    public long untilTick() {
        return untilTick;
    }

    /** STALL 时的连续超时次数。 */
    public int timeouts() {
        return timeouts;
    }

    /** COMPLETE 时的文件总字节数；其他动作为 0。 */
    public long totalBytes() {
        return totalBytes;
    }

    @Override
    public String toString() {
        return "FetchAction{" + type + ", id=" + (id == null ? "null" : id.shortHex())
            + ", index=" + index + ", last=" + last + ", reason=" + reason + "}";
    }
}
