package com.ginka.explainstone.server;

import java.util.concurrent.ExecutorService;

import com.ginka.explainstone.util.Threads;

/**
 * 下载分片的后台串行队列（决策 DN ③）：{@code AudioStore} 的解析、stat 与分片读盘都排在这一条线程上。
 *
 * <p>为什么单线程 FIFO：客户端一片一回按序请求，服务端也必须按请求顺序读片并回包；单线程天然
 * 保证顺序，也让文件句柄与同 tick 解析缓存只归读线程所有，后台任务不必取 {@code AudioStore} 类锁。
 * 线程名固定为 {@code explainstone-audio-read}（DN 点名），便于排查。
 *
 * <p>单测可通过 {@link #setTaskQueueForTest} 注入手动队列卡住后台任务，验证发送入口与
 * {@code endTick()} / {@code reset()} 不等待磁盘。
 */
final class AudioReadQueue {

    /** 线程名（与 DN 验收口径一致，固定不加序号后缀）。 */
    static final String THREAD_NAME = "explainstone-audio-read";

    private static final ExecutorService WORKER = Threads.single(THREAD_NAME);

    /** 调度口子：把 `ExecutorService.execute` 换成测试自己的队列。 */
    interface TaskQueue {
        void execute(ExecutorService fallback, Runnable task);
    }

    private static volatile TaskQueue taskQueue;

    static void setTaskQueueForTest(TaskQueue queue) {
        taskQueue = queue;
    }

    /** 提交一个下载 IO 任务；同一玩家的先后顺序就是调用本方法的先后顺序。 */
    static void submit(Runnable task) {
        TaskQueue queue = taskQueue;
        if (queue != null) {
            queue.execute(WORKER, task);
        } else {
            WORKER.execute(task);
        }
    }

    private AudioReadQueue() {
    }
}
