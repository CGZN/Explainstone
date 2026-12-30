package com.ginka.explainstone.server;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 服务端会话代次（决策 DN）：停服 / 换存档时整体推进，旧代次的后台任务结果与副作用一律丢弃。
 *
 * <p>为什么统一成一处：以前每个状态机各有自己的代次字段（扫描、时长 / 编码探测、认领、恢复、
 * 删除、清空、上传收尾、写队列…），重置入口必须挨个推进，漏一个就会出现“旧任务写进新世界”；
 * 后台任务复核时也容易各自为政。现在只有一个只增不减的全局代次：
 * <ul>
 *   <li>{@code ServerState.reset()} 与 {@code CatalogStore.reset()}（实际落在
 *       {@link CatalogPersistence#reset()}）在清理任何子系统之前先调用 {@link #advance()}；</li>
 *   <li>各状态机在提交后台任务时用 {@link #current()} 拍下代次随任务携带；</li>
 *   <li>结果应用、共享静态缓存写入与磁盘副作用（实体落成、临时文件移动、文件删除）之前用
 *       {@link #isCurrent(int)} 逐点复核，旧代次直接放弃。</li>
 * </ul>
 *
 * <p>实现用 {@link AtomicInteger} 而不是类锁：后台线程在锁外复核代次，不参与
 * {@code UploadStore → AudioStore → CatalogStore → DropStore → WriteQueue.LOCK → StoreFiles.COPY_LOCK}
 * 的锁序，也不做任何 IO。初值为 0，每次推进 +1；代次溢出成负数只影响相对比较，不会误判当前。
 */
final class ServerSessionEpoch {

    private static final AtomicInteger CURRENT = new AtomicInteger();

    private ServerSessionEpoch() {
    }

    /** 当前会话代次（原子读，后台线程可无锁调用）。 */
    static int current() {
        return CURRENT.get();
    }

    /** 推进代次并返回新值：只在服务端会话重置入口调用。 */
    static int advance() {
        return CURRENT.incrementAndGet();
    }

    /** 携带的代次是否仍是当前会话；旧代次的结果与副作用都必须丢弃。 */
    static boolean isCurrent(int epoch) {
        return epoch == CURRENT.get();
    }
}
