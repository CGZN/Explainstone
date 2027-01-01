package com.ginka.explainstone.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.ginka.explainstone.download.FetchAction;
import com.ginka.explainstone.download.FetchPlanner;
import com.ginka.explainstone.download.FetchScheduler;
import com.ginka.explainstone.download.FetchTask;
import com.ginka.explainstone.logic.RetryBackoff;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketFileChunk;
import com.ginka.explainstone.net.PacketFileRequest;
import com.ginka.explainstone.playback.PlaybackClock;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;

/**
 * 客户端取回曲目的门面与协调层（决策 DQ 第 3 批）。
 *
 * <p>它只做四件事：每 tick 从 {@link ClientSpeakerCache} 的非过期播放 / 暂停快照与
 * {@link #reportCurrent} 的当前曲目上报构造 {@link FetchPlanner.Input} 并推进
 * {@link FetchScheduler}；把调度器给出的 {@link FetchAction} 翻译成网络请求、日志、元信息
 * 作废与重扫；接收分片并把字节与任务令牌交给 {@link CacheStore}；在 {@code reset} /
 * {@code clearState} / {@code refetch} 时递增缓存代次并撤销任务令牌。
 *
 * <p>下载状态机与优先级在纯逻辑 {@code download/} 包；磁盘写入、摘要、替换与清理全部在
 * {@link CacheStore} 的 {@code explainstone-fetch-io} 线程，主线程不直接碰磁盘句柄与文件内容。
 * 同一时刻只有一个活动任务、每个任务只有一个在途分片；后台结果迟到时由令牌与缓存代次双重丢弃。
 */
public final class FileFetcher {


    /** 发分片请求的出口；单测可换成记录器，不经过网络。 */
    interface RequestSender {
        void send(TrackId id, int index);
    }

    private static final RequestSender DEFAULT_REQUEST_SENDER = new RequestSender() {
        @Override
        public void send(TrackId id, int index) {
            ModNetwork.sendToServer(new PacketFileRequest(id, index));
        }
    };

    /**
     * 取回协调状态：调度状态机、本 tick 上报集合、日志去重集合、tick 计数与分片请求出口；
     * 断线 / 换服从 {@link #reset()} 清理，{@code /es reload} 从 {@link #clearState()} 清理。
     */
    private static final class State {
        /** 调度状态机；只在客户端主线程推进。 */
        FetchScheduler scheduler = new FetchScheduler();
        /** 本 tick 由 {@link SpeakerPlayback} 上报的"当前正在播放且本设备缺失"的曲目名。 */
        final Set<String> CURRENT_REPORTS = new LinkedHashSet<String>();
        /** 已经打过"本设备没有曲目"日志的曲目 id：自动预取不为每首 / 每 tick 刷屏。 */
        final Set<TrackId> ANNOUNCED = new HashSet<TrackId>();
        long tick;
        /** 发分片请求的出口；单测可换成记录器，不经过网络。 */
        RequestSender requestSender = DEFAULT_REQUEST_SENDER;
        /** 名字 → id 映射的缓存（按 {@link ClientCatalog#version()}；目录替换时作废，AUD-C2-2）。 */
        int catalogVersion = Integer.MIN_VALUE;
        Map<String, TrackId> catalogIndex = Collections.<String, TrackId>emptyMap();
        /** 可播集合缓存：只在 {@link TrackLibrary#resolution()} 变化时整体作废（AUD-C2-2）。 */
        long playableResolution = Long.MIN_VALUE;
        final Map<TrackId, Boolean> availableCache = new LinkedHashMap<TrackId, Boolean>();
    }

    /** 后台复查可播集合的间隔（tick）：约 2 秒一次，主线程每 tick 不做 stat。 */
    private static final long RECHECK_INTERVAL_TICKS = 40L;

    private static final State STATE = new State();

    /** 手动取回的返回值（决策 DQ ③；命令入口只按这个结果给反馈）。 */
    public enum ManualResult {
        /** 目录未就绪或没有这个曲名。 */
        UNKNOWN,
        /** 本设备已经能由缓存或实体库找到这份内容，不重复下载。 */
        ALREADY_PRESENT,
        /** 这个 id 已经在当前活动任务中，不重启。 */
        ACTIVE,
        /** 已进入（或提升为）手动等待队列。 */
        QUEUED
    }

    private FileFetcher() {
    }

