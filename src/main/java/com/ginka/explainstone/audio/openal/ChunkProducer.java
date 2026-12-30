package com.ginka.explainstone.audio.openal;

import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

import com.ginka.explainstone.audio.PcmSource;

/**
 * 把一路解码流变成"一块一块的 PCM"的后台生产者。
 *
 * <p>为什么要有后台线程：JOrbis 解一块 16KB 的立体声约 3–6ms。放在客户端 tick 里做，
 * 一首歌 5 分钟就是每 tick 都在给音频"交税"，FPS 会抖。这里"解码线程只管产出，播放侧只负责取"，
 * 两边通过一个容量 8 的队列解耦（约 740ms 的缓冲）。
 *
 * <p><b>seek = 重开文件 + 解码丢弃</b>（不是字节跳转）：Ogg 的 granulepos 跳页能做，但需要一套
 * 额外的页索引；而"解码丢弃"实现简单、行为确定，5 分钟曲子跳到 3 分钟只要 0.1–0.3 秒。
 *
 * <p>缓冲只有 8×16KB 的队列（≈128KB）+ 一块 16KB 暂存：**绝不整段常驻 PCM**（整段常驻一首就是 53MB）。
 *
 * <p>它只依赖 {@link PcmSource}，所以能脱离 OpenAL 单测（这对"点了播放没声音"这类问题很值）。
 */
final class ChunkProducer {

    /** 一块的大小：44.1k 立体声下约 93ms，48k 立体声下约 85ms，48k 单声道下约 171ms。 */
    static final int CHUNK_BYTES = 16 * 1024;

    /**
     * 队列容量：8 块 ≈ 740ms（44.1k 立体声）。
     *
     * <p>取 8 而不是 4：4 块只有 370ms，客户端主线程一次稍长的停顿（开界面、GC、区块重建）
     * 就会把缓冲吃空，听感是"卡一下再恢复"。缓冲不是越深越好——暂停用的是 AL 的暂停（立即生效），
     * 深缓冲只影响"曲末判定"与"建源后多久出声"，几百毫秒可以接受。
     */
    private static final int QUEUE_CAPACITY = 8;

    private final PcmSource pcm;
    private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<byte[]>(QUEUE_CAPACITY);
    private final Thread worker;

    private volatile boolean closed;
    private volatile boolean finished;

    /** 解码线程创建口子（单测注入）：默认 `new Thread(body, "explainstone-stream")`。 */
    interface WorkerFactory {
        Thread create(Runnable body, String name);
    }

    private static final WorkerFactory DEFAULT_FACTORY = new WorkerFactory() {
        @Override
        public Thread create(Runnable body, String name) {
            return new Thread(body, name);
        }
    };

    /**
     * @param startMs 从第几毫秒开始（晚到/重连/续播都走这里，等价于一次 seek）
     */
    ChunkProducer(PcmSource pcm, long startMs) {
        this(pcm, startMs, DEFAULT_FACTORY);
    }

    /**
     * 单测注入线程工厂：只换"线程怎么造出来"（拿引用、等退出、验证锁存器），解码循环不变。
     */
    ChunkProducer(PcmSource pcm, long startMs, WorkerFactory factory) {
        this.pcm = pcm;
        final long initial = Math.max(0L, startMs);
        this.worker = factory.create(new Runnable() {
            @Override
            public void run() {
                decodeLoop(initial);
            }
        }, "explainstone-stream");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    /** 取一块（没有就返回 null，调用方下一 tick 再来）。 */
    byte[] poll() {
        return queue.poll();
    }

    /** 解码已经到文件末尾（或出错停下）。 */
    boolean isFinished() {
        return finished;
    }

    void close() {
        closed = true;
        worker.interrupt();
        queue.clear();
        // **不在这里等解码线程退出**：调用方（{@code OpenAlTrack.close}）在客户端主线程，
        // join 会把换歌 / 关界面 / 失去 AL context 卡成一次明显掉帧。interrupt 后立即返回：
        // 解码线程最多再解完手上这一块（几毫秒）就会在循环条件处退出，并在 finally 里调用
        // pcm.close()。重复 close 无害，标志位与 interrupt 都是幂等的。
    }

    private void decodeLoop(long startMs) {
        try {
            if (!discardTo(startMs)) {
                return;
            }
            while (!closed) {
                byte[] chunk = new byte[CHUNK_BYTES];
                int length;
                try {
                    length = pcm.read(chunk);
                } catch (RuntimeException | AssertionError e) {
                    // 解码中途损坏：当作播完，不要把异常抛到客户端线程。
                    // 带上 AssertionError 是因为 Concentus 的 OpusAssert 抛的是 Error（见 OpusPcmSource）；
                    // 只接 RuntimeException 的话它会逃出后台线程并留下未捕获异常日志。
                    return;
                }
                if (length < 0) {
                    return;
                }
                if (length < CHUNK_BYTES) {
                    chunk = Arrays.copyOf(chunk, length);
                }
                queue.put(chunk);
            }
        } catch (InterruptedException e) {
            // close() 打断的：直接退出
        } catch (RuntimeException | AssertionError e) {
            // 起播跳转时就撞到坏数据：当作播完，别把异常抛到线程外面（客户端会看到一坨堆栈）。
            // AssertionError 同样来自 Concentus 的内部断言，不接住会变成未捕获 Error。
        } finally {
            finished = true;
            pcm.close();
        }
    }

    /**
     * 解码丢弃到目标位置。
     *
     * <p>精度就是一块（约 93ms）：跳到 83.4 秒可能实际从 83.37 秒开始。对"和别人对齐"来说足够——
     * 服务端的年龄本身也只有 50ms 粒度。
     *
     * @return false = 文件在跳转途中就到头了
     */
    private boolean discardTo(long targetMs) {
        if (targetMs <= 0L) {
            return true;
        }
        int channels = Math.max(1, pcm.channels());
        int sampleRate = Math.max(1, pcm.sampleRate());
        long bytesNeeded = targetMs * (long) (channels * 2) * (long) sampleRate / 1000L;
        long skipped = 0L;
        byte[] scratch = new byte[CHUNK_BYTES];
        while (!closed && skipped < bytesNeeded) {
            int read = pcm.read(scratch);
            if (read < 0) {
                return false;
            }
            skipped += read;
        }
        return true;
    }
}
