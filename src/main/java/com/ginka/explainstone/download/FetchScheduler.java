package com.ginka.explainstone.download;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.ginka.explainstone.logic.RetryBackoff;
import com.ginka.explainstone.media.TrackId;

/**
 * 取回调度状态机（纯逻辑，不碰网络、磁盘、Minecraft 或线程）。
 *
 * <p>同一时刻只有一个活动 {@link FetchTask}，每个任务同一时刻只有一个在途分片；等待队列不保存
 * 全部预取任务对象，而是每 tick 由 {@link FetchPlanner} 从当前输入重算。这样：
 * <ul>
 *   <li>手动需求（{@code enqueueManual}）只是放进手动表，下一次有空位时优先于所有自动需求，
 *       但不会打断已经在下载的任务；</li>
 *   <li>播放列表 / 当前曲目变化后，等待中的自动需求立即按新优先级重排；</li>
 *   <li>失败 / 缺席的曲目在冷却期会被跳过，让下一首可播的等待曲目继续取回。</li>
 * </ul>
 *
 * <p>线程约定：所有方法只在客户端主线程调用；IO 结果必须带任务令牌（{@link FetchTask#token()}）
 * 交回，旧令牌的迟到结果一律忽略。
 */
public final class FetchScheduler {

    /** 等下一片的时限（tick）。 */
    static final int TIMEOUT_TICKS = 100;
    /** 挂起后隔多久从同一片续要（tick）。 */
    static final int RETRY_COOLDOWN_TICKS = 200;
    /** 同一连接连续超时几次判失败。 */
    static final int MAX_TIMEOUTS = 5;
    /** 服务端说没有这首后，隔多久再自动问（tick）。 */
    static final int ABSENT_RETRY_TICKS = 1200;

    public enum ManualResult {
        /** 这个 id 已经在当前活动任务里，不重开也不入等待表。 */
        ACTIVE,
        /** 已进入等待表（重复请求同 id 时保持原来的请求顺序）。 */
        QUEUED
    }

    private FetchTask active;
    /** 手动等待表：按首次手动请求顺序（LinkedHashMap 迭代序）。 */
    private final LinkedHashMap<TrackId, String> manualQueue = new LinkedHashMap<TrackId, String>();
    /** 连续失败次数；reset 保留，clearState / 成功 / refetch / 手动请求清掉。 */
    private final Map<TrackId, Integer> failures = new HashMap<TrackId, Integer>();
    private final Map<TrackId, Long> retryAt = new HashMap<TrackId, Long>();
    private final Map<TrackId, Long> absentUntil = new HashMap<TrackId, Long>();
    private long nextToken = 1L;
    private boolean connectionWasPresent;

    public FetchTask activeTask() {
        return active;
    }

    public boolean isActive(TrackId id) {
        return active != null && active.id().equals(id);
    }

    /** 当前活动任务的进度；没有活动任务或不是这个 id 返回 -1，未收到首片返回 0。 */
    public int progressPercent(TrackId id) {
        if (id == null || active == null || !active.id().equals(id)) {
            return -1;
        }
        return active.progressPercent();
    }

    /** 这个 id 是否在缺席冷却中；到点自动清理。 */
    public boolean isAbsent(TrackId id, long nowTick) {
        if (id == null) {
            return false;
        }
        Long until = absentUntil.get(id);
        if (until == null) {
            return false;
        }
        if (nowTick >= until.longValue()) {
            absentUntil.remove(id);
            return false;
        }
        return true;
    }

    public int failures(TrackId id) {
        Integer value = failures.get(id);
        return value == null ? 0 : value.intValue();
    }

    /** 下次允许自动重试的 tick；没有退避记录返回 -1。 */
    public long retryAtOf(TrackId id) {
        Long value = retryAt.get(id);
        return value == null ? -1L : value.longValue();
    }

    public List<TrackId> manualIds() {
        return Collections.unmodifiableList(new ArrayList<TrackId>(manualQueue.keySet()));
    }

    /**
     * 玩家手动要求取回。
     *
     * <p>手动只改等待顺序（优先级最高），不打断当前正在下载的任务；同 id 已在活动任务中返回
     * {@link ManualResult#ACTIVE}。会清掉该 id 的退避、缺席冷却与连续失败停手状态，允许立即再试一次。
     */
    public ManualResult enqueueManual(TrackId id, String name) {
        if (id == null) {
            throw new IllegalArgumentException("id 不能为空");
        }
        if (active != null && active.id().equals(id)) {
            return ManualResult.ACTIVE;
        }
        retryAt.remove(id);
        absentUntil.remove(id);
        failures.remove(id);
        if (!manualQueue.containsKey(id)) {
            manualQueue.put(id, name == null || name.isEmpty() ? id.hex() : name);
        }
        return ManualResult.QUEUED;
    }

