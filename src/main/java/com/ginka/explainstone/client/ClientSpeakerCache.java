package com.ginka.explainstone.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.ginka.explainstone.logic.TrackListAssembly;
import com.ginka.explainstone.logic.TrackListLimits;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketSpeakerAction;
import com.ginka.explainstone.net.PacketSpeakerList;
import com.ginka.explainstone.net.PacketSpeakerState;
import com.ginka.explainstone.playback.PlaybackClock;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.playback.SnapshotClock;
import com.ginka.explainstone.speaker.PlayMode;

import com.ginka.explainstone.tile.SpeakerTileEntity;

import net.minecraft.client.Minecraft;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

/**
 * 客户端保存的**服务端状态快照**（由 {@link PacketSpeakerState} 推送，不经过方块实体的 NBT 同步）。
 *
 * <p>为什么另起一份：方块实体那条同步链路在某些时序下会把整份状态重置（服务端刚说
 * 列表 73 首，一秒后两端都变成 0 首"），不能当唯一依据。播放是否出声、播哪首、播到哪，
 * 这些**必须可信**，所以由服务端主动推一份到我们自己的缓存里。
 *
 * <p><b>名单单独拉</b>：快照只带 {@code listVersion} + 条数，名单由
 * {@link PacketSpeakerList} 分批送来。版本对不上时这里发一条 {@code REQUEST_LIST}，
 * 同一版本在 {@link #LIST_RETRY_MS} 内不重复请求。
 *
 * <p>时间语义：快照里带的是"服务端发包那一刻的已播毫秒"。客户端拿到后以本设备时钟继续累加
 * （{@link #elapsedMs}），**不拿本设备时间去减服务端的锚点**（踩坑 37）。累加从**锚点**起算，
 * 不是从收到那一刻起算：起播前的准备期曲目还没出声，算进去就等于每首歌开头被吞掉一段
 * （见 {@link SnapshotClock}）。
 *
 * <p>包还带"发包瞬间的服务端世界时间"（{@code serverTick}）。它与"收到时的本设备 tick"
 * 的差就是**这一包在路上花了多久**，起播时把这一段补上——否则客户端总比服务端晚出发，
 * 曲末永远是服务端先到（实测的"没播完就切"）。补偿**限幅 0..20 tick**：两端世界时间可能差
 * 几百 tick（"晚加入 908 tick"），无限制相减会让进度一次跳几十秒；只采信像正常网络延迟的那一段。
 * 这个差值只在收到快照那一刻算一次并换算成毫秒存入 {@code packetAgeMs}；之后本设备经过了多久
 * 只认单调毫秒（{@link PlaybackClock}），不再读世界 tick。
 */
public final class ClientSpeakerCache {

