package com.ginka.explainstone.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * 批 0（G.10.1 并发与时序门禁）：{@link DecodeAnalyzer} 的后台执行器可注入。
 *
 * <p>"后台跑完 → 主线程落表"这条两段式链路由两个手动执行器分步推进：
 * 请求先落在后台队列、跑完后结果进主线程队列、再跑主线程任务才改缓存。
 * 同时验证 {@code clear()} 抬代次后，在途结果不会把旧结论写回缓存。
 */
public class DecodeAnalyzerSeamTest {

    private static final class ManualExecutor implements Executor {
        final List<Runnable> tasks = new ArrayList<Runnable>();

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        int size() {
            return tasks.size();
        }

        void runNext() {
            if (tasks.isEmpty()) {
                throw new AssertionError("没有待执行的任务");
            }
            tasks.remove(0).run();
        }
    }

    /** 读盘失败的桩：走"解析失败"分支，不依赖真实解码器与素材。 */
    private static final class UnreadableBackend implements AudioBackend {
        @Override
        public PcmSource openPcm(File file) throws IOException {
            throw new IOException("stub");
        }

        @Override
        public AudioTrack openTrack(File file, long startMs) throws IOException {
            throw new IOException("stub");
        }
    }

    @Test
    public void requestRunsOnInjectedWorkerAndResultPostsToMain() {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor main = new ManualExecutor();
        final AtomicInteger failed = new AtomicInteger(0);
        final AtomicBoolean corruptFlag = new AtomicBoolean(true);
        DecodeAnalyzer analyzer = new DecodeAnalyzer(new UnreadableBackend(), main,
            new DecodeAnalyzer.FailureListener() {
                @Override
                public void onAnalyzeFailed(String key, File file, boolean corrupt) {
                    failed.incrementAndGet();
                    corruptFlag.set(corrupt);
                }
            }, worker);

        analyzer.request("k", new File("k.ogg"));
        assertEquals("请求应先落在注入的后台队列", 1, worker.size());
        assertEquals("后台未跑时主线程不该有任务", 0, main.size());
        assertFalse(analyzer.hasFailed("k"));

        worker.runNext();
        assertEquals("后台跑完应把结果投到主线程", 1, main.size());
        assertFalse("主线程没执行前，缓存/失败表都不该变", analyzer.hasFailed("k"));
        assertNull(analyzer.get("k"));

        main.runNext();
        assertEquals(1, failed.get());
        assertTrue("读盘异常不算内容损坏", !corruptFlag.get());
        assertTrue(analyzer.hasFailed("k"));
        assertNull(analyzer.get("k"));
    }

    /** 解码器抛运行时异常（如 decodeFloat 的 IllegalArgumentException）的桩源。 */
    private static final class ExplodingSource implements PcmSource {
        @Override
        public int channels() {
            return 2;
        }

        @Override
        public int sampleRate() {
            return 48000;
        }

        @Override
        public int read(byte[] out) {
            throw new IllegalArgumentException("OPUS_BAD_ARG while decoding");
        }

        @Override
        public void close() {
        }
    }

    private static final class ExplodingBackend implements AudioBackend {
        @Override
        public PcmSource openPcm(File file) {
            return new ExplodingSource();
        }

        @Override
        public AudioTrack openTrack(File file, long startMs) throws IOException {
            throw new IOException("stub");
        }
    }

    @Test
    public void runtimeExceptionFromDecoderIsReportedAsCorrupt() {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor main = new ManualExecutor();
        final AtomicInteger failed = new AtomicInteger(0);
        final AtomicBoolean corruptFlag = new AtomicBoolean(false);
        DecodeAnalyzer analyzer = new DecodeAnalyzer(new ExplodingBackend(), main,
            new DecodeAnalyzer.FailureListener() {
                @Override
                public void onAnalyzeFailed(String key, File file, boolean corrupt) {
                    failed.incrementAndGet();
                    corruptFlag.set(corrupt);
                }
            }, worker);

        analyzer.request("bad", new File("bad.ogg"));
        worker.runNext();
        main.runNext();
        assertEquals("解码器运行时异常应走失败分支", 1, failed.get());
        assertTrue("运行时异常（含 IllegalArgumentException）应判为内容损坏", corruptFlag.get());
        assertTrue(analyzer.hasFailed("bad"));
        assertNull(analyzer.get("bad"));
    }

    @Test
    public void clearDropsInFlightResultAndAllowsNewRequest() {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor main = new ManualExecutor();
        final AtomicInteger failed = new AtomicInteger(0);
        DecodeAnalyzer analyzer = new DecodeAnalyzer(new UnreadableBackend(), main,
            new DecodeAnalyzer.FailureListener() {
                @Override
                public void onAnalyzeFailed(String key, File file, boolean corrupt) {
                    failed.incrementAndGet();
                }
            }, worker);

        analyzer.request("k", new File("k.ogg"));
        analyzer.clear();
        worker.runNext();
        main.runNext();
        assertEquals("旧代次的结果应被丢弃，不该触发失败回调", 0, failed.get());
        assertFalse("旧代次的结果不该写进失败表", analyzer.hasFailed("k"));

        // clear 之后 loading 已清空，同一 key 的新请求必须能被接收
        analyzer.request("k", new File("k.ogg"));
        assertEquals(1, worker.size());
        worker.runNext();
        main.runNext();
        assertEquals(1, failed.get());
        assertTrue(analyzer.hasFailed("k"));
    }
}
