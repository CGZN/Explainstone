package com.ginka.explainstone.client;

import java.io.File;
import java.util.List;
import java.util.Set;

import com.ginka.explainstone.logic.LocalTrackStatus;

/**
 * **「全部上传」的后端**：把上传页上所有「可上传」的行一次性交给 {@link Uploader}。
 *
 * <p>为什么不在界面里写这个循环：循环里带着两个判断——**目录没到就一律不传**（那时候每一行
 * 都只能算"不知道"，放行等于把刚传完的歌再传一遍）、**点完要数得清几首真的进了队**。
 * 这两条都是业务口径，界面只该拿结论去写状态行。§4.12 的分工也不许界面碰上传队列。
 *
 * <p>为什么按行来而不是自己扫目录：行是 {@link LocalTrackStatus} 按"八态"判好的，
 * 界面上看到的和传出去必须是同一份——自己再扫一遍，就会出现"这一行写着不可上传，却照样发了包"。
 */
public final class UploadBatch {

    private UploadBatch() {
    }

    /** 一次批量的结果。{@code refused} = 点了但没进队（配额不够 / 已在通道里 / 名字重复）。 */
    public static final class Result {

        public final int ready;
        public final int queued;
        public final int refused;
        /** 本次未参与上传、需要改名的冲突行数量（{@link LocalTrackStatus.State#NEED_RENAME}）。 */
        public final int needRename;

        Result(int ready, int queued, int needRename) {
            this.ready = ready;
            this.queued = Math.max(0, Math.min(ready, queued));
            this.refused = ready - this.queued;
            this.needRename = Math.max(0, needRename);
        }
    }

    /**
     * 逐行起上传。
     *
     * <p>顺序就是列表顺序：{@code Uploader} 的队列是 FIFO，玩家看到的"等待上传"顺序
     * 与他点之前那份列表一致。
     *
     * @param dir  本机 {@code music/}；为空时什么都不做
     * @param rows 上传页当前那份行（**必传**，不在这里重扫）
     */
    public static Result uploadAll(File dir, List<LocalTrackStatus.Row> rows) {
        if (dir == null || rows == null || rows.isEmpty()) {
            return new Result(0, 0, 0);
        }
        // 与服务端目录未知时同样的闸：不知道服务端有没有这一首，放行就可能重复上传
        if (!ClientCatalog.isKnown()) {
            return new Result(0, 0, 0);
        }
        int ready = 0;
        int needRename = 0;
        for (LocalTrackStatus.Row row : rows) {
            if (row == null) {
                continue;
            }
            if (row.state == LocalTrackStatus.State.NEED_RENAME) {
                needRename++;
                continue;
            }
            if (!row.actionable()) {
                continue;
            }
            ready++;
            Uploader.startQuiet(new File(dir, row.name), row.name);
        }
        // 数"真的进了队"：点完之后再查一次通道，而不是假设每一次点击都成功
        //（配额、同曲重复、被顶掉都会让某一首根本没进去）
        Set<String> inFlight = Uploader.inFlightNames();
        int queued = 0;
        for (LocalTrackStatus.Row row : rows) {
            if (row != null && row.actionable() && inFlight.contains(row.name)) {
                queued++;
            }
        }
        return new Result(ready, queued, needRename);
    }
}
