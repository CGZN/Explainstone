package com.ginka.explainstone.client;

import java.util.ArrayList;
import java.util.List;

import com.ginka.explainstone.client.gui.GuiText;
import com.ginka.explainstone.logic.UploadQuota;
import com.ginka.explainstone.util.Log;

/**
 * 客户端上传队列的纯内存判定：配额准入、队列定位、剪枝、服务端用量回填、
 * 卡住者与在飞判定、确认抹账。
 *
 * <p>状态仍只住在 {@link Uploader.State}（{@code Uploader.STATE}）；这里不持有副本、
 * 不做 IO、不切线程。所有调用都在客户端主线程。
 */
final class UploadQueue {

    private UploadQueue() {
    }

    /**
     * 队列还能不能再收一首：**都传完之后不超个人配额**。
     *
     * <p>账怎么算：本会话已传成功的（入服前传过多少客户端不知道，起手按 0）+ 队里已经排着的 + 这一首。
     * 服务端报过真实用量之后（{@link #noteServerUsage}）就以服务端为准。
     */
    static UploadQuota.Verdict admit(long size) {
        long heldBytes = Uploader.STATE.sessionBytes;
        int heldTracks = Uploader.STATE.sessionTracks;
        // 正在占通道的那一首也要算：只算"传成功的 + 队里的"会漏掉它
        if (Uploader.STATE.job != null) {
            heldBytes += Uploader.STATE.job.size;
            heldTracks++;
        }
        for (Uploader.Job next : Uploader.STATE.queue) {
            heldBytes += next.size;
            heldTracks++;
        }
        return UploadQuota.admit(heldBytes, heldTracks, size);
    }

    /** 队里有没有这个名字（有就返回从 0 数的位置，没有返回 -1）。 */
    static int indexInQueue(String name) {
        int index = 0;
        for (Uploader.Job next : Uploader.STATE.queue) {
            if (next.name.equals(name)) {
                return index;
            }
            index++;
        }
        return -1;
    }

    /**
     * 服务端报的真实用量，**以它为准**：入服前传过多少、中途管理员删过没有，只有服务端知道。
     * 负数表示这次没给这一项（例如 {@code QUOTA_BYTES} 只说字节、不说首数）。
     */
    static void noteServerUsage(long usedBytes, int usedTracks) {
        if (usedBytes >= 0L) {
            Uploader.STATE.sessionBytes = usedBytes;
        }
        if (usedTracks >= 0) {
            Uploader.STATE.sessionTracks = usedTracks;
        }
    }

    /**
     * 按刚知道的用量，把队里已经放不下的那几首摘掉（放得下的保留原顺序）。
     *
     * <p>不摘的话它们会挨个被服务端拒收——一次配额失败变成 N 次，玩家得读 N 条一模一样的失败。
     */
    static int pruneQueue() {
        if (Uploader.STATE.queue.isEmpty()) {
            return 0;
        }
        // 判定在 UploadQuota.keepable（贪心：放不下的跳过，后面更小的仍可能留下；
        // 用"放到第一首放不下就截断"会把一首大文件后面的全挤掉）
        Uploader.Job[] all = Uploader.STATE.queue.toArray(
            new Uploader.Job[Uploader.STATE.queue.size()]);
        long[] sizes = new long[all.length];
        for (int i = 0; i < all.length; i++) {
            sizes[i] = all[i].size;
        }
        long heldBytes = Uploader.STATE.sessionBytes;
        int heldTracks = Uploader.STATE.sessionTracks;
        // 与 admit 同一口径：正在通道里的那一首也占着配额（见 UploadQuota.keepable 的 held 参数）
        if (Uploader.STATE.job != null) {
            heldBytes += Uploader.STATE.job.size;
            heldTracks++;
        }
        int[] keepIndex = UploadQuota.keepable(sizes, heldBytes, heldTracks);
        if (keepIndex.length == all.length) {
            return 0;
        }
        List<Uploader.Job> keep = new ArrayList<Uploader.Job>(keepIndex.length);
        int cursor = 0;
        for (int i = 0; i < all.length; i++) {
            if (cursor < keepIndex.length && keepIndex[cursor] == i) {
                keep.add(all[i]);
                cursor++;
            } else {
                // 被摘掉的任务如果还在等确认，必须同步从 confirmQueue 里摘掉：
                // 否则确认框会对着一个已经不在队里的任务弹出来（回答也只会静默落空）
                Uploader.detach(all[i]);
                Log.info("upload queue dropped name=" + all[i].name + " size=" + all[i].size
                    + " why=quota");
            }
        }
        int dropped = all.length - keep.size();
        Uploader.STATE.queue.clear();
        Uploader.STATE.queue.addAll(keep);
        return dropped;
    }

    /** 摘完把结果告诉玩家（不摘就什么也不说，免得每次失败都补一句废话）。 */
    static void reportPruned(boolean quiet) {
        int dropped = pruneQueue();
        if (dropped > 0) {
            Uploader.notify(quiet, GuiText.format("msg.explainstone.upload.queue_pruned",
                String.valueOf(dropped)));
            Log.info("upload queue pruned count=" + dropped + " left="
                + Uploader.STATE.queue.size());
        }
    }

    /** 当前卡着的是哪首（回话里用）：正在占通道的优先，其次是队头。 */
    static String blocker() {
        return Uploader.STATE.job != null ? Uploader.STATE.job.name
            : (Uploader.STATE.queue.isEmpty() ? "?" : Uploader.STATE.queue.peekFirst().name);
    }

    /** 这个名字是不是已经在通道里 / 队里了。 */
    static boolean inFlight(String name) {
        return (Uploader.STATE.job != null && name.equals(Uploader.STATE.job.name))
            || indexInQueue(name) >= 0;
    }

    /** 这个任务还作数吗：占着通道，或还排在队里。断线 / 取消 / 超时之后都不是。 */
    static boolean isLive(Uploader.Job target) {
        return target == Uploader.STATE.job || Uploader.STATE.queue.contains(target);
    }

    /**
     * 玩家确认过「传回去」：把客户端账本那一条**当场**抹掉（乐观更新，幂等）。
     *
     * <p>两处调：{@link UploadConfirm#answerConfirm}（点按钮的那一刻，排在队里的那首也算）与
     * {@link UploadConfirm#requestAccept}（命令通道 / 服务端回 `NEED_CONFIRM` 之后重发的那一刻）。
     * 抹早了不怕：失败时 {@link Uploader#fail} 会强制拉一份，服务端下一版账本也会整份覆盖回来。
     */
    static void forgetDeleted(Uploader.Job fresh) {
        if (!fresh.confirmed || fresh.id == null) {
            return;
        }
        DeletedMirror.forget(fresh.id);
    }
}