    /**
     * 推进一 tick。
     *
     * @param nowTick   调度用的世界 tick（客户端主线程传入）
     * @param connected 当前是否有活动连接
     * @param input     这一 tick 的播放列表 / 目录 / 可播集合快照
     * @return 需要外层执行的动作（发请求、写片、失败、完成等），按发生顺序排列
     */
    public List<FetchAction> tick(long nowTick, boolean connected, FetchPlanner.Input input) {
        if (input == null) {
            throw new IllegalArgumentException("input 不能为空");
        }
        List<FetchAction> actions = new ArrayList<FetchAction>();
        boolean resumed = connected && !connectionWasPresent;
        connectionWasPresent = connected;
        pruneAvailableManual(input);
        if (!connected) {
            if (active != null) {
                active.touch(nowTick);
            }
            return actions;
        }
        if (active != null) {
            if (active.finalizing()) {
                return actions;
            }
            if (resumed) {
                // 重连首帧：在途请求已经丢了，立刻从同一片重发，不消耗失败次数
                sendNext(active, nowTick, actions);
                return actions;
            }
            if (active.waiting()) {
                if (nowTick >= active.retryAt()) {
                    sendNext(active, nowTick, actions);
                }
                return actions;
            }
            if (nowTick - active.lastChunkTick() > TIMEOUT_TICKS) {
                int timeouts = active.recordTimeout();
                if (timeouts >= MAX_TIMEOUTS) {
                    actions.addAll(failActive(active, "服务端连续 " + MAX_TIMEOUTS + " 次没有响应", nowTick));
                } else {
                    active.markWaiting(nowTick + RETRY_COOLDOWN_TICKS);
                    actions.add(FetchAction.stall(active.token(), active.id(), active.name(),
                        timeouts, active.retryAt()));
                }
            }
            return actions;
        }
        FetchPlanner.Demand next = chooseNext(nowTick, input);
        if (next != null) {
            start(next, nowTick, actions);
        }
        return actions;
    }

    /**
     * 收到服务端一片（纯元数据，不碰字节）。
     *
     * @return 写片 / 下一片请求 / 失败 / 缺席等动作
     */
    public List<FetchAction> onChunk(long nowTick, TrackId id, long totalBytes, int index, int length) {
        List<FetchAction> actions = new ArrayList<FetchAction>();
        if (active == null || id == null || !active.id().equals(id)
            || active.finalizing() || active.waiting()) {
            return actions;
        }
        FetchTask task = active;
        if (totalBytes < 0L) {
            active = null;
            long until = nowTick + ABSENT_RETRY_TICKS;
            absentUntil.put(task.id(), Long.valueOf(until));
            actions.add(FetchAction.absent(task.token(), task.id(), task.name(), until));
            return actions;
        }
        String error = task.acceptChunk(totalBytes, index, length, nowTick);
        if (error != null) {
            actions.addAll(failActive(task, error, nowTick));
            return actions;
        }
        boolean last = task.finalizing();
        actions.add(FetchAction.writeChunk(task.token(), task.id(), task.name(), index, length, last));
        if (!last) {
            sendNext(task, nowTick, actions);
        }
        return actions;
    }

    /**
     * 最后一片的磁盘收尾结果。
     *
     * @param token 发起收尾时的任务令牌；与当前活动任务不符的迟到结果直接忽略
     */
    public List<FetchAction> onFinalizeResult(long token, TrackId id, boolean success, String reason,
                                              long nowTick) {
        List<FetchAction> actions = new ArrayList<FetchAction>();
        if (active == null || active.token() != token || id == null || !active.id().equals(id)
            || !active.finalizing()) {
            return actions;
        }
        FetchTask task = active;
        if (success) {
            active = null;
            failures.remove(id);
            retryAt.remove(id);
            absentUntil.remove(id);
            actions.add(FetchAction.complete(token, id, task.name(),
                task.totalBytes() < 0L ? 0L : task.totalBytes()));
        } else {
            actions.addAll(failActive(task, reason == null || reason.isEmpty() ? "写入失败" : reason, nowTick));
        }
        return actions;
    }

    /** 非末片写入失败（由外层 IO 结果交回；旧令牌结果忽略）。 */
    public List<FetchAction> onWriteFailed(long token, TrackId id, String reason, long nowTick) {
        List<FetchAction> actions = new ArrayList<FetchAction>();
        if (active == null || active.token() != token || id == null || !active.id().equals(id)) {
            return actions;
        }
        actions.addAll(failActive(active, reason == null || reason.isEmpty() ? "写入失败" : reason, nowTick));
        return actions;
    }

