package com.ginka.explainstone.server;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

/**
 * G.10.1 并发与时序门禁的统一测试底座：**只收任务、由测试手动推进**的调度队列。
 *
 * <p>为什么放在 `server` 测试包里而不是 `testutil`：被注入的 `TaskQueue` 接口
 * （`CatalogStore` / `HashPipeline` / `UploadStore` / `DropStore` / `AudioStore` /
 * `ServerSettings`）都是**包级可见**的，跨包的 `testutil` 实现不了它们。
 *
 * <p>为什么要收成一个工具：早先几处测试各写了一份私有 `ManualQueue`，行为细节（是否带断言、
 * 能不能乱序跑）各不相同；新用例统一用这里的实现，"提交 → 手动跑 → 收敛"的写法就不会再分叉。
 *
 * <p>本类**不影响任何生产代码**：注入点默认是 `null`，未注入时照旧交给真实线程池。
 */
public final class ManualTasks {

    private ManualTasks() {
    }

    /** `CatalogStore` / `UploadStore` / `DropStore` / `AudioStore` / `ServerSettings` 共用的调度口子形状（带 fallback 线程池参数）。 */
    public static final class ManualQueue
        implements CatalogStore.TaskQueue, UploadStore.TaskQueue, DropStore.TaskQueue,
        AudioStore.TaskQueue, ServerSettings.TaskQueue {

        private final List<Runnable> tasks = new ArrayList<Runnable>();

        @Override
        public void execute(ExecutorService fallback, Runnable task) {
            if (task == null) {
                return;
            }
            tasks.add(task);
        }

        public int size() {
            return tasks.size();
        }

        public boolean isEmpty() {
            return tasks.isEmpty();
        }

        /** 按提交顺序跑最早的一个；队列空时直接报错（测试写错了，不该静默通过）。 */
        public void runNext() {
            if (tasks.isEmpty()) {
                throw new AssertionError("没有待执行的后台任务");
            }
            tasks.remove(0).run();
        }

        /** 按提交顺序跑最后一个（用来构造"后提交的先完成"的乱序到达）。 */
        public void runLast() {
            if (tasks.isEmpty()) {
                throw new AssertionError("没有待执行的后台任务");
            }
            tasks.remove(tasks.size() - 1).run();
        }

        /** 按提交顺序全部跑完（每个任务产生的再提交留在队列里，不自动跑）。 */
        public void runAll() {
            while (!tasks.isEmpty()) {
                tasks.remove(0).run();
            }
        }

        /** 当前待执行任务的快照（只读副本，供断言任务条数 / 顺序用）。 */
        public List<Runnable> snapshot() {
            return new ArrayList<Runnable>(tasks);
        }
    }

    /** `HashPipeline` 的调度口子（不带 fallback 参数，签名与上面三个不同）。 */
    public static final class HashQueue implements HashPipeline.TaskQueue {

        private final List<Runnable> tasks = new ArrayList<Runnable>();

        @Override
        public void execute(Runnable task) {
            if (task == null) {
                return;
            }
            tasks.add(task);
        }

        public int size() {
            return tasks.size();
        }

        public boolean isEmpty() {
            return tasks.isEmpty();
        }

        public void runNext() {
            if (tasks.isEmpty()) {
                throw new AssertionError("没有待执行的哈希任务");
            }
            tasks.remove(0).run();
        }

        public void runLast() {
            if (tasks.isEmpty()) {
                throw new AssertionError("没有待执行的哈希任务");
            }
            tasks.remove(tasks.size() - 1).run();
        }

        public void runAll() {
            while (!tasks.isEmpty()) {
                tasks.remove(0).run();
            }
        }
    }
}
