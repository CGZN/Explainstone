package com.ginka.explainstone.net;

/**
 * 分片传输的算术（纯函数，不引用任何 Minecraft / netty 类型）。
 *
 * <p>上传与下载共用同一套分片规则：**同一个文件在两条方向上必须切得一模一样**，否则断点续传会
 * 在"客户端以为的第 7 片"和"服务端以为的第 7 片"之间错位，表现为"文件传完了但校验不通过"。
 * 所以切片大小与索引换算只在这里写一遍。
 *
 * <p>为什么是 28KB：一片 = 一次 28KB 的磁盘读写，而每 tick 允许的片数是固定的（{@code ChunkBudget}
 * 的额度），所以这个数同时决定"一首歌传多久"与"单 tick 的 IO 峰值"。它**不是协议上限**——
 * 1.12.2 的单帧上限在 2 MiB 量级（见 {@code PacketSpeakerAction} 的说明），分片是为了每 tick
 * 的预算，不是为了塞进一帧。
 */
public final class ChunkPlan {

    /** 单片载荷上限（不含包头）。 */
    public static final int CHUNK_BYTES = 28 * 1024;

    private ChunkPlan() {
    }

    /**
     * 要传多少片。
     *
     * <p>空文件返回 0（不是 1）：空文件没有任何内容可传，调用方应直接判完成。写成 1 会让
     * "收到 0 字节的第 0 片"这种诡异状态出现，并且永远校验不过。
     */
    public static int chunkCount(long totalBytes, int chunkBytes) {
        if (totalBytes <= 0L) {
            return 0;
        }
        if (chunkBytes <= 0) {
            throw new IllegalArgumentException("chunkBytes 必须 > 0");
        }
        // 先减 1 再除，避免 totalBytes 接近 Long.MAX_VALUE 时 totalBytes + chunkBytes - 1 溢出成负数
        long count = (totalBytes - 1L) / chunkBytes + 1L;
        return (int) Math.min(count, Integer.MAX_VALUE);
    }

    /** 第 index 片的起始字节偏移。 */
    public static long chunkStart(int index, int chunkBytes) {
        if (index < 0) {
            throw new IllegalArgumentException("index 不能为负: " + index);
        }
        return (long) index * chunkBytes;
    }

    /** 第 index 片的实际长度（最后一片可能不满）。越界返回 0，调用方据此判"读完了"。 */
    public static int chunkLength(int index, long totalBytes, int chunkBytes) {
        if (index < 0 || totalBytes <= 0L || chunkBytes <= 0) {
            return 0;
        }
        long start = chunkStart(index, chunkBytes);
        if (start >= totalBytes) {
            return 0;
        }
        long remaining = totalBytes - start;
        return (int) Math.min(remaining, chunkBytes);
    }

    /** 索引是否落在有效范围内。收包时先过这一关，避免有人发 index=99999 让数组越界。 */
    public static boolean isValidIndex(int index, long totalBytes, int chunkBytes) {
        return index >= 0 && index < chunkCount(totalBytes, chunkBytes);
    }

    /** 进度百分比 0..100。总数未知（<=0）时返回 100——"没东西要等"，别卡在 0% 骗人。 */
    public static int progressPercent(long receivedBytes, long totalBytes) {
        if (totalBytes <= 0L) {
            return 100;
        }
        if (receivedBytes <= 0L) {
            return 0;
        }
        if (receivedBytes >= totalBytes) {
            return 100;
        }
        long percent = receivedBytes * 100L / totalBytes;
        return (int) Math.max(0L, Math.min(100L, percent));
    }

    public static boolean isComplete(long receivedBytes, long totalBytes) {
        return totalBytes >= 0L && receivedBytes >= totalBytes;
    }

    /**
     * 断点续传的起点是否合理。
     *
     * <p>"已收到 N 片、请求从 N 开始"是正常续传；从头再来（0）也允许（对端缓存被清了）；
     * 但"请求从比我已有的更早处开始"没有意义且会重复占带宽，直接拒绝。
     */
    public static boolean isResumable(int fromChunk, int receivedChunks, long totalBytes, int chunkBytes) {
        if (fromChunk < 0) {
            return false;
        }
        if (fromChunk >= chunkCount(totalBytes, chunkBytes)) {
            return false;
        }
        return fromChunk >= receivedChunks || fromChunk == 0;
    }
}
