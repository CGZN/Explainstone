package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.ginka.explainstone.audio.PcmSource;

/**
 * {@link ChunkProducer#close()} 不在调用线程等解码线程退出（调用方是客户端主线程，等就会卡帧）。
 *
 * <p>断言全部走事件（中断被解码源看见、队列已清、放行后 finally 关闭解码源），
 * 不比较墙钟耗时，避免慢机器 / 调度抖动把用例判红。
 */
public class ChunkProducerCloseTest {

    @Test(timeout = 5000)
    public void closeReturnsWithoutWaitingForSlowDecodeThread() throws Exception {
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        final CountDownLatch allowExit = new CountDownLatch(1);
        final CountDownLatch sourceClosedLatch = new CountDownLatch(1);
        final AtomicBoolean sourceClosed = new AtomicBoolean(false);
        final AtomicInteger interruptCount = new AtomicInteger(0);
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
                        interruptCount.incrementAndGet();
                        interrupted.countDown();
                    }
                }
                return -1;
            }

            @Override
            public void close() {
                sourceClosed.set(true);
                sourceClosedLatch.countDown();
            }
        };

        ChunkProducer producer = new ChunkProducer(slow, 0L);
        assertTrue("解码线程应已进入 read", reading.await(2L, TimeUnit.SECONDS));

        // 往队列里塞一块，close() 应把它清掉（poll 取不到）
        queueOf(producer).put(new byte[] { 1, 2, 3 });

        producer.close();
        assertFalse("close() 返回时慢解码源应还没释放（它仍在解码线程里）", sourceClosed.get());
        assertTrue("close() 应向解码线程发中断", interrupted.await(2L, TimeUnit.SECONDS));
        assertEquals("单次 close() 只发一次中断", 1, interruptCount.get());
        assertNull("close() 应清空已解码的队列", producer.poll());

        allowExit.countDown();
        assertTrue("放行后解码线程应在 finally 里释放解码源",
            sourceClosedLatch.await(2L, TimeUnit.SECONDS));
    }

    @Test(timeout = 5000)
    public void closeOnEndedProducerIsHarmless() throws Exception {
        final CountDownLatch finishedLatch = new CountDownLatch(1);
        PcmSource empty = new PcmSource() {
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
                return -1;
            }

            @Override
            public void close() {
                finishedLatch.countDown();
            }
        };

        ChunkProducer producer = new ChunkProducer(empty, 0L);
        assertTrue("空解码源应很快走到末尾并关闭", finishedLatch.await(2L, TimeUnit.SECONDS));
        assertTrue("解码线程结束后 isFinished 应为 true", producer.isFinished());
        producer.close();
        producer.close();
        assertNull(producer.poll());
    }

    @SuppressWarnings("unchecked")
    private static ArrayBlockingQueue<byte[]> queueOf(ChunkProducer producer) throws Exception {
        Field f = ChunkProducer.class.getDeclaredField("queue");
        f.setAccessible(true);
        return (ArrayBlockingQueue<byte[]>) f.get(producer);
    }
}
