package com.ginka.explainstone.server;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import com.ginka.explainstone.util.Log;

/**
 * 投放口与拒收区的**清空**（PLAN §4.13 U67：从 {@link DropStore} 拆出的职责之一）。
 *
 * <p>清空请求、结果队列、后台执行器与测试钩子仍住在 {@link DropStore}；这里只搬移实现，
 * 所有方法入口由 {@link DropStore} 一行转发。代次检查仍在提交与回调两侧。
 */
final class DropPurge {

    private DropPurge() {
    }

    /**
     * 清空投放口**与拒收区**：`music/` 里受管的原件 + `rejected/` 里所有普通文件。
     *
     * <p><b>为什么拒收区也一起清</b>：`rejected/` 里放的全是"不合格"的失败品——超单文件上限的、
     * 格式不在 `dropFormats` 里的。它们不影响播放，但会一直占到拒收区上限（默认 512 MiB）
     * 才被挤掉；管理员真正想腾地方时，"清投放口"与"清失败品"是同一个念头。
     *
     * <p>两处都不碰 `store/`，也都不是列表的真身：删掉之后重新拷一份原件就能重建，所以这条命令
     * 仍然不需要二次确认码。
     *
     * <p>**拒收区删的是全部普通文件，不按扩展名筛**——那里本就收 mp3 / flac / 说明书，
     * 上限也按全部文件算（见 {@link DropEviction#enforceRejectLimit}）。同理，管理员自己塞进去的文件也会被清掉：
     * 那个目录是隔离区，不是给人存东西的。子目录不递归删除（不是我们放的东西，也不在统计口径里）。
     *
     * @return 两处各删掉多少；删不掉的各自留一行 WARN——"清空了"与"删了一半"必须能从返回值和日志里分开
     */
    static DropStore.PurgeResult purge() {
        DropStore.PurgeResult result = purgeBody(-1);
        if (result.files > 0 || result.rejectFiles > 0) {
            DropUsage.invalidateUsageCache();
        }
        return result;
    }

    /** 代次已变（或 reset）就中止后台清空：返回 true 时调用方必须立刻停止继续删。 */
    private static boolean purgeAborted(int epoch) {
        return epoch >= 0 && !ServerSessionEpoch.isCurrent(epoch);
    }

    /** 单测检查点；生产为 null。 */
    private static void runPurgeHook(File target) {
        DropStore.PurgeHook hook = DropStore.purgeHook;
        if (hook != null) {
            hook.checkpoint(target);
        }
    }

    /**
     * 清空本体（不加类锁、不动占用缓存）：列两处目录并删文件，供同步 {@link #purge()}
     * 与后台 {@link #purgeAsync(Consumer)} 共用。
     *
     * <p>后台调用传入发起时的代次（{@code epoch >= 0}）：列目录前与每次删除前都用
     * {@link ServerSessionEpoch#isCurrent(int)} 复核代次（原子读，无需类锁）。删除本身不在类锁里做
     * （决策 DN：锁内只做内存操作），中止时返回 {@code null}（由调用方按代次补失败回话）。
     */
    private static DropStore.PurgeResult purgeBody(int epoch) {
        if (purgeAborted(epoch)) {
            return null;
        }
        int files = 0;
        long bytes = 0L;
        int sawFiles = 0;
        File music = CatalogStore.musicDir();
        runPurgeHook(music);
        if (purgeAborted(epoch)) {
            return null;
        }
        File[] drop = music.listFiles();
        if (drop != null) {
            for (File file : drop) {
                if (!file.isFile() || !DropStore.isManaged(file.getName())) {
                    continue;
                }
                if (purgeAborted(epoch)) {
                    return null;
                }
                runPurgeHook(file);
                if (purgeAborted(epoch)) {
                    return null;
                }
                sawFiles++;
                long size = file.length();
                if (purgeAborted(epoch)) {
                    return null;
                }
                if (file.delete()) {
                    files++;
                    bytes += size;
                } else {
                    Log.warn("drop purge failed name=" + file.getName() + " size=" + size);
                }
            }
        }
        int rejectFiles = 0;
        long rejectBytes = 0L;
        int sawRejectFiles = 0;
        File reject = DropStore.rejectDir();
        if (purgeAborted(epoch)) {
            return null;
        }
        runPurgeHook(reject);
        if (purgeAborted(epoch)) {
            return null;
        }
        File[] rejects = reject.listFiles();
        if (rejects != null) {
            for (File file : rejects) {
                if (!file.isFile()) {
                    continue;
                }
                if (purgeAborted(epoch)) {
                    return null;
                }
                runPurgeHook(file);
                if (purgeAborted(epoch)) {
                    return null;
                }
                sawRejectFiles++;
                long size = file.length();
                if (purgeAborted(epoch)) {
                    return null;
                }
                if (file.delete()) {
                    rejectFiles++;
                    rejectBytes += size;
                } else {
                    Log.warn("reject purge failed name=" + file.getName() + " size=" + size);
                }
            }
        }
        if (files > 0 || rejectFiles > 0) {
            // 字段名 ASCII：latest.log 是平台编码，中文 grep 不到
            Log.info("purge done drop-files=" + files + " drop-bytes=" + bytes
                + " reject-files=" + rejectFiles + " reject-bytes=" + rejectBytes
                + " (store/ untouched)");
        }
        return new DropStore.PurgeResult(files, bytes, rejectFiles, rejectBytes, sawFiles, sawRejectFiles);
    }