    /**
     * 引擎每 tick 调一次（由 {@link SpeakerPlayback} 推进）：构造本 tick 的取回输入并推进调度。
     */
    public static void tick() {
        tick(connected(), PlaybackClock.nowMs());
    }

    /** 可注入连接状态与单调时刻的 tick 实现（单测用固定参数，不依赖 Minecraft / 真实时钟）。 */
    static void tick(boolean connected, long nowMs) {
        STATE.tick++;
        List<String> current = new ArrayList<String>(STATE.CURRENT_REPORTS);
        STATE.CURRENT_REPORTS.clear();
        FetchPlanner.Input input = buildInput(current, nowMs);
        applyActions(STATE.scheduler.tick(STATE.tick, connected, input), null);
    }

    /**
     * {@link SpeakerPlayback} 每 tick 发现当前曲目缺失时上报；只记录事实，不在这里决定是否取回。
     */
    public static void reportCurrent(String track) {
        if (track == null || track.isEmpty()) {
            return;
        }
        STATE.CURRENT_REPORTS.add(track);
    }

    /**
     * 手动取回入口（决策 DQ ③）。不打断正在下载的任务，只进入等待队列并排在所有自动需求之前；
     * 同 id 重复请求合并，清掉该 id 的退避 / 缺席冷却 / 连续失败停手后允许立即再试一次。
     */
    public static ManualResult requestManual(String track) {
        if (track == null || track.isEmpty()) {
            return ManualResult.UNKNOWN;
        }
        TrackId id = ClientCatalog.idOf(track);
        if (id == null) {
            return ManualResult.UNKNOWN;
        }
        if (TrackLibrary.hasPlayable(id)) {
            return ManualResult.ALREADY_PRESENT;
        }
        FetchScheduler.ManualResult result = STATE.scheduler.enqueueManual(id, track);
        return result == FetchScheduler.ManualResult.ACTIVE
            ? ManualResult.ACTIVE : ManualResult.QUEUED;
    }

    /** 这首已经在当前活动任务中了吗；按当前名字解析 id，别名共享同一任务状态。 */
    public static boolean isActive(String track) {
        TrackId id = track == null ? null : ClientCatalog.idOf(track);
        return id != null && STATE.scheduler.isActive(id);
    }

    /** 进度百分比；没有活动任务或不是这个 id 返回 -1，未收到首片返回 0。 */
    public static int progressPercent(String track) {
        if (track == null) {
            return -1;
        }
        TrackId id = ClientCatalog.idOf(track);
        return id == null ? -1 : STATE.scheduler.progressPercent(id);
    }

    /** 服务端刚才说没有这首（过一阵会自动再问）；按当前名字解析 id，别名共享缺席状态。 */
    public static boolean isAbsent(String track) {
        if (track == null) {
            return false;
        }
        TrackId id = ClientCatalog.idOf(track);
        return id != null && STATE.scheduler.isAbsent(id, STATE.tick);
    }

    /**
     * 断开 / 换服时收拾现场：取消活动任务、清等待队列与按 tick 记的冷却，递增缓存代次并撤销
     * 旧令牌；连续失败次数跨会话保留。
     */
    public static void reset() {
        applyActions(STATE.scheduler.reset(), null);
        CacheStore.reset();
        STATE.CURRENT_REPORTS.clear();
        STATE.ANNOUNCED.clear();
        clearAvailabilityCache();
    }

    /** {@code /es reload}：取消活动任务、清全部等待 / 冷却 / 连续失败计数，并作废缓存令牌。 */
    public static void clearState() {
        applyActions(STATE.scheduler.clearState(), null);
        CacheStore.clearState();
        STATE.CURRENT_REPORTS.clear();
        STATE.ANNOUNCED.clear();
        clearAvailabilityCache();
    }

    /**
     * 缓存里的这份文件已判坏（决策 AQ）：取消同 id 的活动任务、清该 id 的失败 / 缺席 / 退避，
     * 放进等待队列重新取回；文件本身由 {@code CacheVerifier} 先删。只撤销这一首（AUD-C2-1）。
     */
    public static void refetch(String track) {
        if (track == null) {
            return;
        }
        TrackId id = ClientCatalog.idOf(track);
        if (id == null) {
            // 目录已无此曲（例如后台哈希完成前目录被替换）：没有 id 可索引，不谎报"重新取回"（AUD-C2-4）
            invalidateAliases(null, track);
            SpeakerPlayback.requestScan();
            Log.info("目录已无此曲「" + track + "」，跳过取回");
            return;
        }
        applyActions(STATE.scheduler.refetch(id, track), null);
        CacheStore.refetch(id);
        STATE.ANNOUNCED.remove(id);
        STATE.availableCache.put(id, Boolean.FALSE);
        // 缓存实体按 id 共享：作废这一首的所有别名，并让引擎立即重扫
        invalidateAliases(id, track);
        SpeakerPlayback.requestScan();
        Log.info("缓存已作废，重新取回曲目「" + track + "」");
    }

