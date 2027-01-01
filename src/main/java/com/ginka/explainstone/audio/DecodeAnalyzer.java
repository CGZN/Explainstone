package com.ginka.explainstone.audio;

import java.io.File;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

/**
 * {@link TrackAnalyzer} 的实现：后台单线程解码，结果回主线程落表。
 *
 * <p>这个类**不认识 Minecraft**：需要回主线程的地方走构造时注入的 {@link Executor}，
 * "解不开的文件要不要报给校验器"走 {@link FailureListener}。两条策略都由上层给，
 * 音频层只负责解码与记账。
 *
 * <p>为什么要单线程：解码本身就有一份临时峰值内存，并发解多首会叠加；串行化之后任意时刻
 * 最多只有一首在解，代价是六首歌全部拿到峰值要等几秒——这段等待里增益按满量程保守估算
 * （{@code Group#peak}），听感上只是叠加响度还没校准，不影响出声。
 */
public final class DecodeAnalyzer implements TrackAnalyzer {

    /** 解码失败的通知口。回调在 {@link Executor} 那个线程上（客户端 = 主线程）。 */
    public interface FailureListener {
        /**
         * @param corrupt true = 文件内容解不开（该怀疑盘上那份已损坏）；false = 这一版不支持 / 读不出来
         */
        void onAnalyzeFailed(String key, File file, boolean corrupt);
    }

    private final AudioBackend backend;
    private final Executor mainThread;
    private final FailureListener listener;

    private final Map<String, TrackAnalysis> cache = new ConcurrentHashMap<String, TrackAnalysis>();
    private final Set<String> loading = ConcurrentHashMap.newKeySet();
    private final Set<String> failed = ConcurrentHashMap.newKeySet();

    /**
     * 缓存代次：每次 {@link #clear()} 加一。
     *
     * <p>解码在后台线程，clear() 在主线程。没有这个计数时，"clear 之后才解完的那一首"
     * 会把自己写回缓存——/es reload 或下载完成后整表作废的语义直接失效，界面上看到的是旧时长、
     * 旧峰值（于是增益预算按错误素材算）。带上代次就能把"上一代的结果"整批丢掉。
     */
    private volatile int generation;

    /**
     * 每个 key 自己的代次（{@link #invalidate(String)} 加一）。
     *
     * <p>整表代次只能表达"全部作废"；"刚下完了一首，只有它要重算"用整表代次就得把所有人的
     * 结果一起丢掉。分开记之后，在途的旧结果只会在它自己那一条上被判掉。
     */
    private final Map<String, Integer> keyGeneration = new ConcurrentHashMap<String, Integer>();

    /** 解码后台执行器：默认单线程（见类注释）；单测可注入手动执行器逐步推进。 */
    private final Executor worker;

    public DecodeAnalyzer(AudioBackend backend, Executor mainThread, FailureListener listener) {
        this(backend, mainThread, listener, Threads.single("explainstone-decode"));
    }

    /**
     * 单测注入后台执行器：{@link #request} 只把任务交给它，测试想什么时候跑就什么时候跑，
     * 不必等真实线程；结果仍经 `mainThread` 回来、仍受代次检查。
     */
    public DecodeAnalyzer(AudioBackend backend, Executor mainThread, FailureListener listener,
                          Executor worker) {
        this.backend = backend;
        this.mainThread = mainThread;
        this.listener = listener;
        this.worker = worker;
    }

    @Override
    public TrackAnalysis get(String key) {
        return cache.get(key);
    }

    @Override
    public boolean hasFailed(String key) {
        return failed.contains(key);
    }

