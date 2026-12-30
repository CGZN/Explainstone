package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.ginka.explainstone.audio.PcmSource;

/**
 * Concentus 的 `Inlines.OpusAssert` 在畸形曲目上可能抛 {@code AssertionError}（是 Error，不是
 * RuntimeException）。解码生产者必须把它当“曲目损坏、播完”收尾：{@code finished} 置真、
 * 线程正常退出，不能留未捕获 Error。
 */
public class ChunkProducerAssertionTest {

    @Test(timeout = 5000)
    public void assertionErrorFromDecoderEndsTrackWithoutUncaughtError() throws Exception {
        final AtomicReference<Throwable> uncaught = new AtomicReference<Throwable>();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                uncaught.compareAndSet(null, e);
            }
        });
        try {
            PcmSource boom = new PcmSource() {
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
                    throw new AssertionError("模拟 Concentus OpusAssert 失败");
                }

                @Override
                public void close() {
                }
            };

            ChunkProducer producer = new ChunkProducer(boom, 0L);
            long deadline = System.currentTimeMillis() + 3000L;
            while (!producer.isFinished() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertTrue("AssertionError 应把生产者收尾为 finished，而不是卡住/逃逸", producer.isFinished());
            // 等线程退出后再检查未捕获异常，给未捕获处理器一点时间落账
            Thread.sleep(50L);
            assertNull("不应有 Error 逃出解码线程成为未捕获异常", uncaught.get());
            assertNull("出错曲目不应产出 PCM 块", producer.poll());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }

    @Test(timeout = 5000)
    public void assertionErrorDuringSeekAlsoEndsTrack() throws Exception {
        final AtomicReference<Throwable> uncaught = new AtomicReference<Throwable>();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                uncaught.compareAndSet(null, e);
            }
        });
        try {
            PcmSource boom = new PcmSource() {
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
                    throw new AssertionError("模拟起播跳转阶段解码器断言失败");
                }

                @Override
                public void close() {
                }
            };

            // startMs > 0 会先走 discardTo（也在 try 里），验证这条路径同样收得住
            ChunkProducer producer = new ChunkProducer(boom, 5000L);
            long deadline = System.currentTimeMillis() + 3000L;
            while (!producer.isFinished() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertTrue(producer.isFinished());
            Thread.sleep(50L);
            assertNull(uncaught.get());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }

    @Test(timeout = 5000)
    public void illegalArgumentExceptionFromDecoderEndsTrackWithoutUncaughtError() throws Exception {
        final AtomicReference<Throwable> uncaught = new AtomicReference<Throwable>();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                uncaught.compareAndSet(null, e);
            }
        });
        try {
            PcmSource boom = new PcmSource() {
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
            };

            ChunkProducer producer = new ChunkProducer(boom, 0L);
            long deadline = System.currentTimeMillis() + 3000L;
            while (!producer.isFinished() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertTrue("RuntimeException 应把生产者收尾为 finished，而不是卡住", producer.isFinished());
            Thread.sleep(50L);
            assertNull("不应有异常逃出解码线程成为未捕获异常", uncaught.get());
            assertNull("出错曲目不应产出 PCM 块", producer.poll());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }
}