    /** 一条快照。 */
    public static final class Snapshot {
        public final PlaybackState state;
        public final boolean playing;
        public final long elapsedMs;
        public final long durationMs;
        /** 当前曲目在 {@link #tracks} 里的序号（已按本地这份名单夹过，给界面与引擎直接用）。 */
        public final int current;
        /**
         * 服务端给的**原始**序号，不夹。
         *
         * <p>为什么要留原文：快照先于名单到达是常态（进世界 / 换维度时先收状态、再按版本号拉名单），
         * 那一刻本地名单是空的，若把 {@code current} 夹成 0 并就此存下，名单到齐后
         * {@link #withTracks} 用这个 0 重算，就永远得到第 1 首——表现是"进服听到的不是大家在听的那首"，
         * 而且 5 秒对账只校位置、不校曲目，纠正不了。
         */
        private final int rawCurrent;
        /** 音量 / 可听范围 / 播放模式也以快照为准：多人下各端的 TE 副本可能不同步。 */
        public final int volume;
        public final int audibleRange;
        public final PlayMode mode;
        public final List<String> tracks;
        /** 最后一个操作者（玩家名）；空串 = 不知道。**只用于显示**。 */
        public final String operator;
        /** 收到时的本设备单调毫秒（{@link PlaybackClock#nowMs()}），用来累加经过时间。 */
        private final long receivedAtMonoMs;
        /** 这一包在路上的时间（毫秒），接收时按世界 tick 差限幅 0..{@link #MAX_PACKET_AGE_TICKS} 后算一次。 */
        private final long packetAgeMs;
        /**
         * 这一轮起播的准备期（毫秒）：锚点比发包时刻晚多久；0 = 发的时候就已经在播（决策 BI ②）。
         *
         * <p>准备期**不算已播**：那段时间曲目还没出声。进度要等过了锚点才开始走，
         * 详见 {@link SnapshotClock}。
         */
        private final long startDelayMs;
        Snapshot(PlaybackState state, boolean playing, long elapsedMs, long durationMs, int current,
                 int volume, int audibleRange, PlayMode mode, List<String> tracks,
                 long receivedAtMonoMs, long receivedAtTick, long serverTick, long anchorTick,
                 String operator) {
            this.state = state;
            this.playing = playing;
            this.elapsedMs = elapsedMs;
            this.durationMs = durationMs;
            this.volume = volume;
            this.audibleRange = audibleRange;
            this.mode = mode == null ? PlayMode.SEQUENCE : mode;
            List<String> safe = tracks == null ? Collections.<String>emptyList() : tracks;
            this.rawCurrent = Math.max(0, current);
            this.current = clampCurrent(rawCurrent, safe.size());
            // **拷一份**，不是引用：名单缓存里那张表在重拉 / 换版本时会先清空再逐批填回来，
            // 直接引用的话，界面与引擎会看到"名单突然空了"（状态行显示「正在播放：—」），
            // 引擎还会当成"没有可播曲目"把声源拆掉——听感就是卡一下再恢复。
            this.tracks = Collections.unmodifiableList(new ArrayList<String>(safe));
            this.operator = operator == null ? "" : operator;
            this.receivedAtMonoMs = receivedAtMonoMs;
            long age = serverTick > 0L ? receivedAtTick - serverTick : 0L;
            long clampedTicks = Math.max(0L, Math.min(MAX_PACKET_AGE_TICKS, age));
            this.packetAgeMs = clampedTicks * 50L;
            this.startDelayMs = SnapshotClock.startDelayMs(anchorTick, serverTick,
                MAX_START_DELAY_TICKS);
        }

        /**
         * 现在播到哪（毫秒）：播放态在本设备时钟上继续走，其余状态冻结。
         *
         * <p>起播准备期（锚点在未来）那一段**不算已播**：曲目还没出声。少了这层扣除，
         * 每首歌的起播点都会凭空多出准备期那么长，开头就被吞掉一段。
         */
        public long elapsedMs(long nowMs) {
            if (state != PlaybackState.PLAYING) {
                return elapsedMs;
            }
            long sinceSend = SnapshotClock.sinceSendMs(nowMs, receivedAtMonoMs, packetAgeMs);
            long value = SnapshotClock.elapsedMs(elapsedMs, sinceSend, startDelayMs);
            return durationMs > 0L ? Math.min(value, durationMs) : value;
        }

        /**
         * 还要等多久才该出声（毫秒）；0 = 现在就能建源。
         *
         * <p>服务端起播会留 1.7 秒准备时间（决策 BI ②）。各客户端解码/填缓冲的快慢不同，
         * 谁先建好谁就先出声——所以统一按锚点排队，而不是"收到快照就播"。
         */
        public long msUntilStart(long nowMs) {
            if (startDelayMs <= 0L) {
                return 0L;
            }
            long sinceSend = SnapshotClock.sinceSendMs(nowMs, receivedAtMonoMs, packetAgeMs);
            return SnapshotClock.untilStartMs(startDelayMs, sinceSend);
        }

        /**
         * 这份快照是多久以前收到的（毫秒，单调时钟）。
         *
         * <p>界面打开时用它决定"要不要再问一次"：2 秒内的快照足够新，进度本来就是本机时钟
         * 累加出来的，再问一次只是多一次往返。时钟倒退按 0，极大差值饱和。
         */
        public long ageMs(long nowMs) {
            if (nowMs <= receivedAtMonoMs) {
                return 0L;
            }
            long age = nowMs - receivedAtMonoMs;
            return age < 0L ? Long.MAX_VALUE : age;
        }

        /** 服务端正在播的那首；列表为空返回 null。 */
        public String currentTrack() {
            return tracks.isEmpty() ? null : tracks.get(current);
        }

        /**
         * 名单后到时用它换掉列表，**其余字段（尤其是收到时刻）原样保留**。
         *
         * <p>不能重新走一遍构造函数：那会把 {@code receivedAtMonoMs} 刷成"现在"，
         * 于是已经走过的时间被抹掉、进度会往回跳一下。
         */
        Snapshot withTracks(List<String> names) {
            return new Snapshot(this, names);
        }