    @Override
    public void request(final String key, final File file) {
        if (cache.containsKey(key) || failed.contains(key) || !loading.add(key)) {
            return;
        }
        final int gen = generation;
        final int keyGen = keyGenerationOf(key);
        worker.execute(new Runnable() {
            @Override
            public void run() {
                TrackAnalysis analysis = null;
                Throwable error = null;
                PcmSource source = null;
                try {
                    source = backend.openPcm(file);
                    analysis = PeakScanner.scan(source);
                } catch (Throwable t) {
                    // 连 Error（OOM、未转译的 AssertionError）也接住：只捕 Exception 的话，
                    // 后台线程死掉后没人收尾——loading 永不释放、failed 不记、主线程也收不到
                    // 失败回调，这一首本会话的分析就永久卡住（AUD-M-2）。
                    error = t;
                } finally {
                    if (source != null) {
                        try {
                            source.close();
                        } catch (Throwable t) {
                            // close() 抛运行时异常 / Error 同样不能逃出 worker：它一旦逃出，
                            // 下面的 mainThread.execute 就不会执行，这一首照样永远卡在 loading。
                            // 已有主因时保留主因，只有它才记成分析失败。
                            if (error == null) {
                                error = t;
                            }
                        }
                    }
                }
                if (error != null) {
                    // 有关闭阶段的异常时不再把（可能没读完的）结果落表，统一走失败分支
                    analysis = null;
                }
                final TrackAnalysis result = analysis;
                final Throwable failure = error;
                mainThread.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != generation || keyGen != keyGenerationOf(key)) {
                            // 解的是"已经被清掉的那一代"或"这一首已经被单独作废"的文件：结果作废
                            // （loading 也已随 clear / invalidate 清空；若已有新请求接手，那边会自己收尾）
                            return;
                        }
                        if (result != null) {
                            cache.put(key, result);
                            loading.remove(key);
                            return;
                        }
                        loading.remove(key);
                        failed.add(key);
                        boolean corrupt = isCorrupt(failure);
                        Log.warn("解码失败 name=" + key + " path=" + file.getAbsolutePath()
                            + " corrupt=" + corrupt + " error=" + failure);
                        if (listener != null) {
                            listener.onAnalyzeFailed(key, file, corrupt);
                        }
                    }
                });
            }
        });
    }

    /**
     * 只有"内容坏了"才值得让缓存校验去怀疑盘上那份文件（决策 AQ）。
     *
     * <p>运行时异常 = 解码器在流里撞到不认识的东西，也算内容坏了；{@link AudioException} 按它
     * 自己带的类别判；解码器内部断言（{@code AssertionError}，如 Concentus 的 OpusAssert）与
     * 运行时异常同口径；剩下的（读盘失败、OOM 等资源类 Error）交给下载与校验那条线，
     * 别在这里删玩家的文件。
     */
    private static boolean isCorrupt(Throwable error) {
        if (error == null) {
            return false;
        }
        if (error instanceof AudioException) {
            return ((AudioException) error).isCorrupt();
        }
        if (error instanceof AssertionError) {
            return true;
        }
        return error instanceof RuntimeException;
    }

    @Override
    public void clearFailures() {
        failed.clear();
    }

    /**
     * 整表作废（`/es reload` 用）。
     *
     * <p>只清失败标记是不够的：同名文件被换掉之后，时长与峰值还留在缓存里，
     * 服务端会继续按旧时长推进曲末。重扫目录时一起清掉，下一轮扫描自然重算。
     */
    @Override
    public void clear() {
        // 先换代次再清表：正在解的那几首回来后会被代次检查挡掉（见 generation 的注释）。
        // loading 也要清，否则 clear 之后同一首的新请求会被"已经在解"挡回去，永远等不到结果。
        generation++;
        cache.clear();
        failed.clear();
        loading.clear();
        keyGeneration.clear();
    }

    /**
     * 只作废一个 key（**这一首的文件换了**，见 {@link TrackAnalyzer#invalidate(String)}）。
     *
     * <p>三步：抬它自己的代次（在途的旧结果回来会被挡掉）、清结果与失败标记、放开"正在解"
     * 的占用——否则这一首会被 {@code loading} 永远挡在门外，等不到新结果。
     */
    @Override
    public void invalidate(String key) {
        if (key == null) {
            return;
        }
        // 调用方都在主线程，这里加锁只是为了让"读-改-写"不依赖调用约定
        synchronized (keyGeneration) {
            keyGeneration.put(key, Integer.valueOf(keyGenerationOf(key) + 1));
        }
        cache.remove(key);
        failed.remove(key);
        loading.remove(key);
    }

    /** 这个 key 当前的代次（没有记录 = 0）。 */
    private int keyGenerationOf(String key) {
        Integer value = keyGeneration.get(key);
        return value == null ? 0 : value.intValue();
    }
}