    /**
     * 异步清空（B5）：`/es clear` 不再在 tick 线程删目录。删除在后台 `explainstone-purge`
     * 执行，结果由主线程 {@link #applyPurgeResults()} 作废占用缓存并回调。
     */
    static void purgeAsync(final Consumer<DropStore.PurgeResult> callback) {
        if (callback == null) {
            return;
        }
        final DropStore.PurgeRequest request;
        synchronized (DropStore.class) {
            request = new DropStore.PurgeRequest(ServerSessionEpoch.current(), callback);
            DropStore.PURGE_PENDING.add(request);
        }
        try {
            dispatch(DropStore.PURGE_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    if (!ServerSessionEpoch.isCurrent(request.epoch)) {
                        // 旧代次：不删任何文件；若 reset 未结算该请求，也要给发起者确定失败回话
                        completePurge(request, DropStore.PURGE_FAILED);
                        return;
                    }
                    DropStore.PurgeResult result;
                    try {
                        result = purgeBody(request.epoch);
                    } catch (Throwable t) {
                        Log.warn("drop purge failed", t);
                        // 失败回话要落到 purge_failed，而不是"本来就是空的"
                        result = new DropStore.PurgeResult(0, 0L, 0, 0L, 1, 0);
                    }
                    if (result == null) {
                        // 代次已变被中止：若 reset 已结算则静默，否则补确定失败回话（不静默丢回调）
                        completePurge(request, DropStore.PURGE_FAILED);
                        return;
                    }
                    completePurge(request, result);
                }
            });
        } catch (RuntimeException e) {
            Log.warn("drop purge schedule failed", e);
            if (cancelPurge(request)) {
                callback.accept(DropStore.PURGE_FAILED);
            }
        }
    }

    private static void dispatch(ExecutorService executor, Runnable task) {
        DropStore.TaskQueue queue = DropStore.taskQueue;
        if (queue != null) {
            queue.execute(executor, task);
        } else {
            executor.execute(task);
        }
    }

    /** 后台完成：请求仍在途（没被 reset 结算）才排进结果队列（调用方不持类锁）。 */
    private static void completePurge(DropStore.PurgeRequest request, DropStore.PurgeResult result) {
        synchronized (DropStore.class) {
            if (!DropStore.PURGE_PENDING.remove(request)) {
                return;
            }
            if (!ServerSessionEpoch.isCurrent(request.epoch)) {
                DropStore.PURGE_DONE.add(new DropStore.PurgeDone(ServerSessionEpoch.current(),
                    request.callback, DropStore.PURGE_FAILED));
                return;
            }
            DropStore.PURGE_DONE.add(new DropStore.PurgeDone(request.epoch, request.callback, result));
        }
    }

    /** 调度失败时撤销在途登记；已被 reset 结算返回 false（不能再回调第二次）。 */
    private static boolean cancelPurge(DropStore.PurgeRequest request) {
        synchronized (DropStore.class) {
            return DropStore.PURGE_PENDING.remove(request);
        }
    }

    /** 主线程每 tick 取回后台清空结果（{@link CatalogTicker} 调）：作废占用缓存并按序回调。 */
    static void applyPurgeResults() {
        List<DropStore.PurgeDone> applied = new ArrayList<DropStore.PurgeDone>();
        boolean changed = false;
        DropStore.PurgeDone done;
        while ((done = DropStore.PURGE_DONE.poll()) != null) {
            if (!ServerSessionEpoch.isCurrent(done.epoch)) {
                // 迟到结果不能静默丢回调：换成确定失败结果交付
                if (done.callback != null) {
                    applied.add(new DropStore.PurgeDone(ServerSessionEpoch.current(),
                        done.callback, DropStore.PURGE_FAILED));
                }
                continue;
            }
            applied.add(done);
            if (done.result.files > 0 || done.result.rejectFiles > 0) {
                changed = true;
            }
        }
        if (changed) {
            DropUsage.invalidateUsageCache();
        }
        for (DropStore.PurgeDone item : applied) {
            try {
                if (item.callback != null) {
                    item.callback.accept(item.result);
                }
            } catch (RuntimeException e) {
                Log.warn("drop purge callback failed", e);
            }
        }
    }
}