        /** 拷贝构造：只换列表与夹过的 current，时间字段逐项保留。 */
        private Snapshot(Snapshot base, List<String> names) {
            List<String> safe = names == null ? Collections.<String>emptyList() : names;
            this.state = base.state;
            this.playing = base.playing;
            this.elapsedMs = base.elapsedMs;
            this.durationMs = base.durationMs;
            this.volume = base.volume;
            this.audibleRange = base.audibleRange;
            this.mode = base.mode;
            this.tracks = Collections.unmodifiableList(new ArrayList<String>(safe));
            this.rawCurrent = base.rawCurrent;
            this.current = clampCurrent(rawCurrent, safe.size());
            this.operator = base.operator;
            this.receivedAtMonoMs = base.receivedAtMonoMs;
            this.packetAgeMs = base.packetAgeMs;
            this.startDelayMs = base.startDelayMs;
        }

        /** 把原始下标夹进这份名单；空表返回 0（调用方据此显示"—"）。 */
        private static int clampCurrent(int raw, int size) {
            return size <= 0 ? 0 : Math.min(Math.max(0, raw), size - 1);
        }
    }

    /** 一个方块的名单缓存：版本 + 已收到的部分。 */
    private static final class TrackList {
        int version;
        /** 服务端说一共有几首；-1 = 还没收到任何一批（此时不算"完整"，也就不会挡住请求）。 */
        int total = -1;
        /** 正在拼的这一份（换版本 / 丢批时会整份清掉重来）。 */
        final List<String> names = new ArrayList<String>();
        /**
         * 最近一份**拼完整**的名单（这一版或上一版）。
         *
         * <p>为什么要留一份：一份名单是分批到的，重拉与换版本都会把 {@link #names} 先清空。
         * 清空的这一小段里若把 {@link #names} 当名单用，界面会显示「正在播放：—」，
         * 引擎拿不到曲目名就会把声源拆掉——等名单拼回来再重建，听感是"卡一下"。
         */
        List<String> lastComplete = Collections.<String>emptyList();
        /** 服务端快照里最新看到的版本（想拉到这一版；0 = 还没有人说要）。 */
        int wantedVersion;
        /** 上次请求时刻（单调毫秒）；{@link Long#MIN_VALUE} = 还没请求过。 */
        long requestedAtMs = Long.MIN_VALUE;
        /** 最近一次收到状态快照 / 名单批次或发起请求的单调毫秒时刻，仅用于超限时淘汰最旧条目。 */
        long lastTouchedMs;

        boolean complete() {
            return total >= 0 && names.size() >= total;
        }

        /** 现在能拿来当"名单"用的那一份：拼完了就是新的，否则沿用上一份拼完整的。 */
        List<String> usable() {
            return complete() ? names : lastComplete;
        }
    }

    /**
     * 同一个方块两次 {@code REQUEST_LIST} 的最小间隔（毫秒）：丢包 / 畸形批次之后靠它重试，
     * 又保证**版本连续变化时也不会每个版本各发一条**——正常改一次名单 2 秒内就能拉到，
     * 有人狂改时这里最多每 2 秒问一次最新的那一版（由 {@link #tick()} 补发）。
     */
    static final long LIST_REQUEST_INTERVAL_MS = 2000L;

    /** 发一条名单请求的出口；单测可以换成记录器（不经过 {@code ModNetwork}）。 */
    interface RequestSender {
        void sendRequest(BlockPos pos);
    }

    /** 生产环境的出口：往服务端发 {@code REQUEST_LIST}。 */
    static RequestSender SENDER = new RequestSender() {
        @Override
        public void sendRequest(BlockPos pos) {
            ModNetwork.sendToServer(PacketSpeakerAction.requestList(pos));
        }
    };

    /** 上限：一个存档玩久了会路过大几百个方块，不封顶就是慢性泄漏（每条几百字节，但只增不减）。 */
    static final int MAX_ENTRIES = 512;
    /** 包年龄补偿的上限（tick）：1 秒。超过就当"两端时钟不同步"，不采信。 */
    private static final long MAX_PACKET_AGE_TICKS = 20L;
    /**
     * 起播延迟的上限（tick）：3 秒。超过就当坏包/时钟错乱，按"立刻起播"处理。
     *
     * <p>实际准备期是 34 tick（1.7 秒，见 {@code PlaybackTimeline.START_DELAY_TICKS}），
     * 这里留到 60 是为了容忍"锚点刚设好、快照晚发了一两 tick"这类抖动——上限卡得太紧，
     * 稍微晚一点的包会被判成"没有准备期"，那台机器就会提前出声。
     */
    private static final long MAX_START_DELAY_TICKS = 60L;
    /** 超过这个时间的条目视为"不会再看的"，优先淘汰。 */
    private static final long STALE_MS = 5L * 60L * 1000L;

