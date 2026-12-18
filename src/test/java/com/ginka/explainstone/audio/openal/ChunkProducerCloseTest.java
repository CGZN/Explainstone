package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.ginka.explainstone.audio.PcmSource;

/**
 * {@link ChunkProducer#close()} 不在调用线程等解码线程退出（调用方是客户端主线程，等就会卡帧）。
 *
 * <p>旧实现 {@code join(200ms)} 会在慢解码源上把主线程按住 200ms。这里让假解码源在"被中断后"
 * 也要等测试放行才退出：{@code close()} 必须立刻返回（且此时解码源还没释放），随后放行，
 * 解码线程仍应在后台把 finally 里的 {@code pcm.close()} 跑完。
 */
public class ChunkProducerCloseTest {

    @Test(timeout = 5000)
    public void closeReturnsWithoutWaitingForSlowDecodeThread() throws Exception {
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch allowExit = new CountDownLatch(1);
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
                reading.countDown();
                // 模拟"解完手上这一块才退出"：即使被 close() 打断，也要等测试放行
                boolean released = false;
                while (!released) {
                    try {
                        allowExit.await();
                        released = true;
                    } catch (InterruptedException e) {
                        // close() 的 interrupt：不立刻退出，继续等放行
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
        assertTrue("解码线程应已进入 read", reading.await(2L, TimeUnit.SECONDS));

        long started = System.nanoTime();
        producer.close();
        long elapsedMs = (System.nanoTime() - started) / 1000000L;
        assertTrue("close() 不应等解码线程（实测 " + elapsedMs + "ms，旧实现会等到 200ms）",
            elapsedMs < 150L);
        assertFalse("close() 返回时慢解码源应还没释放（它仍在解码线程里）", sourceClosed.get());

        allowExit.countDown();
        long deadline = System.currentTimeMillis() + 2000L;
        while (!sourceClosed.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5L);
        }
        assertTrue("放行后解码线程应在 finally 里释放解码源", sourceClosed.get());
    }
}
