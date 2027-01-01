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
 * AUD-M-2：解码后台任务抛 Error（OOM、未转译的 AssertionError）或 close() 抛运行时异常时，
 * DecodeAnalyzer 仍必须把这次分析收尾为失败：主线程队列收到任务、failed 记上、loading 释放
 * （同一 key 可重入），而不是把这一首永久卡在"正在解"。
 */
public class AuditEDecodeAnalyzerTest {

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

    private static final class StubBackend implements AudioBackend {
        private final PcmSource source;
        private final Throwable openFailure;

        StubBackend(PcmSource source, Throwable openFailure) {
            this.source = source;
            this.openFailure = openFailure;
        }

        @Override
        public PcmSource openPcm(File file) {
            if (openFailure instanceof RuntimeException) {
                throw (RuntimeException) openFailure;
            }
            if (openFailure instanceof Error) {
                throw (Error) openFailure;
            }
            return source;
        }

        @Override
        public AudioTrack openTrack(File file, long startMs) throws IOException {
            throw new IOException("stub");
        }
    }

    private static final class RecordingListener implements DecodeAnalyzer.FailureListener {
        final AtomicInteger failed = new AtomicInteger(0);
        final AtomicBoolean corrupt = new AtomicBoolean(false);
        final List<String> keys = new ArrayList<String>();

        @Override
        public void onAnalyzeFailed(String key, File file, boolean corrupt) {
            failed.incrementAndGet();
            this.corrupt.set(corrupt);
            keys.add(key);
        }
    }

    private static final class StickSource implements PcmSource {
        private final Throwable readFailure;
        private final Throwable closeFailure;
        final AtomicInteger closeCount = new AtomicInteger(0);

        StickSource(Throwable readFailure, Throwable closeFailure) {
            this.readFailure = readFailure;
            this.closeFailure = closeFailure;
        }

        @Override
        public int channels() {
            return 1;
        }

        @Override
        public int sampleRate() {
            return 48000;
        }

        @Override
        public int read(byte[] out) {
            if (readFailure instanceof RuntimeException) {
                throw (RuntimeException) readFailure;
            }
            if (readFailure instanceof Error) {
                throw (Error) readFailure;
            }
            return -1;
        }

        @Override
        public void close() {
            closeCount.incrementAndGet();
            if (closeFailure instanceof RuntimeException) {
                throw (RuntimeException) closeFailure;
            }
            if (closeFailure instanceof Error) {
                throw (Error) closeFailure;
            }
        }
    }

    @Test
    public void assertionErrorFromDecoderPostsFailureAndReleasesLoading() {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor main = new ManualExecutor();
        RecordingListener listener = new RecordingListener();
        StickSource source = new StickSource(new AssertionError("stub assert"), null);
        DecodeAnalyzer analyzer = new DecodeAnalyzer(new StubBackend(source, null), main, listener, worker);

        analyzer.request("k", new File("k.ogg"));
        assertEquals(1, worker.size());
        worker.runNext();
        assertEquals("close 应收尾一次", 1, source.closeCount.get());
        assertEquals("Error 也必须把失败回帖到主线程", 1, main.size());
        assertFalse("主线程没执行前不该落失败表", analyzer.hasFailed("k"));
        assertEquals(0, listener.failed.get());

        main.runNext();
        assertEquals("应回调一次失败", 1, listener.failed.get());
        assertEquals("k", listener.keys.get(0));
        assertTrue("解码器内部断言按内容损坏处理", listener.corrupt.get());
        assertTrue(analyzer.hasFailed("k"));
        assertNull(analyzer.get("k"));

        analyzer.clearFailures();
        analyzer.request("k", new File("k.ogg"));
        assertEquals("loading 应已释放，同一 key 可以重入", 1, worker.size());
    }

    @Test
    public void outOfMemoryErrorFromOpenPostsFailureWithoutMarkingCorrupt() {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor main = new ManualExecutor();
        RecordingListener listener = new RecordingListener();
        DecodeAnalyzer analyzer = new DecodeAnalyzer(
            new StubBackend(null, new OutOfMemoryError("stub oom")), main, listener, worker);

        analyzer.request("oom", new File("oom.ogg"));
        worker.runNext();
        assertEquals("OOM 也必须把失败回帖到主线程", 1, main.size());

        main.runNext();
        assertEquals(1, listener.failed.get());
        assertFalse("OOM 属于资源类 Error，不能判成内容损坏（否则会删玩家正常文件）", listener.corrupt.get());
        assertTrue(analyzer.hasFailed("oom"));
        assertNull(analyzer.get("oom"));

        analyzer.clearFailures();
        analyzer.request("oom", new File("oom.ogg"));
        assertEquals("loading 应已释放，同一 key 可以重入", 1, worker.size());
    }

    @Test
    public void runtimeExceptionFromCloseStillPostsFailureAndReleasesLoading() {
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor main = new ManualExecutor();
        RecordingListener listener = new RecordingListener();
        StickSource source = new StickSource(null, new IllegalStateException("stub close"));
        DecodeAnalyzer analyzer = new DecodeAnalyzer(new StubBackend(source, null), main, listener, worker);

        analyzer.request("c", new File("c.ogg"));
        worker.runNext();
        assertEquals(1, source.closeCount.get());
        assertEquals("close 抛运行时异常也必须把失败回帖到主线程", 1, main.size());
        assertFalse("主线程没执行前不该落失败表", analyzer.hasFailed("c"));

        main.runNext();
        assertEquals(1, listener.failed.get());
        assertTrue(analyzer.hasFailed("c"));
        assertNull("关闭失败时不再把结果落表", analyzer.get("c"));

        analyzer.clearFailures();
        analyzer.request("c", new File("c.ogg"));
        assertEquals("loading 应已释放，同一 key 可以重入", 1, worker.size());
    }
}