    private static final Map<BlockPos, Snapshot> CACHE = new ConcurrentHashMap<BlockPos, Snapshot>();
    /** 每个方块的名单缓存（按 {@code listVersion} 拼装）。与快照分开淘汰：名单大、但复用率高。 */
    private static final Map<BlockPos, TrackList> LISTS = new ConcurrentHashMap<BlockPos, TrackList>();

    private ClientSpeakerCache() {
    }

    /**
     * 由**客户端主线程**调用（各 {@code Packet*Handler} 都先 {@code addScheduledTask}）。
     *
     * <p>这里读 {@code world.getTotalWorldTime()} 就是因为已经在主线程——早前注释写"网络线程调用、
     * 不碰世界"，与 {@code PacketSpeakerState.Handler} 的实现正好相反。map 用
     * {@code ConcurrentHashMap} 不是为跨线程写，而是为：主线程每帧读、tick 里淘汰，不想到处加锁。
     */
    public static void accept(PacketSpeakerState message) {
        BlockPos key = message.pos().toImmutable();
        // 本包的世界 tick 只在这里读一次：算包年龄限幅（0..20 tick → 毫秒）用
        long receivedAtTick = Minecraft.getMinecraft().world == null
            ? 0L
            : Minecraft.getMinecraft().world.getTotalWorldTime();
        long receivedAtMonoMs = PlaybackClock.nowMs();
        CACHE.put(key, new Snapshot(message.state(), message.isPlaying(),
            message.elapsedMs(), message.durationMs(), message.currentIndex(),
            message.volume(), message.audibleRange(), PlayMode.byOrdinal(message.mode()),
            namesFor(key), receivedAtMonoMs, receivedAtTick, message.serverTick(),
            message.anchorTick(), message.operator()));
        requestListIfStale(key, message.listVersion(), receivedAtMonoMs);
        evictIfNeeded(receivedAtMonoMs);
    }

    /**
     * 接收到一批名单（{@link PacketSpeakerList}）。
     *
     * <p>拼接规则：{@code offset} 必须正好接在已收到的尾部。对不上（丢批 / 版本换了 / 乱序）
     * 就把这份作废、清空重来，并立刻重拉一次——否则会一直停在"半个名单"。
     */
    public static void acceptList(PacketSpeakerList message) {
        if (message == null || message.pos() == null || message.malformed() != null) {
            return;
        }
        BlockPos key = message.pos().toImmutable();
        if (!CACHE.containsKey(key)) {
            // 必须先有状态快照才能为这个坐标建名单：否则恶意服务端可按任意坐标灌入 LISTS（G9-I2）
            return;
        }
        int total = message.total();
        if (total < 0 || total > TrackListLimits.MAX_TRACKS) {
            return;
        }
        long nowMs = PlaybackClock.nowMs();
        TrackList list = LISTS.get(key);
        if (list == null || list.version != message.version()) {
            // 换版本时把上一份"能用的名单"带过来：新版本正在分批到达，这期间对外仍是旧名字。
            // 不带的话，这一小段里快照就没有名单——界面「正在播放：—」，引擎也会拆源。
            List<String> previous = list == null ? Collections.<String>emptyList() : list.usable();
            list = new TrackList();
            list.version = message.version();
            list.total = total;
            list.lastComplete = previous;
            list.lastTouchedMs = nowMs;
            LISTS.put(key, list);
            evictListsIfNeeded(key);
        }
        list.lastTouchedMs = nowMs;
        // 拼装规则在 TrackListAssembly（纯逻辑 + 单测）：offset 必须接在尾部，否则整份作废
        TrackListAssembly.Result result =
            TrackListAssembly.accept(total, message.offset(), message.names(), list.names);
        if (!result.accepted()) {
            // 拼接不上 / 超限：整份作废，从头再要。留半个名单比没有更难查
            list.names.clear();
            list.total = total;
            list.wantedVersion = list.version;
            list.requestedAtMs = Long.MIN_VALUE;
            requestListIfStale(key, list.version, nowMs);
            return;
        }
        list.names.clear();
        list.names.addAll(result.names());
        if (result.complete()) {
            // 拼完整了才成为"可以对外用的那一份"：半份名单会把 current 夹到错误的序号上，
            // 于是界面显示错名字、引擎以为换歌而重建声源
            list.lastComplete = Collections.unmodifiableList(new ArrayList<String>(list.names));
            list.wantedVersion = message.version();
            Snapshot current = CACHE.get(key);
            if (current != null) {
                CACHE.put(key, current.withTracks(list.lastComplete));
            }
        }
    }

