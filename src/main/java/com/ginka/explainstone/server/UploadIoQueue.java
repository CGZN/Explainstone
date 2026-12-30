package com.ginka.explainstone.server;

import java.util.concurrent.ExecutorService;

import com.ginka.explainstone.util.Threads;

/**
 * 上传路径的后台串行队列（决策 DN ③）：`UploadStore` 的全部文件 IO 都排在这一条线程上。
 *
 * <p>为什么单线程 FIFO：上传是"建残片 → 顺序写片并累计摘要 → 收尾校验 → 移入 `store/`"的
 * 单向状态机，同一会话的各步必须按提交顺序执行；单线程天然保证顺序，也让后台任务不必取
 * `UploadStore` 类锁。线程名固定为 `explainstone-upload-io`（DN 点名），便于排查。
 *
 * <p>单测可通过 {@link #setTaskQueueForTest} 注入手动队列卡住后台任务，验证主线程入口与
 * `tick()` 不等待磁盘。
 */
final class UploadIoQueue {

    /** 线程名（与 DN 验收口径一致，固定不加序号后缀）。 */
    static final String THREAD_NAME = "explainstone-upload-io";

    private static final ExecutorService WORKER = Threads.single(THREAD_NAME);

    /** 调度口子：把 `ExecutorService.execute` 换成测试自己的队列。 */
    interface TaskQueue {
        void execute(ExecutorService fallback, Runnable task);
    }

    private static volatile TaskQueue taskQueue;

    static void setTaskQueueForTest(TaskQueue queue) {
        taskQueue = queue;
    }

    /** 提交一个上传 IO 任务；同一会话的先后顺序就是调用本方法的先后顺序。 */
    static void submit(Runnable task) {
        TaskQueue queue = taskQueue;
        if (queue != null) {
            queue.execute(WORKER, task);
        } else {
            WORKER.execute(task);
        }
    }

    private UploadIoQueue() {
    }
}
