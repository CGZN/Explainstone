package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.ginka.explainstone.audio.PcmSource;

/**
 * 批 0（G.10.1 并发与时序门禁）：{@link ChunkProducer} 的解码线程工厂可注入。
 *
 * <p>只验证"口子生效 + 线程属性不变 + 末尾关闭解码源"，断言全部走事件（锁存器 / join），
 * 不靠轮询。
 */
public class ChunkProducerSeamTest {

    @Test(timeout = 5000)
    public void workerComesFromInjectedFactoryAndClosesSourceAtEnd() throws Exception {
        final AtomicReference<Thread> created = new AtomicReference<Thread>();
        final List<String> names = new ArrayList<String>();
        final CountDownLatch closed = new CountDownLatch(1);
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
                closed.countDown();
            }
        };

        ChunkProducer producer = new ChunkProducer(empty, 0L, new ChunkProducer.WorkerFactory() {
            @Override
            public Thread create(Runnable body, String name) {
                names.add(name);
                Thread thread = new Thread(body, name);
                created.set(thread);
                return thread;
            }
        });

        assertNotNull("应当从注入的工厂造出线程", created.get());
        assertEquals("explainstone-stream", names.get(0));
        assertTrue("解码线程应为 daemon", created.get().isDaemon());
        assertTrue("解到末尾应关闭解码源", closed.await(2L, TimeUnit.SECONDS));
        created.get().join(2000L);
        assertFalse("解码线程应已退出", created.get().isAlive());
        assertTrue(producer.isFinished());
        assertTrue(producer.poll() == null);
    }
}