    /**
     * 手上这份名单能不能用。
     *
     * <p>**只给拼完整的那一份**：版本对不上、或者这一版还在分批到达时，沿用上一份拼完整的——
     * 半份名单比没有更糟：{@code current} 会被夹进半份表里，播第 3 首却被算成第 1 首，
     * 引擎据此判"换歌"、重建声源，听感就是每拉一次名单卡一下。
     *
     * <p>一份都没有（刚进服）时返回空表，界面显示"还没收到方块的状态"，引擎不进声源——
     * 这正是"等第一份名单"的正常状态。
     */
    private static List<String> namesFor(BlockPos pos) {
        TrackList list = LISTS.get(pos);
        return list == null ? Collections.<String>emptyList() : list.usable();
    }

    /**
     * 收到快照：版本对不上就记下"想拉到这一版"，并按间隔节流发 {@code REQUEST_LIST}。
     * 同一版本 2 秒内不重复发；版本连续变化也只会在间隔到点后要最新的一版（见 {@link #tick()}）。
     */
    static void requestListIfStale(BlockPos pos, int version) {
        requestListIfStale(pos, version, PlaybackClock.nowMs());
    }

    /** 同上，但由调用方给出现在时刻（毫秒），单测可喂假时钟。 */
    static void requestListIfStale(BlockPos pos, int version, long nowMs) {
        if (version <= 0) {
            return;
        }
        TrackList list = LISTS.get(pos);
        if (list == null) {
            list = new TrackList();
            list.lastTouchedMs = nowMs;
            LISTS.put(pos, list);
            evictListsIfNeeded(pos);
        }
        list.wantedVersion = version;
        list.lastTouchedMs = nowMs;
        maybeRequestList(pos, list, nowMs);
    }

    /**
     * 每个客户端 tick 调一次：对"想要的版本还没拼完整、且距上次请求已满间隔"的方块补发一次请求。
     * 没有这一拍，节流期间到的最后一个版本可能不再有快照来触发请求，名单就会一直缺着。
     */
    public static void tick() {
        tick(PlaybackClock.nowMs());
    }

    /** 同上，单测可喂假时钟。 */
    static void tick(long nowMs) {
        for (Map.Entry<BlockPos, TrackList> entry : LISTS.entrySet()) {
            TrackList list = entry.getValue();
            if (list != null) {
                maybeRequestList(entry.getKey(), list, nowMs);
            }
        }
    }

    private static void maybeRequestList(BlockPos pos, TrackList list, long nowMs) {
        int wanted = list.wantedVersion;
        if (wanted <= 0) {
            return;
        }
        if (list.version == wanted && list.complete()) {
            return;
        }
        if (list.requestedAtMs != Long.MIN_VALUE
            && nowMs - list.requestedAtMs < LIST_REQUEST_INTERVAL_MS) {
            // 节流窗口内：不发新请求；想要的版本已记在 wantedVersion，等 tick 到点后拉最新
            return;
        }
        list.requestedAtMs = nowMs;
        LISTS.put(pos, list);
        SENDER.sendRequest(pos);
    }

    public static Snapshot get(BlockPos pos) {
        return pos == null ? null : CACHE.get(pos.toImmutable());
    }

    /**
     * 丢掉这一块的快照（Esc 恢复时用）：旧位置的快照不可信，必须等一份新的回来。
     *
     * <p>只删条目、不发请求——请求由 {@code SpeakerPlayback} 统一发，避免两处各发一次。
     */
    public static void invalidate(BlockPos pos) {
        if (pos != null) {
            CACHE.remove(pos.toImmutable());
        }
    }

    /**
     * 丢掉"这个坐标上已经不是讲解石"的快照。
     *
     * <p>为什么必须有：快照是按坐标存的，打掉方块后那份记录不会自己消失。原地再放一块新的，
     * 新方块是空的，但客户端还在拿旧快照显示"上一块的曲目和进度"，进度还照走（因为快照是 PLAYING）。
     * 表现就是「状态没清零、没声音、没粒子」。
     */
    public static void forgetMissing(World world) {
        if (world == null) {
            return;
        }
        for (BlockPos pos : CACHE.keySet()) {
            if (!world.isBlockLoaded(pos)) {
                continue;
            }
            TileEntity raw = world.getTileEntity(pos);
            if (!(raw instanceof SpeakerTileEntity)) {
                CACHE.remove(pos);
                LISTS.remove(pos);
            }
        }
        // 只遍历 CACHE 会漏掉没有快照的名单孤儿（坐标任意 / 快照已淘汰），这里一并清掉
        pruneOrphanLists();
    }

