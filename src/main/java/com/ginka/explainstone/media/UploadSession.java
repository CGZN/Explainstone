package com.ginka.explainstone.media;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.security.MessageDigest;

import com.ginka.explainstone.net.ChunkPlan;

/**
 * 一次上传的**现场**：顺序收片 → 写临时文件 → 边收边算 sha1 → 收齐校验。
 *
 * <p><b>为什么服务端还要自己算一遍 sha1</b>（决策 U）：客户端说"这是 id X"只是一句声明。
 * 不复算的话，任何一个改过的客户端都能往服务端写一份"内容不是 X 却顶着 X 的名字"的文件，
 * 之后所有客户端下载都会校验失败——坏掉的是别人的缓存，查起来还找不到原因。
 *
 * <p><b>为什么严格顺序</b>：上传是"从第 0 片往后"的单向流（客户端每 tick 发几片），
 * 允许乱序就要维护位图 + 重排缓冲，而这条路上没有任何需要它的场景。乱序一律判失败并中止，
 * 让客户端重来一次——**比"收下了但拼错位置"安全得多**。
 *
 * <p>纯逻辑 + `java.io`，不引用任何 Minecraft 类型，可以直接单测（写临时文件）。
 *
 * <p>线程（决策 DN）：`begin` / `accept` / `finish` / `abort` 这些碰句柄与磁盘的方法只由
 * 服务端上传 IO 队列单线程调用；`received` / `nextIndex` 允许主线程读（用于超时/取消日志），
 * 写成 volatile，写入仍只在 IO 线程。
 */
public final class UploadSession {

    /** 收尾结果。区分这三种是为了让上传方看到准确的失败原因。 */
    public enum Result {
        /** 字节数与摘要都对得上。 */
        OK,
        /** 收齐之前就要求收尾（客户端漏发了片）。 */
        SHORT,
        /** 字节数对、摘要不对：内容被改过或传输出错。 */
        HASH_MISMATCH,
        /** 会话没打开（IO 失败 / 已经中止过）。 */
        NOT_OPEN
    }

    private final TrackId expected;
    private final String name;
    private final long totalBytes;
    private final File part;

    private RandomAccessFile out;
    private MessageDigest digest;
    private volatile long received;
    private volatile int nextIndex;
    private boolean open;
    /** 中止过就不能再用：调用方拿到 false 时应当直接丢弃这个会话。 */
    private boolean closed;

    public UploadSession(TrackId expected, String name, long totalBytes, File part) {
        if (expected == null) {
            throw new IllegalArgumentException("expected 不能为空");
        }
        if (part == null) {
            throw new IllegalArgumentException("part 不能为空");
        }
        if (totalBytes <= 0L) {
            throw new IllegalArgumentException("totalBytes 必须 > 0: " + totalBytes);
        }
        this.expected = expected;
        this.name = name == null ? "" : name;
        this.totalBytes = totalBytes;
        this.part = part;
    }

    /** 打开临时文件（先删掉上一次的残片）并新建摘要器。返回是否成功。 */
    public boolean begin() {
        if (closed) {
            return false;
        }
        File parent = part.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            return false;
        }
        part.delete();
        try {
            out = new RandomAccessFile(part, "rw");
            out.setLength(0L);
            digest = Hasher.newDigest();
            received = 0L;
            nextIndex = 0;
            open = true;
            return true;
        } catch (IOException e) {
            open = false;
            closeQuietly();
            return false;
        }
    }

    /** 第 index 片**应该**有多长；调用方可以用它先校验包体，再交给 {@link #accept}。 */
    public int expectedLength(int index) {
        return ChunkPlan.chunkLength(index, totalBytes, ChunkPlan.CHUNK_BYTES);
    }

    /** 总共要收几片。 */
    public int chunkCount() {
        return ChunkPlan.chunkCount(totalBytes, ChunkPlan.CHUNK_BYTES);
    }

    /**
     * 收一片。任何一项不符都返回 false（调用方据此中止整个上传）。
     *
     * <p>顺序、长度、总量三道校验都必须在这里：包是客户端造的，服务端不能"先收下再说"。
     */
    public boolean accept(int index, byte[] data) {
        if (!open || closed || data == null) {
            return false;
        }
        if (index != nextIndex) {
            return false;
        }
        int expectedLength = expectedLength(index);
        if (expectedLength <= 0 || data.length != expectedLength) {
            return false;
        }
        if (received + data.length > totalBytes) {
            return false;
        }
        try {
            out.seek(ChunkPlan.chunkStart(index, ChunkPlan.CHUNK_BYTES));
            out.write(data);
        } catch (IOException e) {
            return false;
        }
        digest.update(data, 0, data.length);
        received += data.length;
        nextIndex++;
        return true;
    }

    /**
     * 收尾：先比字节数，再比摘要。
     *
     * <p>成功时**保留** {@link #part()}（由调用方改名成 `store/<id>.ogg`）；
     * 失败时立刻删掉残片，不给下一次上传留一个"看起来像文件"的垃圾。
     */
    public Result finish() {
        if (!open) {
            return Result.NOT_OPEN;
        }
        if (received != totalBytes) {
            abort();
            return Result.SHORT;
        }
        TrackId actual = Hasher.finish(digest);
        boolean matches = actual.equals(expected);
        closeQuietly();
        open = false;
        closed = true;
        if (!matches) {
            part.delete();
            return Result.HASH_MISMATCH;
        }
        return Result.OK;
    }

    /** 中止并删残片。可重复调用。 */
    public void abort() {
        closeQuietly();
        open = false;
        closed = true;
        part.delete();
    }

    public TrackId expected() {
        return expected;
    }

    public String name() {
        return name;
    }

    public long totalBytes() {
        return totalBytes;
    }

    public long received() {
        return received;
    }

    /** 下一片应该是第几片（排障与日志用）。 */
    public int nextIndex() {
        return nextIndex;
    }

    /** 收满了没有（还没校验）。 */
    public boolean isComplete() {
        return received >= totalBytes;
    }

    /** 临时文件；成功收尾后调用方要把它改名到实体路径。 */
    public File part() {
        return part;
    }

    private void closeQuietly() {
        if (out != null) {
            try {
                out.close();
            } catch (IOException ignored) {
                // 关不掉不影响"这份残片要删"的结论
            }
            out = null;
        }
    }
}
