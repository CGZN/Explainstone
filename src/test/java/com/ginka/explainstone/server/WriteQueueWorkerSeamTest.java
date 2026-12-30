package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 批 0（G.10.1 并发与时序门禁）：{@link WriteQueue} 的写线程创建口子。
 *
 * <p>守的是"口子确实生效、默认路径不变"：注入工厂拿到的线程被真正启动并负责写盘；
 * 该线程被中断后能在**事件上**确定地等到退出（锁存器），下一次提交重新拉起第二个线程。
 * 全程不轮询、不依赖 `sleep`。
 */
public class WriteQueueWorkerSeamTest {

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    @Before
    public void isolate() throws Exception {
        root = CONFIG.root();
        // 写线程是类级静态的：别的用例类可能已经拉起过一条活线程，startWorker 会复用它而不走注入工厂。
        // 先让旧的退干净（中断 + join，事件等待），再装口子，注入才一定生效。
        WriteQueue.setWorkerSpawnForTest(null);
        WriteQueue.resetEpoch();
        stopLiveWorker();
        for (WriteQueue.Kind kind : WriteQueue.Kind.values()) {
            Files.deleteIfExists(WriteQueue.file(kind).toPath());
            WriteQueue.noteBaseline(kind);
        }
    }

    @After
    public void tearDown() throws Exception {
        WriteQueue.setWorkerSpawnForTest(null);
        WriteQueue.resetEpoch();
        stopLiveWorker();
    }

    /** 停掉当前存活的写线程并等它真正退出（join，不轮询 sleep）。 */
    private static void stopLiveWorker() throws Exception {
        Field field = WriteQueue.class.getDeclaredField("worker");
        field.setAccessible(true);
        Thread live = (Thread) field.get(null);
        if (live != null && live.isAlive()) {
            live.interrupt();
            live.join(2000L);
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String read(WriteQueue.Kind kind) throws Exception {
        return new String(Files.readAllBytes(WriteQueue.file(kind).toPath()),
            StandardCharsets.UTF_8);
    }

    @Test(timeout = 10000)
    public void spawnSeamCreatesWriterAndInterruptedWorkerIsReplaced() throws Exception {
        final AtomicInteger created = new AtomicInteger(0);
        final List<String> names = new ArrayList<String>();
        final AtomicReference<Thread> firstWorker = new AtomicReference<Thread>();
        final CountDownLatch firstExited = new CountDownLatch(1);
        WriteQueue.setWorkerSpawnForTest(new WriteQueue.WorkerSpawn() {
            @Override
            public Thread create(final Runnable body, String name) {
                names.add(name);
                final int index = created.incrementAndGet();
                Thread thread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            body.run();
                        } finally {
                            if (index == 1) {
                                firstExited.countDown();
                            }
                        }
                    }
                }, name);
                if (index == 1) {
                    firstWorker.set(thread);
                }
                return thread;
            }
        });

        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("x\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("x\n", read(WriteQueue.Kind.DELETED));
        assertEquals("写线程应当来自注入的工厂", 1, created.get());
        assertEquals("线程名不变", "explainstone-writer", names.get(0));
        Thread first = firstWorker.get();
        assertNotNull("应当拿到第一个写线程的引用", first);
        assertTrue("写线程应为 daemon", first.isDaemon());

        // 只靠事件等"线程真的退出"：body 的 finally 在返回前已把 worker 引用清掉
        first.interrupt();
        assertTrue("写线程应在被中断后退出", firstExited.await(2L, TimeUnit.SECONDS));

        // 引用已清，下一次提交必须重新拉起第二个线程并把内容接在后面写
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("y\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals(2, created.get());
        assertEquals("x\ny\n", read(WriteQueue.Kind.DELETED));
        assertTrue(WriteQueue.isIdle());
        // 防止未使用变量告警
        assertNotNull(root);
    }
}