    public static void clear() {
        CACHE.clear();
        LISTS.clear();
    }

    /**
     * 取回预取可用的快照（决策 DQ：只认未过期、{@code PLAYING} / {@code PAUSED} 且名单非空）。
     *
     * <p>过期口径沿用 {@link #STALE_MS}；{@code STOPPED}、名单为空或未到的快照不产生自动需求。
     * 返回只读快照引用，供客户端主线程每 tick 生成 {@code FetchPlanner.Playlist}。
     */
    static List<Snapshot> prefetchSnapshots(long nowMs) {
        List<Snapshot> result = new ArrayList<Snapshot>();
        for (Snapshot snapshot : CACHE.values()) {
            if (snapshot == null || snapshot.tracks.isEmpty()) {
                continue;
            }
            if (snapshot.state != PlaybackState.PLAYING && snapshot.state != PlaybackState.PAUSED) {
                continue;
            }
            if (snapshot.ageMs(nowMs) >= STALE_MS) {
                continue;
            }
            result.add(snapshot);
        }
        return result;
    }

    /** 清掉没有对应状态快照的名单条目（{@code forgetMissing} 与快照淘汰后调用）。 */
    static void pruneOrphanLists() {
        for (BlockPos pos : LISTS.keySet()) {
            if (!CACHE.containsKey(pos)) {
                LISTS.remove(pos);
            }
        }
    }

    /**
     * 名单表按坐标上限（{@link #MAX_ENTRIES}）淘汰：先清没有快照的孤儿，再按最近活动时间丢最旧的。
     * 传入的 {@code keepKey} 是本次刚写入的坐标，不参与淘汰。
     */
    private static void evictListsIfNeeded(BlockPos keepKey) {
        if (LISTS.size() <= MAX_ENTRIES) {
            return;
        }
        for (Iterator<Map.Entry<BlockPos, TrackList>> iterator = LISTS.entrySet().iterator();
             iterator.hasNext();) {
            if (LISTS.size() <= MAX_ENTRIES) {
                return;
            }
            Map.Entry<BlockPos, TrackList> entry = iterator.next();
            if (keepKey != null && keepKey.equals(entry.getKey())) {
                continue;
            }
            if (!CACHE.containsKey(entry.getKey())) {
                iterator.remove();
            }
        }
        while (LISTS.size() > MAX_ENTRIES) {
            BlockPos oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<BlockPos, TrackList> entry : LISTS.entrySet()) {
                if (keepKey != null && keepKey.equals(entry.getKey())) {
                    continue;
                }
                TrackList list = entry.getValue();
                if (list != null && list.lastTouchedMs < oldestAt) {
                    oldestAt = list.lastTouchedMs;
                    oldest = entry.getKey();
                }
            }
            if (oldest == null) {
                return;
            }
            LISTS.remove(oldest);
        }
    }

    /**
     * 只在超限时动手，不每包都扫。
     *
     * <p>先按"收到时间"清掉 5 分钟没再更新过的；如果还是超限，就整表清空——
     * 快照随时会被下一次 `sync()` 重新推来，清空的代价只是短暂回到"没有快照"，
     * 比无界增长好得多。名单表 {@link #LISTS} 同样受坐标上限约束：快照被淘汰或缺失时一并清孤儿。
     */
    private static void evictIfNeeded(long nowMs) {
        boolean prunedCache = false;
        if (CACHE.size() > MAX_ENTRIES) {
            long cutoff = nowMs - STALE_MS;
            Iterator<Map.Entry<BlockPos, Snapshot>> iterator = CACHE.entrySet().iterator();
            while (iterator.hasNext()) {
                if (iterator.next().getValue().receivedAtMonoMs < cutoff) {
                    iterator.remove();
                    prunedCache = true;
                }
            }
            if (CACHE.size() > MAX_ENTRIES) {
                CACHE.clear();
                LISTS.clear();
                return;
            }
        }
        if (prunedCache || LISTS.size() > MAX_ENTRIES) {
            pruneOrphanLists();
            evictListsIfNeeded(null);
        }
    }
}
