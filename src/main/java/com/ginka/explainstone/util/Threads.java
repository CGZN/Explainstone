package com.ginka.explainstone.util;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 后台线程与线程池的统一工厂。
 *
 * <p>此前分散在 {@code CatalogStore} / {@code UploadStore} / {@code HashPipeline} 与客户端各处的
 * 匿名 {@code ThreadFactory} 逐字重复（daemon、命名、优先级各写一遍）。统一收在这里：
 * <ul>
 *   <li>{@link #single(String)}：单线程 daemon，线程名固定（客户端 / 测试沿用原有短名）；</li>
 *   <li>{@link #singleLow(String)}：单线程 daemon，低一档优先级，线程名 {@code prefix-1} /
 *       {@code prefix-2}（服务端重 IO 照旧排队，不跟 tick 抢核）；</li>
 *   <li>{@link #fixed(String, int, int)}：固定大小线程池，线程名 {@code prefix-N}。</li>
 * </ul>
 * 所有线程都是 daemon：关停时不需要逐个通知它们退出，也不会拖住 JVM。
 */
public final class Threads {

    private Threads() {
    }

    /** 固定名字的 daemon 线程工厂（默认优先级）。 */
    public static ThreadFactory named(final String name) {
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable task) {
                Thread thread = new Thread(task, name);
                thread.setDaemon(true);
                return thread;
            }
        };
    }

    /** 带递增序号的 daemon 线程工厂：第 N 个线程叫 {@code prefix-N}。 */
    public static ThreadFactory numbered(final String prefix, final int priority) {
        return new ThreadFactory() {
            private int index;

            @Override
            public synchronized Thread newThread(Runnable task) {
                Thread thread = new Thread(task, prefix + "-" + (++index));
                thread.setDaemon(true);
                if (priority > 0) {
                    thread.setPriority(priority);
                }
                return thread;
            }
        };
    }

    /** 固定名字的单线程 daemon（默认优先级）。 */
    public static ExecutorService single(String name) {
        return Executors.newSingleThreadExecutor(named(name));
    }

    /** 低一档优先级的单线程 daemon：重 IO 不跟 tick / 渲染抢核（名字 {@code prefix-N}）。 */
    public static ExecutorService singleLow(String prefix) {
        return Executors.newSingleThreadExecutor(numbered(prefix, Thread.NORM_PRIORITY - 1));
    }

    /** 固定大小线程池，线程带序号、按给定优先级（服务端导入默认低一档）。 */
    public static ExecutorService fixed(String prefix, int threads, int priority) {
        return Executors.newFixedThreadPool(threads, numbered(prefix, priority));
    }
}