    /**
     * 目录被整份替换（{@link ClientCatalog#apply}）时同步手动等待表：已经不在新目录里的曲目
     * 移出队列，仍在的改为新目录里的第一个名字；活动任务不打断（决策 DQ ②）。
     */
    static void onCatalogReplaced() {
        Set<TrackId> known = new LinkedHashSet<TrackId>();
        Map<TrackId, String> names = new LinkedHashMap<TrackId, String>();
        for (TrackEntry entry : ClientCatalog.entries()) {
            known.add(entry.id());
            if (!names.containsKey(entry.id())) {
                names.put(entry.id(), entry.name());
            }
        }
        STATE.scheduler.onCatalogReplaced(known, names);
        STATE.ANNOUNCED.retainAll(known);
        // 目录换了：名字 → id 映射缓存作废（AUD-C2-2）
        STATE.catalogVersion = Integer.MIN_VALUE;
        STATE.catalogIndex = Collections.<String, TrackId>emptyMap();
    }

    /**
     * 收到一片（客户端主线程）。元数据校验、顺序校验、失败 / 缺席判定都在 {@link FetchScheduler}；
     * 通过校验的片交给 {@link CacheStore} 按任务令牌落盘，收尾结果再经主线程回到调度器。
     */
    public static void onChunk(PacketFileChunk message) {
        if (message == null) {
            return;
        }
        byte[] data = message.data();
        List<FetchAction> actions = STATE.scheduler.onChunk(STATE.tick, message.trackId(),
            message.totalBytes(), message.index(), data == null ? 0 : data.length);
        applyActions(actions, data);
    }

    private static FetchPlanner.Input buildInput(List<String> current, long nowMs) {
        List<FetchPlanner.Playlist> playlists = new ArrayList<FetchPlanner.Playlist>();
        for (ClientSpeakerCache.Snapshot snapshot : ClientSpeakerCache.prefetchSnapshots(nowMs)) {
            FetchPlanner.State state;
            if (snapshot.state == PlaybackState.PLAYING) {
                state = FetchPlanner.State.PLAYING;
            } else if (snapshot.state == PlaybackState.PAUSED) {
                state = FetchPlanner.State.PAUSED;
            } else {
                continue;
            }
            if (snapshot.tracks.isEmpty()) {
                continue;
            }
            playlists.add(new FetchPlanner.Playlist(snapshot.tracks, snapshot.current, snapshot.mode,
                state, snapshot.elapsedMs, snapshot.durationMs));
        }

        Map<String, TrackId> catalog = catalogByName();

        Set<TrackId> candidates = new LinkedHashSet<TrackId>();
        addCandidates(candidates, current, catalog);
        for (FetchPlanner.Playlist playlist : playlists) {
            addCandidates(candidates, playlist.tracks(), catalog);
        }
        for (TrackId id : STATE.scheduler.manualIds()) {
            candidates.add(id);
        }
        Set<TrackId> available = new HashSet<TrackId>();
        for (TrackId id : candidates) {
            if (isAvailable(id)) {
                available.add(id);
            }
        }
        if (!candidates.isEmpty() && STATE.tick % RECHECK_INTERVAL_TICKS == 0L) {
            scheduleRecheck(candidates);
        }
        return new FetchPlanner.Input(playlists, current, catalog, available);
    }

    /** 名字 → id 映射按目录版本缓存：版本不变时每 tick 不重建整表（AUD-C2-2）。 */
    private static Map<String, TrackId> catalogByName() {
        int version = ClientCatalog.version();
        if (version != STATE.catalogVersion) {
            Map<String, TrackId> catalog = new LinkedHashMap<String, TrackId>();
            for (TrackEntry entry : ClientCatalog.entries()) {
                catalog.put(entry.name(), entry.id());
            }
            STATE.catalogIndex = catalog;
            STATE.catalogVersion = version;
        }
        return STATE.catalogIndex;
    }

