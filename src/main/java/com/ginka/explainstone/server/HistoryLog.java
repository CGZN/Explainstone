package com.ginka.explainstone.server;

import java.util.ArrayList;
import java.util.List;

import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.media.TrackId;

/**
 * 内容历史（`history.ndjson`，U12）：**上传 / 删除 / 复活按哈希分组排成时间线**。
 *
 * <p>它记的是**过程**，与"当前删过什么"的账本分工明确：账本会被重新登记抹掉，历史不会。
 * 只给管理员看、不下发——玩家侧没有、也不该有这条通道。
 *
 * <p>从 {@code CatalogStore} 里拆出来的理由与 `HashPipeline`、`StoreFiles` 一样：那一类原本同时管
 * "目录是什么"和"三类账各自怎么落盘"。三本账里历史最独立（不参与协议版本、客户端只读快照），
 * 所以先拆它。
 *
 * <p><b>两条纪律</b>：
 * <ul>
 *   <li><b>不重复判"能不能写"</b>：闸只有一处（{@link CatalogStore#writesAllowed()}）；
 *       两份判断迟早不一致，那就是"停写期间还写盘"那类事故；</li>
 *   <li><b>事件是流水，不能去重</b>：同一首动两次要留两行（所以是 {@code List} 不是 {@code Set}）。</li>
 * </ul>
 */
public final class HistoryLog {

    /**
     * 待追加的事件。**不能用集合**：历史是流水，同一首动两次要留两行，去重就把时间线掐断了。
     */
    private static final List<HistoryIndex.Pending> PENDING =
        new ArrayList<HistoryIndex.Pending>();

    /**
     * 待追加事件的上限。到顶说明"攒了很久没落盘"（正常每 2 秒就 flush 一次）：
     * 此时改成**整份压缩**——压缩写的是内存里的全部历史，天然包含这些事件。
     */
    private static final int MAX_PENDING = 4096;

    /** 上一条触发的"必须压缩"标记；压缩成功提交后才清。 */
    private static boolean overflow;

    private static History history = new History();

    private HistoryLog() {
    }

    /**
     * 记一条历史事件。
     *
     * <p>只进内存 + 待追加队列；落盘由 {@link #put(boolean)} / {@link #compact(boolean)} 走
     * `WriteQueue`。**不在这里写盘**——调用方全是"正在改内存状态"的路径，主线程不许碰 IO。
     *
     * <p>队列到顶（正常不该发生）时清空队列并置 overflow：压缩写的是内存里的全部历史，
     * 天然包含这些事件，所以清队列不会丢时间线——但**别把"清队列"当成"丢事件"**，
     * 事件只进了内存、落盘时不会被编进行里——重启后时间线就少一段，而且完全静默。
     */
    static void record(TrackId id, History.Kind kind, String name, String who) {
        if (id == null || kind == null) {
            return;
        }
        long now = System.currentTimeMillis();
        history.record(id, kind, name, who, now);
        if (PENDING.size() >= MAX_PENDING) {
            // 攒太久了（正常每 2 秒就 flush）：改成整份压缩，压缩天然包含这些事件。
            // 清空队列是为了不让内存无限涨——它们已经在 history 里了
            overflow = true;
            PENDING.clear();
            return;
        }
        PENDING.add(new HistoryIndex.Pending(id, new History.Event(now, kind, name, who)));
    }

    /** 内容历史快照（调用方只读，深拷贝）。 */
    static List<History.Group> groups() {
        return history.groups();
    }

    /** 某一组内容的深拷贝（认领时取"最后用过的名字"用）。 */
    static History.Group group(TrackId id) {
        return id == null ? null : history.group(id);
    }

    /** 读盘入口：把加载出来的历史换上（{@code CatalogStore} 读盘时调）。 */
    static void load(History loaded) {
        history = loaded == null ? new History() : loaded;
        PENDING.clear();
        overflow = false;
    }

    /** 停服 / 换存档：整份作废。 */
    static void clear() {
        history = new History();
        PENDING.clear();
        overflow = false;
    }

    /**
     * 提交变更（只编待追加的那几行）。
     *
     * @return {@code true} = 走了整份压缩（调用方据此不必再判断"要不要压"）
     */
    static boolean put(boolean urgent) {
        if (!CatalogStore.writesAllowed()) {
            return false;
        }
        if (overflow) {
            compact(urgent);
            return true;
        }
        if (PENDING.isEmpty()) {
            return false;
        }
        byte[] lines = HistoryIndex.delta(history, PENDING);
        PENDING.clear();
        WriteQueue.append(WriteQueue.Kind.HISTORY, lines, urgent);
        return false;
    }

    /** 整份重写（压缩）：把同一组的记录并成一条，顺便把待追加队列清掉。 */
    static void compact(boolean urgent) {
        if (!CatalogStore.writesAllowed()) {
            return;
        }
        PENDING.clear();
        overflow = false;
        WriteQueue.compact(WriteQueue.Kind.HISTORY, HistoryIndex.compacted(history), urgent);
    }
}
