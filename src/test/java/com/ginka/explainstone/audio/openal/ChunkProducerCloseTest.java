package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.ginka.explainstone.audio.PcmSource;

/**
 * {@link ChunkProducer#close()} 必须等解码线程真的放开解码源才返回。
 *
 * <p>为什么值得钉：{@code pcm.close()} 在解码线程的 {@code finally} 里。原来 close() 只
 * {@code interrupt()} 就返回，调用方以为"已释放"，可那份解码器（连同 Opus/Vorbis 的缓冲）
 * 还挂在正在退出的线程上——连续换歌时会短暂叠几份。这里用一个"被中断后还要 150ms 才收手"
 * 的假解码源把这个次序钉死：join 一旦拿掉，close() 返回时 {@code pcm.close()} 还没跑，断言即红。
 */
public class ChunkProducerCloseTest {

    @Test(timeout = 5000)
    public void closeWaitsForDecodeThreadToReleaseSource() {
        final AtomicBoolean sourceClosed = new AtomicBoolean(false);
        PcmSource slow = new PcmSource() {
            @Override
            public int channels() {
                return 2;
            }

            @Override
            public int sampleRate() {
                return 44100;
            }

            @Override
            public int read(byte[] out) {
                try {
                    Thread.sleep(5000L);
                } catch (InterruptedException e) {
                    // 被 close() 打断：再磨 150ms 才收手，模拟"解完手上这一块才退出"
                    try {
                        Thread.sleep(150L);
                    } catch (InterruptedException ignored) {
                        // 再被打断也照样走收尾
                    }
                }
                return -1;
            }

            @Override
            public void close() {
                sourceClosed.set(true);
            }
        };

        ChunkProducer producer = new ChunkProducer(slow, 0L);
        // 让 worker 先真的进到 read() 里（否则 close() 可能在它启动前就到）
        waitUntilReading();
        producer.close();
        assertTrue("close() 返回时解码源应已释放（它在解码线程的 finally 里）",
            sourceClosed.get());
    }

    private static void waitUntilReading() {
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline) {
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if ("explainstone-stream".equals(t.getName()) && t.getState() == Thread.State.TIMED_WAITING) {
                    return;
                }
            }
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