    /**
     * 这个 id 本设备能不能播：按 {@link TrackLibrary#resolution()} 缓存答案，首次遇到才同步
     * stat 一次，之后每 tick 只读内存；后台周期复查会更新缓存（AUD-C2-2）。
     */
    private static boolean isAvailable(TrackId id) {
        long resolution = TrackLibrary.resolution();
        if (resolution != STATE.playableResolution) {
            STATE.playableResolution = resolution;
            STATE.availableCache.clear();
        }
        Boolean known = STATE.availableCache.get(id);
        if (known != null) {
            return known.booleanValue();
        }
        boolean playable = TrackLibrary.hasPlayable(id);
        STATE.availableCache.put(id, Boolean.valueOf(playable));
        return playable;
    }

    /** 后台复查这一批候选的可播性，结果回主线程更新缓存（不阻塞本 tick）。 */
    private static void scheduleRecheck(Set<TrackId> candidates) {
        final long resolution = TrackLibrary.resolution();
        TrackLibrary.recheckPlayableIds(new ArrayList<TrackId>(candidates),
            new TrackLibrary.PlayableIdSink() {
                @Override
                public void accept(TrackId id, boolean playable) {
                    if (resolution == TrackLibrary.resolution()) {
                        STATE.availableCache.put(id, Boolean.valueOf(playable));
                    }
                }
            });
    }

    private static void addCandidates(Set<TrackId> candidates, List<String> names,
                                      Map<String, TrackId> catalog) {
        for (String name : names) {
            TrackId id = catalog.get(name);
            if (id != null) {
                candidates.add(id);
            }
        }
    }

    private static boolean connected() {
        Minecraft minecraft = Minecraft.getMinecraft();
        return minecraft != null && minecraft.player != null && minecraft.getConnection() != null;
    }

    private static void applyActions(List<FetchAction> actions, byte[] chunkData) {
        if (actions == null) {
            return;
        }
        for (FetchAction action : actions) {
            switch (action.type()) {
                case SEND_CHUNK:
                    if (ensureStarted(action)) {
                        STATE.requestSender.send(action.id(), action.index());
                    }
                    break;
                case WRITE_CHUNK:
                    writeChunk(action, chunkData);
                    break;
                case STALL:
                    logStall(action);
                    break;
                case FAIL:
                    CacheStore.discard(action.token(), action.id());
                    logFailure(action);
                    break;
                case ABSENT:
                    CacheStore.discard(action.token(), action.id());
                    logAbsent(action);
                    break;
                case COMPLETE:
                    CacheStore.discard(action.token(), action.id());
                    finishSucceeded(action);
                    break;
                case CANCEL:
                    CacheStore.discard(action.token(), action.id());
                    break;
                default:
                    break;
            }
        }
    }

    /**
     * 任务首次发请求时把该曲目的文件所有权交给任务令牌，并记一次"本设备没有曲目"日志
     * （info 级，每首每会话一次）。
     *
     * @return false 表示任务令牌已被撤销（{@link CacheStore#begin} 返回 -1），本次不应再发请求
     */
    private static boolean ensureStarted(FetchAction action) {
        if (!CacheStore.owns(action.token(), action.id())) {
            if (CacheStore.begin(action.token(), action.id()) < 0L) {
                Log.warn("取回任务令牌已作废，放弃本次请求 id=" + action.id().shortHex());
                return false;
            }
        }
        FetchTask active = STATE.scheduler.activeTask();
        if (active != null && active.token() == action.token() && active.id().equals(action.id())
            && active.requests() == 1 && action.index() == 0) {
            if (STATE.ANNOUNCED.add(action.id())) {
                Log.info("本设备没有曲目「" + action.name() + "」id=" + action.id().shortHex()
                    + "，向服务端请求");
            }
        }
        return true;
    }

    private static void writeChunk(FetchAction action, byte[] data) {
        CacheStore.writeChunk(action.token(), action.id(), action.index(),
            data == null ? new byte[0] : data, action.last(), new CacheStore.Listener() {
                @Override
                public void onResult(CacheStore.Result result) {
                    handleResult(result);
                }
            });
    }