    /**
     * 目录被整份替换：手动等待表里已不在新目录中的 id 移出，仍在的按新目录的第一个名字更新；
     * 当前活动任务不被打断（决策 DQ ②），自动需求本来每 tick 由 {@link FetchPlanner} 重算。
     */
    public void onCatalogReplaced(Set<TrackId> knownIds, Map<TrackId, String> names) {
        if (manualQueue.isEmpty() || knownIds == null) {
            return;
        }
        Iterator<Map.Entry<TrackId, String>> iterator = manualQueue.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<TrackId, String> entry = iterator.next();
            if (!knownIds.contains(entry.getKey())) {
                iterator.remove();
                continue;
            }
            String name = names == null ? null : names.get(entry.getKey());
            if (name != null && !name.isEmpty()) {
                entry.setValue(name);
            }
        }
    }

    /** 断线 / 换服 / 重置现场：取消活动任务、清等待与按 tick 记的表，保留连续失败次数。 */
    public List<FetchAction> reset() {
        List<FetchAction> actions = new ArrayList<FetchAction>();
        cancelActive("会话重置", actions);
        manualQueue.clear();
        retryAt.clear();
        absentUntil.clear();
        connectionWasPresent = false;
        return actions;
    }

    /** `/es reload`：取消活动任务并清空全部状态（含连续失败次数）。 */
    public List<FetchAction> clearState() {
        List<FetchAction> actions = new ArrayList<FetchAction>();
        cancelActive("清空取回状态", actions);
        manualQueue.clear();
        retryAt.clear();
        absentUntil.clear();
        failures.clear();
        connectionWasPresent = false;
        return actions;
    }

    /**
     * 缓存文件判坏后重新取回：取消同 id 的活动任务、清该 id 的失败 / 缺席 / 退避，
     * 并把该 id 放入等待表（排在已有手动等待之后、所有自动需求之前）重新取回。
     */
    public List<FetchAction> refetch(TrackId id, String name) {
        if (id == null) {
            throw new IllegalArgumentException("id 不能为空");
        }
        List<FetchAction> actions = new ArrayList<FetchAction>();
        failures.remove(id);
        retryAt.remove(id);
        absentUntil.remove(id);
        if (active != null && active.id().equals(id)) {
            actions.add(FetchAction.cancel(active.token(), active.id(), active.name(), "缓存作废，重新取回"));
            active = null;
        }
        if (!manualQueue.containsKey(id)) {
            manualQueue.put(id, name == null || name.isEmpty() ? id.hex() : name);
        }
        return actions;
    }

    private FetchPlanner.Demand chooseNext(long nowTick, FetchPlanner.Input input) {
        List<FetchPlanner.Demand> manual = new ArrayList<FetchPlanner.Demand>(manualQueue.size());
        for (Map.Entry<TrackId, String> entry : manualQueue.entrySet()) {
            manual.add(FetchPlanner.Demand.manual(entry.getKey(), entry.getValue()));
        }
        List<FetchPlanner.Demand> ordered = FetchPlanner.plan(input, manual);
        for (FetchPlanner.Demand demand : ordered) {
            if (demand.kind() == FetchPlanner.Kind.MANUAL) {
                return demand;
            }
            if (automaticEligible(demand.id(), nowTick)) {
                return demand;
            }
        }
        return null;
    }

    private void start(FetchPlanner.Demand demand, long nowTick, List<FetchAction> actions) {
        FetchTask task = new FetchTask(demand.id(), demand.name(), nextToken++, nowTick);
        active = task;
        if (demand.kind() == FetchPlanner.Kind.MANUAL) {
            manualQueue.remove(demand.id());
        }
        sendNext(task, nowTick, actions);
    }

    private void sendNext(FetchTask task, long nowTick, List<FetchAction> actions) {
        int index = task.expectedChunkIndex();
        task.markRequestSent(index, nowTick);
        actions.add(FetchAction.sendChunk(task.token(), task.id(), task.name(), index));
    }

    private List<FetchAction> failActive(FetchTask task, String reason, long nowTick) {
        List<FetchAction> actions = new ArrayList<FetchAction>();
        if (task == null || active != task) {
            return actions;
        }
        active = null;
        int fails = failures(task.id()) + 1;
        failures.put(task.id(), Integer.valueOf(fails));
        long delay = RetryBackoff.delayTicks(fails <= 0 ? 1 : fails);
        long until = nowTick + delay;
        retryAt.put(task.id(), Long.valueOf(until));
        actions.add(FetchAction.fail(task.token(), task.id(), task.name(), reason, fails, until));
        return actions;
    }

    private boolean automaticEligible(TrackId id, long nowTick) {
        if (isAbsent(id, nowTick)) {
            return false;
        }
        Long until = retryAt.get(id);
        if (until != null) {
            if (nowTick < until.longValue()) {
                return false;
            }
            retryAt.remove(id);
        }
        return !RetryBackoff.exhausted(failures(id));
    }

    private void pruneAvailableManual(FetchPlanner.Input input) {
        if (manualQueue.isEmpty()) {
            return;
        }
        List<TrackId> done = new ArrayList<TrackId>();
        for (TrackId id : manualQueue.keySet()) {
            if (input.available().contains(id)) {
                done.add(id);
            }
        }
        for (TrackId id : done) {
            manualQueue.remove(id);
        }
    }

    private void cancelActive(String reason, List<FetchAction> actions) {
        if (active == null) {
            return;
        }
        actions.add(FetchAction.cancel(active.token(), active.id(), active.name(), reason));
        active = null;
    }
}