    private static void handleResult(CacheStore.Result result) {
        if (result == null) {
            return;
        }
        List<FetchAction> actions;
        switch (result.type()) {
            case COMPLETED:
                actions = STATE.scheduler.onFinalizeResult(result.token(), result.id(), true, "", STATE.tick);
                break;
            case FINALIZE_FAILED:
                actions = STATE.scheduler.onFinalizeResult(result.token(), result.id(), false,
                    result.reason(), STATE.tick);
                break;
            case WRITE_FAILED:
            default:
                actions = STATE.scheduler.onWriteFailed(result.token(), result.id(), result.reason(), STATE.tick);
                break;
        }
        applyActions(actions, null);
    }

    private static void logStall(FetchAction action) {
        FetchTask active = STATE.scheduler.activeTask();
        long received = active == null ? 0L : active.receivedBytes();
        long total = active == null || active.totalBytes() < 0L ? 0L : active.totalBytes();
        int expected = active == null ? 0 : active.expectedChunkIndex();
        Log.warn("下载挂起「" + action.name() + "」：已收 " + received + "/" + total
            + " 字节，第 " + action.timeouts() + " 次超时，" + secondsUntil(action.untilTick())
            + " 秒后从第 " + expected + " 片续要");
    }

    private static void logFailure(FetchAction action) {
        int fails = action.failures();
        Log.warn("下载曲目失败「" + action.name() + "」：" + action.reason()
            + " fails=" + fails + " retry_in=" + secondsUntil(action.untilTick()) + "s");
        if (RetryBackoff.exhausted(fails)) {
            Log.warn("下载已停止自动重试「" + action.name() + "」：连续失败 " + fails
                + " 次；排除原因（服务端 store/ 里的文件、网络丢片）后 /es reload");
        }
    }

    private static void logAbsent(FetchAction action) {
        int fails = STATE.scheduler.failures(action.id());
        Log.warn("下载曲目失败「" + action.name() + "」：服务端也没有这首（" + action.name()
            + "） fails=" + fails + " retry_in=" + secondsUntil(action.untilTick()) + "s");
    }

    private static long secondsUntil(long untilTick) {
        long remaining = untilTick - STATE.tick;
        return remaining <= 0L ? 0L : remaining / 20L;
    }

    /**
     * 作废同一内容 id 的**所有曲目名**：文件按 id 共享，缓存落地或判坏删文件后，任何别名
     * 名下算过的时长 / 峰值 / 失败标记都基于旧文件。只清一个名字会让另一个别名继续用旧摘要。
     */
    private static void invalidateAliases(TrackId id, String fallbackName) {
        Set<String> names = new LinkedHashSet<String>();
        if (fallbackName != null && !fallbackName.isEmpty()) {
            names.add(fallbackName);
        }
        if (id != null) {
            for (TrackEntry entry : ClientCatalog.entries()) {
                if (id.equals(entry.id())) {
                    names.add(entry.name());
                }
            }
        }
        for (String name : names) {
            TrackAnalysisCache.invalidate(name);
        }
    }

    private static void finishSucceeded(FetchAction action) {
        // 刚落地的是新文件：可播缓存立即标成可用，避免下一 tick 按旧答案重复请求
        STATE.availableCache.put(action.id(), Boolean.TRUE);
        // 只作废这一首（含所有别名）：刚落地的是新文件，别的曲目没有变化（整表清空会让在播曲目全部重解码）
        invalidateAliases(action.id(), action.name());
        SpeakerPlayback.requestScan();
        Log.info("曲目已从服务端取回：id=" + action.id().shortHex()
            + " name=" + action.name()
            + " bytes=" + action.totalBytes());
    }

    /** 单测注入分片请求记录器；传 null 恢复默认网络发送。 */
    static void setRequestSenderForTest(RequestSender sender) {
        STATE.requestSender = sender == null ? DEFAULT_REQUEST_SENDER : sender;
    }

    /** 单测清理：重建调度状态机、清上报 / 日志去重与发送口子，并清空缓存所有权状态。 */
    static void clearForTest() {
        STATE.scheduler = new FetchScheduler();
        STATE.tick = 0L;
        STATE.CURRENT_REPORTS.clear();
        STATE.ANNOUNCED.clear();
        STATE.requestSender = DEFAULT_REQUEST_SENDER;
        clearAvailabilityCache();
        CacheStore.clearForTest();
    }

    /** 作废名字表与可播集合缓存（reset / clearState / 单测清理）。 */
    private static void clearAvailabilityCache() {
        STATE.catalogVersion = Integer.MIN_VALUE;
        STATE.catalogIndex = Collections.<String, TrackId>emptyMap();
        STATE.playableResolution = Long.MIN_VALUE;
        STATE.availableCache.clear();
    }
}
