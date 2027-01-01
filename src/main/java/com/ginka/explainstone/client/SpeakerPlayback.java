package com.ginka.explainstone.client;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.TrackAnalysis;
import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.block.SpeakerBlock;
import com.ginka.explainstone.client.gui.GuiText;
import com.ginka.explainstone.logic.GainBudget;
import com.ginka.explainstone.logic.GainMixer;
import com.ginka.explainstone.logic.InteractionRadius;
import com.ginka.explainstone.logic.LocalPlayability;
import com.ginka.explainstone.logic.OpenFailureNotice;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketSpeakerAction;
import com.ginka.explainstone.net.PacketSyncRequest;
import com.ginka.explainstone.net.PacketSyncState;
import com.ginka.explainstone.playback.PlaybackClock;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.playback.SeekPlan;
import com.ginka.explainstone.speaker.PlayMode;
import com.ginka.explainstone.tile.SpeakerTileEntity;
import com.ginka.explainstone.util.Log;

import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiIngameMenu;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumParticleTypes;
import net.minecraft.util.SoundCategory;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.math.BlockPos;

/**
 * 客户端播放调度：扫描方块 → 按曲目分组 → 增益预算 → 驱动音频层。
 *
 * <p><b>它不认识 OpenAL</b>。出声这件事全交给 {@link AudioBackend} /
 * {@link AudioTrack}：缓冲区几个、怎么算播到第几毫秒、暂停用哪种手段，这里一概不知道。
 * 反过来，音频层也不认识方块、网络与界面——**两边只通过接口说话**，这样换后端（或者以后再写
 * 一遍播放层）不需要动这个类一行。
 *
 * <p>职责范围（都在这一层，都不该下沉到音频层）：
 * <ul>
 *   <li>哪些方块在响、扫多大半径（{@link #scan}）；</li>
 *   <li>曲目从哪来——**只认服务端快照**（D.21 / D.28）；客户端方块实体没有曲目名单
 *       （{@code getUpdateTag} 去掉 Tracks），无快照时等快照并节流重发 REQUEST_STATE（AUD-G-3）；</li>
 *   <li>多块叠加的增益预算（{@link GainBudget}）与距离衰减；</li>
 *   <li>Esc 挂起与恢复（决策 AC）、5 秒对账（决策 W）、曲末自愈（决策 N）；</li>
 *   <li>与网络、界面、粒子的所有往来。</li>
 * </ul>
 *
 * <p><b>增益</b>（决策 Z）：
 * <pre>
 *   Aᵢ      = (volᵢ/100)² · clamp(1 − dᵢ/Rᵢ, 0, 1)
 *   Pᵢ      = Aᵢ²（一块算一份，同曲多块各算各的）
 *   gᵢ      = GainBudget(√Pᵢ · RECORDS音量, 各曲峰值)
 * </pre>
 * 方块音量走平方曲线（等响度近似）；距离衰减线性；多块叠加由 {@link GainBudget} 按素材峰值压。
 *
 * <p><b>一块一路流</b>：每块各开一个 {@link AudioTrack}，进度与方位都按自己的方块算。同曲的两块
 * 若共享一路流，任一方的对账都会把另一方的位置一起拽走，表现是"进度反复跳变"。响度仍由
 * {@link GainBudget} 跨组归一（它把各组的功率加起来算总增益）。
 *
 * <p><b>晚到 / 走近 / 重连</b>：建源时直接 seek 到快照给出的已播毫秒
 * （按单调时钟累加并扣掉起播准备期），所以从正确的位置出声，而不是曲首。
 *
 * <p>线程：全部在客户端主线程调用（{@link #tick()} 挂在客户端 tick 事件上）。
 */
public final class SpeakerPlayback {

    /** 扫描周期（tick）。操作后立即重扫（{@link #requestScan()}），最长等待 5 tick。 */
    private static final int SCAN_INTERVAL = 5;
    /** 扫描半径：不小于可听范围上限（48）。 */
    private static final double SCAN_RADIUS = InteractionRadius.DATA_BLOCKS;
    /**
     * 预留余量。A1 时代是 0.6（引擎把增益钳在 1.0）；自建源的兜底上限是 8 倍，
     * 且 {@link GainBudget} 已按素材峰值归一，所以这里回到 1.0，不再白白压低 4dB。
     */
    private static final float HEADROOM = 1.0F;
    /** 空组诊断的最小间隔（毫秒）。 */
    private static final long DIAG_INTERVAL_MS = 2000L;
    /** 打开失败提示的扫描间隔（毫秒）：AUD-C2-3，避免每个失败组每 tick 做 2 次文件 stat。 */
    private static final long OPEN_FAILURE_NOTICE_INTERVAL_MS = 1000L;


    /**
    /** 等快照的上限（毫秒）：3 秒，正常几十毫秒就回来。 */
    private static final long RESUME_TIMEOUT_MS = 3000L;
    /** 对账周期（毫秒）：5 秒（决策 W）。 */
    private static final long SYNC_INTERVAL_MS = 5000L;
    /** 包年龄补偿上限（毫秒），与状态快照同一口径（1 秒）。 */
    private static final long SYNC_MAX_AGE_MS = 1000L;
    /** 状态请求节流间隔（毫秒）。 */
    private static final long STATE_REQUEST_INTERVAL_MS = 2000L;
    /** 等快照到期后写回的哨兵：不再 arm，直接按超时处理。 */
    private static final long WAIT_EXPIRED = Long.MIN_VALUE;

    /**
     * 播放引擎会话状态：音频后端、扫描节流、在播组与按坐标记的等待 / 对账 / 请求节流表；
     * 断线 / 换服从 {@link #stopAll()} 清理，换世界 / 换维度由
     * {@link #resetSyncStateIfWorldChanged(WorldClient)} 清按坐标表。
     */
    private static final class State {
        /** 音频后端。由 {@link #install} 注入，之后只读。 */
        AudioBackend backend;

        int scanCooldown;
        final List<BlockPos> SPEAKERS = new ArrayList<BlockPos>();
        /** 在播方块 → 它自己那一路流。**一块一个组**：进度、位置、对账都按方块各走各的。 */
        final Map<BlockPos, SourceGroup> GROUPS = new LinkedHashMap<BlockPos, SourceGroup>();
        boolean escSuspended;
        /** 进入暂停菜单那一刻的单调毫秒；多人恢复时用来补上服务端在菜单期间继续走过的时长。 */
        long escSuspendedAtMs;
        /**
         * 没有快照时"等快照"的截止时刻（单调毫秒）：pos → 截止时刻。
         *
         * <p>刚进服 / 刚走进可听范围还没有快照：先不出声等快照，宁可晚一点出声也不从 0 错位起播；
         * 超过 {@link #RESUME_TIMEOUT_MS} 还没等到才退回旧行为（从 0 起播），免得服务端不回包时永久静音。
         */
        final Map<BlockPos, Long> RESUME_PENDING = new HashMap<BlockPos, Long>();
        /** 每个方块最后一次对账请求的序号：只认自己最后发出的那个。 */
        final Map<BlockPos, Integer> SYNC_SEQ = new HashMap<BlockPos, Integer>();
        /**
         * 每个方块下一次该发对账的单调毫秒时刻（{@link Long#MIN_VALUE} = 下一 tick 立刻发）。
         *
         * <p>换存档 / 换维度时与其它按坐标记的状态一起作废，见 {@link #resetSyncStateIfWorldChanged(WorldClient)}。
         */
        final Map<BlockPos, Long> SYNC_NEXT_AT = new HashMap<BlockPos, Long>();
        /** 最近一次对账请求发出时的本设备单调毫秒：回包年龄只用本设备往返估，不再拿两端时钟相减。 */
        final Map<BlockPos, Long> SYNC_SENT_AT = new HashMap<BlockPos, Long>();
        /** 上一 tick 见到的客户端世界。用弱引用：维度切换会换实例，又不会把旧世界拖住不放。 */
        WeakReference<WorldClient> lastSyncWorld = new WeakReference<WorldClient>(null);
        long lastEmptyDiagMs = Long.MIN_VALUE;
        /** 上次扫描打开失败提示的时刻（{@link #OPEN_FAILURE_NOTICE_INTERVAL_MS} 节流）。 */
        long lastOpenFailureScanMs = Long.MIN_VALUE;
        /** 每块方块的"上次请求快照"的单调毫秒时刻，避免每 tick 都发。 */
        final Map<BlockPos, Long> STATE_REQUESTED_AT =
            new ConcurrentHashMap<BlockPos, Long>();
    }

    private static final State STATE = new State();

    private SpeakerPlayback() {
    }

    /**
     * 装上音频后端。**必须在第一次 {@link #tick()} 之前**（{@code ClientSetup#init}）。
     *
     * <p>用注入而不是在这里 new：这个类不该知道"声音最后由谁放"，测试与换后端也都不需要改它。
     */
    public static void install(AudioBackend audioBackend) {
        if (audioBackend == null) {
            throw new IllegalArgumentException("音频后端不能为空");
        }
        STATE.backend = audioBackend;
    }

    /**
     * 音频文件目录换了（初始化或玩家改配置）：清一次解码缓存。
     *
     * <p>路径解析已经统一到 {@link TrackLibrary#fileOf}（缓存优先、本地曲源回落），
     * 引擎这边不再自己保存目录——保存两份的后果是"缓存里下好了，引擎还在看 music/"。
     * 所以这里**不需要目录参数**，只做"旧解码结果作废"这一件事。
     */
    public static void onTrackDirChanged() {
        TrackAnalysisCache.clear();
    }

    /** 玩家在界面上点了按钮之后调一次：立刻重扫，不等 5 tick。 */
    public static void requestScan() {
        STATE.scanCooldown = 0;
        // 新文件可能刚落进缓存或目录：那份"名字 → 文件"的记忆必须重算，
        // 否则刚下完的歌要等到下一次目录重扫才被看见（最多 2 秒的空档）
        clearFileMemo();
    }

    /**
     * 立刻对账：把每个在播方块的"下一次对账"清零，下一 tick 就发 {@code PacketSyncRequest}。
     *
     * <p>平时靠 {@link #SYNC_INTERVAL_MS} 那个 5 秒周期（决策 W）；这里给「全局同步」一个
     * 不用等的入口。只清排期——**不动流、不动进度**，要不要纠偏仍由 {@link #acceptSync} 按
     * {@code SeekPlan} 判。没有在播的方块时什么也不会发。
     */
    public static void requestSyncNow() {
        // 用哨兵时刻表示"下一次 tick 立刻发"：直接清空会让新逻辑把首次对账再排到 5 秒后
        STATE.SYNC_NEXT_AT.clear();
        for (BlockPos pos : STATE.GROUPS.keySet()) {
            STATE.SYNC_NEXT_AT.put(pos, Long.MIN_VALUE);
        }
    }

    // ------------------------------------------------------------------ 对外查询

    /**
     * 这一块"现在该播哪一首"：**只认服务端快照**（D.28）；没有快照、或快照已到但名单还没拼出
     * 当前曲目时返回 null（等下一份快照 / 名单）。
     *
     * <p>为什么要统一走这里：{@link #tickGroups} 建源与查询类接口必须用同一个曲目来源。方块实体
     * 的 NBT 同步会整份重置 / 晚到（D.21），而且客户端方块实体的 {@code tracks} 永远是空的
     * （{@code getUpdateTag} 去掉 Tracks，客户端 {@code readFromNBT} 没有别的来源）——拿它兜底
     * 恒为 null，只是白写一段永远不生效的路径还误记空组诊断（AUD-G-3 / G9-C6）。
     */
    private static String currentTrackOf(BlockPos pos) {
        return trackFrom(ClientSpeakerCache.get(pos));
    }

    /**
     * 曲目来源判定（纯逻辑，单测用）：只认服务端快照——没有快照、或快照已到但名单还没拼出来
     * （{@code currentTrack()==null}）都返回 null 等快照 / 名单，不退回方块实体（G9-C6 / AUD-G-3）。
     */
    static String trackFrom(ClientSpeakerCache.Snapshot snapshot) {
        return snapshot == null ? null : snapshot.currentTrack();
    }

    /** 按坐标取本机轴结论（界面用：自己从客户端世界拿方块实体）。 */
    public static LocalPlayability.State localState(BlockPos pos) {
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft == null || minecraft.world == null || pos == null) {
            return LocalPlayability.resolve(new LocalPlayability.Facts());
        }
        TileEntity raw = minecraft.world.getTileEntity(pos);
        SpeakerTileEntity tile = raw instanceof SpeakerTileEntity ? (SpeakerTileEntity) raw : null;
        return localState(pos, tile);
    }

    /**
     * 本机轴结论：可播性（文件在不在 / 打开中 / 失败枚举）+ 静音原因 + 归属 {@code (track, generation)}。
     *
     * <p>服务端在播状态由 {@link ClientSpeakerCache.Snapshot} 单独提供，两条轴不再混在一个枚举里；
     * 判定规则与优先级全在纯逻辑 {@link LocalPlayability#resolve}，这里只负责采集事实。
     */
    public static LocalPlayability.State localState(BlockPos pos, SpeakerTileEntity tile) {
        LocalPlayability.Facts facts = new LocalPlayability.Facts();
        if (pos == null || tile == null) {
            return LocalPlayability.resolve(facts);
        }
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        facts.volume = snapshot != null ? snapshot.volume : tile.getVolume();
        double range = snapshot != null ? snapshot.audibleRange : tile.getAudibleRange();
        facts.suspendedEsc = ClientSuspension.isSuspended(pos);
        EntityPlayer player = Minecraft.getMinecraft().player;
        facts.outOfRange = player != null && player.getDistanceSq(pos) > range * range;
        String track = currentTrackOf(pos);
        facts.track = track;
        boolean hasTrack = track != null && !track.isEmpty();
        facts.filePresent = hasTrack && trackFile(track) != null;
        if (hasTrack && !facts.filePresent) {
            facts.absentOnServer = FileFetcher.isAbsent(track);
            // 缺席优先于下载中：服务端说没有这首时，进度没有意义
            facts.downloadPercent = facts.absentOnServer ? -1 : FileFetcher.progressPercent(track);
        }
        SourceGroup group = STATE.GROUPS.get(pos);
        boolean matches = group != null && hasTrack && group.track.equals(track);
        facts.groupMatches = matches;
        if (matches) {
            // 归属只认当前曲目这一组：旧曲目的失败记录 / 代次不能算到新歌头上
            facts.generation = group.generation;
            facts.failure = group.openFailure();
            facts.opening = group.pendingOpen != null;
            facts.hasAudio = group.audio != null;
            facts.awaitingStart = group.awaitingStart;
            facts.finished = group.isFinished();
        }
        return LocalPlayability.resolve(facts);
    }

    /** 某个方块正在播的曲目在本设备播到第几毫秒；没有在播返回 -1。界面进度条读它。 */
    public static long positionMsOf(BlockPos pos) {
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.world == null) {
            return -1L;
        }
        TileEntity tile = minecraft.world.getTileEntity(pos);
        if (!(tile instanceof SpeakerTileEntity)) {
            return -1L;
        }
        // 曲目同样以快照为准：用 TE 的副本会在换歌瞬间查不到组，进度条就"消失"一次
        SourceGroup group = STATE.GROUPS.get(pos);
        if (group == null || group.audio == null) {
            return -1L;
        }
        return group.track.equals(currentTrackOf(pos))
            ? group.enginePositionMs() : -1L;
    }

    public static int activeCount() {
        int count = 0;
        for (SourceGroup group : STATE.GROUPS.values()) {
            if (group.audio != null && !group.awaitingStart) {
                count++;
            }
        }
        return count;
    }

    public static void stopAll() {
        for (SourceGroup group : STATE.GROUPS.values()) {
            group.dispose();
        }
        STATE.GROUPS.clear();
        STATE.SPEAKERS.clear();
        ClientSpeakerCache.clear();
        ClientSuspension.clear();
        STATE.STATE_REQUESTED_AT.clear();
        STATE.RESUME_PENDING.clear();
        STATE.SYNC_SEQ.clear();
        STATE.SYNC_NEXT_AT.clear();
        STATE.SYNC_SENT_AT.clear();
        STATE.escSuspendedAtMs = 0L;
        // 断开/换服：曲目列表与缓存目录都可能换一套，"名字 → 文件"的记忆没有跨会话的意义
        clearFileMemo();
        // 换服后同名曲目未必是同一份内容：摘要缓存也跟着会话清掉（G9-C4）
        TrackAnalysisCache.clear();
        // 断线 / 换服：上一段会话报过的"打不开"重新算一次（否则新会话里不再提示）
        OpenFailureNotice.reset();
        STATE.lastSyncWorld = new WeakReference<WorldClient>(null);
    }

    /**
     * 换世界 / 换维度 / 重进存档时，把按坐标记的等待 / 节流 / 对账排期整体作废。
     *
     * <p><b>为什么必须做</b>：{@code SYNC_NEXT_AT}、{@code RESUME_PENDING}、{@code STATE_REQUESTED_AT}、
     * {@code SYNC_SENT_AT} 都是按坐标记的状态。新世界（或新维度）里同一坐标可能已经是一块不同的方块，
     * 旧世界的等待 / 排期 / 节流不得带过去：
     * <ul>
     *   <li>旧世界留下的对账排期若落在未来，新世界的同一坐标会迟迟不重新对账，看起来像"一直在播却从不纠偏"；</li>
     *   <li>等快照的截止时刻若留在未来，{@link #waitingForSnapshot} 会一直判"还在等"，那块方块长时间不出声；</li>
     *   <li>节流记住的旧时刻会拦住新世界第一次状态请求，新快照要不回来，叠加成"永久静音"。</li>
     * </ul>
     *
     * <p>单调时钟本身跨世界连续，不以此清表；判据仍用世界实例比较：{@code /time set} 与世界 tick 漂移
     * 都不影响单调时钟，也不该导致误清。
     */
    private static void resetSyncStateIfWorldChanged(WorldClient world) {
        if (STATE.lastSyncWorld.get() == world) {
            return;
        }
        STATE.lastSyncWorld = new WeakReference<WorldClient>(world);
        STATE.SYNC_SEQ.clear();
        STATE.SYNC_NEXT_AT.clear();
        STATE.SYNC_SENT_AT.clear();
        STATE.RESUME_PENDING.clear();
        STATE.STATE_REQUESTED_AT.clear();
    }

    // ------------------------------------------------------------------ tick

    public static void tick() {
        if (STATE.backend == null) {
            return; // 初始化还没走到（理论上不会发生）
        }
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.world == null || minecraft.player == null) {
            stopAll();
            STATE.escSuspended = false;
            return;
        }
        resetSyncStateIfWorldChanged(minecraft.world);
        long nowMs = PlaybackClock.nowMs();

        // 挂起只从"暂停菜单"开始；**恢复必须等真的回到游戏（没有界面）**。
        // 否则在暂停菜单里点"选项/统计信息"，currentScreen 从 GuiIngameMenu 换成别的界面，
        // 会被误判成"回来了"，声音就在菜单里自己响起来。
        if (!STATE.escSuspended) {
            if (minecraft.currentScreen instanceof GuiIngameMenu) {
                STATE.escSuspended = true;
                STATE.escSuspendedAtMs = nowMs;
                suspendSources();
            }
        } else if (minecraft.currentScreen == null) {
            STATE.escSuspended = false;
            resumeSources(nowMs, !minecraft.isSingleplayer());
        }
        // 挂起期间**整段跳过**：多人下世界不暂停，不在这里挡住的话，
        // 扫描会把刚挂起的源重新建出来，Esc 就等于没按（决策 AC）
        if (STATE.escSuspended) {
            return;
        }

        FileFetcher.tick();

        if (--STATE.scanCooldown <= 0) {
            STATE.scanCooldown = SCAN_INTERVAL;
            scan(minecraft);
        }

        float category = minecraft.gameSettings.getSoundLevel(SoundCategory.RECORDS);
        tickGroups(minecraft, category, nowMs);
    }

    /** Esc：所有自建源一起暂停（保留位置），并把"本来要在响"的方块记进挂起集合。 */
    private static void suspendSources() {
        suspendGroups(STATE.GROUPS);
    }

    /**
     * 挂起这些组（Esc 用）：已建声源的暂停并记进挂起集合；还在后台打开中的组没有声源可停，
     * 但同样要记——恢复时要为这些位置补发 REQUEST_STATE（没有声源的组还要取消过期的后台打开）。
     */
    static void suspendGroups(Map<BlockPos, SourceGroup> groups) {
        for (SourceGroup group : groups.values()) {
            if (group.audio == null && group.pendingOpen == null) {
                continue;
            }
            if (group.audio != null) {
                group.audio.pause();
            }
            ClientSuspension.suspend(group.pos);
            // 挂起期间不做对账：清掉排期，也挡住上一条在途对账的迟到回包
            forgetSyncState(group.pos);
        }
    }

    /**
     * 关掉暂停菜单回到游戏：保留原声源立即续播，不再丢源重开、也不等新快照。
     *
     * <p>多人下服务端在 Esc 期间照播：把菜单停留的毫秒数补进各组的解码丢弃量
     * （{@link SourceGroup#pendingSkipMs}），下一 tick 的 {@link PlaybackDriver#drive} 先把位置
     * 追到服务端当前进度再出声；单人的服务端时间轴随游戏暂停，不补。同时仍逐个发一次
     * REQUEST_STATE：Esc 期间别人可能换歌 / 暂停，新快照到达后由 {@link #tickGroups} /
     * {@link #acceptSync} 按正常规则切换或停声。
     */
    private static void resumeSources(long nowMs, boolean serverKeptPlaying) {
        long missedMs = serverKeptPlaying ? sinceMs(STATE.escSuspendedAtMs, nowMs) : 0L;
        List<BlockPos> suspended = ClientSuspension.drain();
        resumeGroups(STATE.GROUPS, suspended, missedMs);
        for (BlockPos pos : suspended) {
            STATE.STATE_REQUESTED_AT.put(pos, nowMs);
            ModNetwork.sendToServer(PacketSpeakerAction.requestState(pos));
        }
        STATE.escSuspendedAtMs = 0L;
    }

    /**
     * 恢复被 Esc 挂起的组：保留声源；多人把菜单停留时长记进 {@code pendingSkipMs} 让下一 tick
     * 的驱动先解码丢弃再出声（单人不补）；还没打开完的组取消过期起播点，下一 tick 按当前进度重开。
     */
    static void resumeGroups(Map<BlockPos, SourceGroup> groups, List<BlockPos> suspended,
                             long missedMs) {
        if (groups == null || suspended == null) {
            return;
        }
        for (BlockPos pos : suspended) {
            forgetSyncState(pos);
            SourceGroup group = groups.get(pos);
            if (group == null) {
                continue;
            }
            if (group.audio != null) {
                if (missedMs > 0L) {
                    long base = Math.max(0L, group.pendingSkipMs);
                    group.pendingSkipMs = missedMs > Long.MAX_VALUE - base
                        ? Long.MAX_VALUE : base + missedMs;
                }
            } else if (group.pendingOpen != null) {
                // 还没出声就按 Esc 的组：旧起播点已过期，取消后在下一 tick 按当前进度重开
                PlaybackDriver.cancelPendingOpen(group);
            }
        }
    }

    private static void scan(Minecraft minecraft) {
        ClientSpeakerCache.forgetMissing(minecraft.world);
        STATE.SPEAKERS.clear();
        BlockPos center = minecraft.player.getPosition();
        double radiusSq = SCAN_RADIUS * SCAN_RADIUS;
        // 只遍历已加载的方块实体，不做三维坐标遍历——48 格半径下那是几十万次查询
        @SuppressWarnings("unchecked")
        List<TileEntity> snapshot = new ArrayList<TileEntity>(minecraft.world.loadedTileEntityList);
        for (TileEntity tile : snapshot) {
            if (!(tile instanceof SpeakerTileEntity)) {
                continue;
            }
            BlockPos pos = tile.getPos();
            if (center.distanceSq(pos) > radiusSq) {
                continue;
            }
            STATE.SPEAKERS.add(pos);
        }
    }

    /**
     * 每 tick 的播放调度：按阶段串起四个私有步骤，顺序、短路与副作用与拆分前一致。
     *
     * <ol>
     *   <li>{@link #resolveTargets}：目标与状态解析（逐块过滤、等快照、曲目、振幅、起播点）；</li>
     *   <li>{@link #startGroups}：打开 / 起播 / 暂停的组计划（建 / 换 / 丢、回填组字段、对账排期与粒子）；</li>
     *   <li>{@link #applyGainsAndDrive}：增益与漂移补偿（峰值摘要、跨组增益预算、逐路驱动）；</li>
     *   <li>{@link #finishTickGroups}：失效清理与失败通知（打开失败提示、空组诊断）。</li>
     * </ol>
     */
    private static void tickGroups(Minecraft minecraft, float category, long nowMs) {
        TickResolution resolved = resolveTargets(minecraft, nowMs);
        List<SourceGroup> running = startGroups(minecraft, resolved, nowMs);
        applyGainsAndDrive(running, category);
        finishTickGroups(resolved, nowMs);
    }

    /**
     * 阶段一（目标与状态解析）：遍历本 tick 扫描到的方块，过滤掉不该出声的，
     * 为每个该在的方块算出目标曲目、已播位置、时长、播放模式、振幅与起播等待状态。
     */
    private static TickResolution resolveTargets(Minecraft minecraft, long nowMs) {
        // 先收集、再统一决定"哪些组该在"（规则在 SourceRegistry，可单测），最后回填字段。
        // 这一段是一边遍历一边建组、换歌、丢弃，规则混在副作用里，拆不开也测不了。
        TickResolution resolved = new TickResolution();
        EntityPlayer player = minecraft.player;

        for (BlockPos pos : STATE.SPEAKERS) {
            if (!minecraft.world.isBlockLoaded(pos)) {
                continue;
            }
            IBlockState state = minecraft.world.getBlockState(pos);
            if (!(state.getBlock() instanceof SpeakerBlock)) {
                continue;
            }
            TileEntity raw = minecraft.world.getTileEntity(pos);
            if (!(raw instanceof SpeakerTileEntity)) {
                continue;
            }
            SpeakerTileEntity speaker = (SpeakerTileEntity) raw;
            if (!state.getValue(SpeakerBlock.PLAYING).booleanValue()) {
                continue;
            }
            // Esc 挂起：本设备不出声，但服务端照播、别人照听（决策 AC）
            if (ClientSuspension.isSuspended(pos)) {
                resolved.skippedSuspended++;
                continue;
            }
            // 曲目**只取服务端快照**（PacketSpeakerState）：方块实体的 NBT 同步出现过
            // "整份状态被重置"，而且客户端方块实体的 tracks 永远为空（getUpdateTag 去掉 Tracks，
            // D.28），拿它兜底恒为 null。没有快照时等快照并节流重发 REQUEST_STATE（AUD-G-3）。
            ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
            if (snapshot != null) {
                STATE.RESUME_PENDING.remove(pos);
            } else if (waitingForSnapshot(pos, nowMs)) {
                // 还没有快照（刚进服 / 走进范围）：先不出声等快照，也不从 0 错位起播
                resolved.skippedSuspended++;
                continue;
            } else {
                // 刚进服 / 中途走进来 / 从存档重进：手上没有快照，**先不出声**，等它（最多 3 秒）。
                //
                // 若先按方块实体的列表从 0 起播、指望快照晚到再纠正，结果没人纠正：建源之后只按
                // 本地时钟往前跑，快照晚到也不会 seek，于是有几率从 0 一直放到曲末，暂停再播才对齐。
                // 宁可晚 1 秒出声，也不要错位一整首。超时后不再退回方块实体（它的 tracks 恒为空，
                // 兜底从来建不出源），只保持节流重发 REQUEST_STATE 等快照到达。
                armSnapshotWait(pos, nowMs);
                requestStateThrottled(pos, nowMs);
                if (waitingForSnapshot(pos, nowMs)) {
                    resolved.skippedSuspended++;
                    continue;
                }
            }
            String track = currentTrackOf(pos);
            if (track == null) {
                // 名字一时查不到（名单正在重拉、方块实体那份被重置）**不等于歌没了**：
                // 这一块还在播，就把手上这一路留着。拆掉的话要等下一份名单回来才能重建，
                // 中间那一段就是可听的空档。
                SourceGroup playing = STATE.GROUPS.get(pos);
                if (playing == null) {
                    // 本来就没有声源，也确实没有可播的东西：明确计数后跳过
                    resolved.skippedNoTrack++;
                    continue;
                }
                track = playing.track;
            }
            if (trackFile(track) == null) {
                // 本设备没有这首：只上报当前曲目缺失，由 FileFetcher 统一决定要不要取回
                FileFetcher.reportCurrent(track);
            }
            float amplitude = amplitude(player, pos, speaker, snapshot);
            if (!GainMixer.audible(amplitude)) {
                resolved.skippedSilent++;
                continue;
            }
            resolved.playingSeen++;
            // 起播/换歌有 1.7 秒准备时间（决策 BI ②）：锚点还没到时**照样建组并提前准备声源**，
            // 但锚点前不出声（drive 收到 suspended=true）。准备期用来读盘 / 建源，锚点一到就 play；
            // 若等到锚点才建源，准备耗时会让本机比服务端晚出声，起播后第一次对账看到落后
            // 超过 750ms 就会 SKIP_FORWARD 直接跳掉一段。
            boolean awaitingStart = snapshot != null && snapshot.msUntilStart(nowMs) > 0L;
            if (awaitingStart) {
                resolved.skippedStarting++;
            }
            // 已播位置：**只认快照**（快照 + 本设备时钟累加）。没有快照就没有曲目名、也不会走到这里
            // 建源（AUD-G-3 去掉了死的方块实体兜底）；快照晚到不会主动改现有声源，偏差由后续 5 秒对账纠正。
            long elapsedMs = snapshot != null ? snapshot.elapsedMs(nowMs) : 0L;
            long serverDurationMs = snapshot != null ? snapshot.durationMs : 0L;
            PlayMode mode = snapshot != null ? snapshot.mode : speaker.getMode();
            resolved.live.add(new SourceRegistry.Live(pos, track));
            resolved.pending.put(pos, new Pending(elapsedMs, serverDurationMs,
                mode == PlayMode.REPEAT_ONE, amplitude, awaitingStart));
        }
        return resolved;
    }

    /**
     * 阶段二（打开 / 起播 / 暂停）：按 {@link SourceRegistry#reconcile} 的结论建 / 换 / 丢组，
     * 把阶段一算好的数字回填到组上，排下一次对账并按需生成粒子；返回本 tick 要驱动的组。
     */
    private static List<SourceGroup> startGroups(Minecraft minecraft, TickResolution resolved,
                                                 long nowMs) {
        // 一块一个组、曲目没变不重建、这一 tick 不播了就丢——三条规则都在 SourceRegistry 里
        applyPlan(SourceRegistry.reconcile(resolved.live, tracksOf(STATE.GROUPS)));

        List<SourceGroup> running = new ArrayList<SourceGroup>(resolved.live.size());
        for (SourceRegistry.Live item : resolved.live) {
            // applyPlan 之后这一块必然有组；没有就是 reconcile 与 applyPlan 对不上了
            SourceGroup group = STATE.GROUPS.get(item.pos);
            Pending numbers = resolved.pending.get(item.pos);
            // 对账判了 RESTART 之后、建源消费掉之前，以那次算出的目标为准（快照那份是旧的，
            // 直接写 elapsedMs 会把刚判出的跳转目标冲掉）
            group.elapsedMs = group.effectiveElapsedMs(numbers.elapsedMs, nowMs);
            group.serverDurationMs = numbers.serverDurationMs;
            group.repeatOne = numbers.repeatOne;
            group.amplitude = numbers.amplitude;
            group.awaitingStart = numbers.awaitingStart;
            running.add(group);
            requestSync(item.pos, nowMs);
            spawnNotes(minecraft, item.pos);
        }
        return running;
    }

    /**
     * 阶段三（增益与漂移补偿）：先补齐各组的峰值摘要，再按跨组增益预算算出各自增益，
     * 最后交给 {@link PlaybackDriver#drive}（对账追赶与建源 / 出声都在那里）。
     */
    private static void applyGainsAndDrive(List<SourceGroup> running, float category) {
        double[] powers = new double[running.size()];
        float[] peaks = new float[running.size()];
        for (int i = 0; i < running.size(); i++) {
            ensurePeak(running.get(i));
            powers[i] = GainMixer.power(running.get(i).amplitude);
            peaks[i] = running.get(i).peak();
        }
        float[] gains = GainBudget.gains(powers, peaks, category, HEADROOM);
        for (int i = 0; i < running.size(); i++) {
            SourceGroup group = running.get(i);
            // 起播准备期内也走 drive（提前打开 / 填缓冲），只是先不 play
            PlaybackDriver.drive(STATE.backend, group, gains[i], STATE.escSuspended || group.awaitingStart);
        }
    }

    /**
     * 阶段四（失效清理与失败通知）：驱动之后检查打开失败并提示玩家，再按需打空组诊断。
     * 失效组的清理（丢弃 / 替换）在阶段二的 {@link #applyPlan} 里已经完成。
     */
    private static void finishTickGroups(TickResolution resolved, long nowMs) {
        // 驱动之后才看：打开失败是这一 tick 的驱动里发生的
        notifyOpenFailures(nowMs);

        // 诊断：有方块在播、却一个组都没建起来——这是"点了播放没声音且日志空白"的唯一形态，
        // 每 2 秒最多一行，避免刷屏
        // 起播等待期内没有源是**正常现象**，不能报成故障
        if (resolved.playingSeen > 0 && STATE.GROUPS.isEmpty() && resolved.skippedStarting == 0
            && (STATE.lastEmptyDiagMs == Long.MIN_VALUE || nowMs - STATE.lastEmptyDiagMs >= DIAG_INTERVAL_MS)) {
            STATE.lastEmptyDiagMs = nowMs;
            Log.warn("有 " + resolved.playingSeen + " 块在播但没有建声源："
                + "无曲目名 " + resolved.skippedNoTrack + " 块、振幅为 0 " + resolved.skippedSilent + " 块、Esc 挂起/等快照 "
                + resolved.skippedSuspended + " 块；"
                + "扫描到方块 " + STATE.SPEAKERS.size() + " 块");
        }
    }

    /**
     * 本设备打不开某个文件时，给玩家一条看得见的提示。
     *
     * <p><b>为什么要有这条</b>：界面上的"正在播放"说的是**服务端**在不在播；本设备打不开时，
     * 那行字照样亮着，实际却一点声音也没有。没有这条提示，玩家只会以为游戏没声音，
     * 除非他去翻日志或去查状态。
     *
     * <p><b>同一首 + 同一原因只提示一次</b>（{@link OpenFailureNotice}）：打开失败会按退避反复重试，
     * 每次都提示就是刷屏；原因变了（文件被换掉、内容换了）才再报一次。
     */
    private static void notifyOpenFailures(long nowMs) {
        // AUD-C2-3：提示只是给玩家看一行聊天，不必每 tick 对每个失败组 stat 文件指纹；
        // 每秒最多扫一次（换文件 / 补全后的提示最多晚 1 秒）。
        if (STATE.lastOpenFailureScanMs != Long.MIN_VALUE
            && nowMs >= STATE.lastOpenFailureScanMs
            && nowMs - STATE.lastOpenFailureScanMs < OPEN_FAILURE_NOTICE_INTERVAL_MS) {
            return;
        }
        STATE.lastOpenFailureScanMs = nowMs;
        for (SourceGroup group : STATE.GROUPS.values()) {
            LocalPlayability.Failure failure = group.openFailure();
            if (failure == null) {
                continue;
            }
            if (!OpenFailureNotice.firstTime(group.track, group.generation, failure.name())) {
                continue;
            }
            Minecraft minecraft = Minecraft.getMinecraft();
            if (minecraft == null || minecraft.player == null) {
                continue;
            }
            minecraft.player.sendMessage(new TextComponentString(Explainstone.CHAT_PREFIX
                + GuiText.format("msg.explainstone.playback.open_failed", group.track,
                    LocalStatusText.failure(failure))));
        }
    }

    /** 建组之后要回填的四个字段。先收集、再统一 apply，是为了让"该有哪些组"能被单测。 */
    private static final class Pending {
        final long elapsedMs;
        final long serverDurationMs;
        final boolean repeatOne;
        final float amplitude;
        final boolean awaitingStart;

        Pending(long elapsedMs, long serverDurationMs, boolean repeatOne, float amplitude,
                boolean awaitingStart) {
            this.elapsedMs = elapsedMs;
            this.serverDurationMs = serverDurationMs;
            this.repeatOne = repeatOne;
            this.amplitude = amplitude;
            this.awaitingStart = awaitingStart;
        }
    }

    /** 每一 tick 四个阶段之间传递的解析结果（只在本次 tick 内使用，不是跨 tick 的静态状态）。 */
    private static final class TickResolution {
        final List<SourceRegistry.Live> live = new ArrayList<SourceRegistry.Live>();
        final Map<BlockPos, Pending> pending = new LinkedHashMap<BlockPos, Pending>();
        int playingSeen;
        int skippedNoTrack;
        int skippedSilent;
        int skippedSuspended;
        int skippedStarting;
    }

    /** 现有组 → 正在播的曲目（只给 {@link SourceRegistry#reconcile} 判"换没换"）。 */
    private static Map<BlockPos, String> tracksOf(Map<BlockPos, SourceGroup> groups) {
        Map<BlockPos, String> tracks = new LinkedHashMap<BlockPos, String>();
        for (Map.Entry<BlockPos, SourceGroup> entry : groups.entrySet()) {
            tracks.put(entry.getKey(), entry.getValue().track);
        }
        return tracks;
    }

    /**
     * 按 {@link SourceRegistry.Plan} 建 / 换 / 丢。
     *
     * <p>**先丢再建**：先建后丢的话，同一 tick 里新组已经在 {@link #drive}、旧组的声源还没关，
     * 听起来是两路重叠几十毫秒（换歌与"走出范围又走回来"时最明显）。
     */
    private static void applyPlan(SourceRegistry.Plan plan) {
        for (BlockPos pos : plan.drop) {
            SourceGroup stale = STATE.GROUPS.remove(pos);
            forgetSyncState(pos);
            if (stale != null) {
                stale.dispose();
            }
        }
        for (SourceRegistry.Live item : plan.replace) {
            SourceGroup old = STATE.GROUPS.remove(item.pos);
            forgetSyncState(item.pos);
            if (old != null) {
                old.dispose();
            }
            STATE.GROUPS.put(item.pos, new SourceGroup(item.pos, item.track));
        }
        for (SourceRegistry.Live item : plan.create) {
            forgetSyncState(item.pos);
            STATE.GROUPS.put(item.pos, new SourceGroup(item.pos, item.track));
        }
    }

    /** 丢掉一个位置的同步排期 / 序号 / 请求发出时刻（组被丢弃、替换或重建时）。 */
    private static void forgetSyncState(BlockPos pos) {
        STATE.SYNC_NEXT_AT.remove(pos);
        STATE.SYNC_SENT_AT.remove(pos);
        STATE.SYNC_SEQ.remove(pos);
    }

    // ------------------------------------------------------------------ 5 秒对账

    /** 这个方块自己那一路流；不在播返回 null。 */
    private static SourceGroup groupAt(BlockPos pos) {
        return STATE.GROUPS.get(pos);
    }

    /** 每 5 秒问一次服务端"这首该在播到哪"（决策 W 的兜底那条腿）。 */
    private static void requestSync(BlockPos pos, long nowMs) {
        SourceGroup group = groupAt(pos);
        if (group == null || group.audio == null || group.awaitingStart) {
            return;
        }
        Long next = STATE.SYNC_NEXT_AT.get(pos);
        if (next == null) {
            // 新一组声源：第一次对账排到出声后 5 秒。刚起播时服务端时间轴可能还在追帧 /
            // 本机刚打开声源，立刻对账会把瞬态差异当成真实落后直接跳段。
            STATE.SYNC_NEXT_AT.put(pos, deadlineAfter(nowMs, SYNC_INTERVAL_MS));
            return;
        }
        if (nowMs < next.longValue()) {
            return;
        }
        STATE.SYNC_NEXT_AT.put(pos, deadlineAfter(nowMs, SYNC_INTERVAL_MS));
        Integer previous = STATE.SYNC_SEQ.get(pos);
        int seq = (previous == null ? 0 : previous.intValue()) + 1;
        STATE.SYNC_SEQ.put(pos, seq);
        STATE.SYNC_SENT_AT.put(pos, nowMs);
        ModNetwork.sendToServer(new PacketSyncRequest(pos, seq, group.enginePositionMs()));
    }

    /**
     * 收到权威进度：**只在这里决定要不要动声源**。
     *
     * <p>分级交给 {@link SeekPlan}：偏差 ≤750ms 只改界面数字；往前追用解码丢弃；
     * 往回退只能重开文件（声源没有"倒退"）。三种都由决策 W 定，这里只负责执行。
     */
    public static void acceptSync(PacketSyncState message) {
        BlockPos pos = message.pos();
        Integer seq = STATE.SYNC_SEQ.get(pos);
        if (seq == null || seq.intValue() != message.seq()) {
            return; // 过期回包：网络抖动时前一次可能比后一次晚到
        }
        SourceGroup group = groupAt(pos);
        if (group == null || group.audio == null) {
            return; // 还没建源：起播等待期里不要乱动
        }
        long nowMs = PlaybackClock.nowMs();
        // 包年龄只用本设备单调时钟的往返时间估：不能拿本设备时间去减服务端包的 serverTick——
        // 两端时钟是两套时钟，追帧 / 暂停恢复 / 掉帧后的偏移会被限幅成 +20 tick（+1000ms），
        // 目标凭空提前 1 秒，起播后第一次对账就 SKIP_FORWARD 跳掉一段。
        Long sentAt = STATE.SYNC_SENT_AT.get(pos);
        long ageMs = sentAt == null ? 0L : syncAgeMs(sentAt.longValue(), nowMs);
        long target = message.state() == PlaybackState.PLAYING
            ? saturatedAdd(message.elapsedMs(), ageMs)
            : message.elapsedMs();
        if (message.durationMs() > 0L) {
            target = Math.min(target, message.durationMs());
        }
        long enginePos = group.enginePositionMs();
        SeekPlan plan = SeekPlan.decide(enginePos, target);
        if (plan.action() == SeekPlan.Action.NONE) {
            group.elapsedMs = target;
            return;
        }
        Log.debug("对账 曲目「" + group.track + "」本机 " + enginePos
            + "ms 服务端 " + target + "ms 差 " + (target - enginePos) + "ms → " + plan.action());
        if (plan.action() == SeekPlan.Action.SKIP_FORWARD) {
            group.pendingSkipMs = saturatedAdd(group.pendingSkipMs, plan.skipMs());
            return;
        }
        group.dispose();
        // 目标记在 group 上，等下一次建源消费（tickGroups 每 tick 从快照重算 elapsedMs，
        // 只写 elapsedMs 会被下一 tick 冲掉）
        group.requestSeek(target, nowMs);
        group.elapsedMs = target;
    }

    /**
     * 对账回包的包年龄（毫秒）：只用本设备时钟量"请求发出 → 回包到达"的往返，取一半
     * 并向上取整到整毫秒（服务端在往返中段算出 elapsed）。两端世界 tick 不参与相减，
     * 不受 tick 偏移影响；封顶 1000ms，时钟倒退按 0。
     */
    static long syncAgeMs(long sentAtMs, long nowMs) {
        if (nowMs <= sentAtMs) {
            return 0L;
        }
        long rttMs = nowMs - sentAtMs;
        if (rttMs < 0L) {
            rttMs = Long.MAX_VALUE;
        }
        long half = rttMs / 2L + rttMs % 2L;
        return Math.min(SYNC_MAX_AGE_MS, half);
    }

    private static void ensurePeak(SourceGroup group) {
        File file = trackFile(group.track);
        if (file == null) {
            file = group.file;
        }
        if (file == null) {
            // 文件不在了：旧摘要不能继续套在"没有文件"的这一路上
            group.analysis = null;
            group.analysisKey = null;
            return;
        }
        String key = TrackAnalysisCache.keyFor(group.track, file);
        if (!key.equals(group.analysisKey)) {
            // 文件换了（同路径替换 / 换服同名）：旧摘要作废，按新指纹重新查 / 请求（G9-C4）
            group.analysis = null;
            group.analysisKey = key;
        }
        if (group.analysis != null) {
            return;
        }
        group.analysis = TrackAnalysisCache.get(group.track, file);
        if (group.analysis == null && !TrackAnalysisCache.hasFailed(group.track, file)) {
            TrackAnalysisCache.request(group.track, file);
        }
    }

    /** 某一首的分析结果被作废（刚下载完 / 判坏 / 换文件名下换内容）：清掉在播组钉着的旧摘要。 */
    static void onTrackAnalysisInvalidated(String track) {
        if (track == null) {
            return;
        }
        for (SourceGroup group : STATE.GROUPS.values()) {
            if (track.equals(group.track)) {
                group.analysis = null;
                group.analysisKey = null;
            }
        }
    }

    /** 整表分析缓存作废（reload / 换服）：所有在播组下一 tick 按当前文件重新查摘要。 */
    static void onTrackAnalysisCleared() {
        for (SourceGroup group : STATE.GROUPS.values()) {
            group.analysis = null;
            group.analysisKey = null;
        }
    }

    /**
     * 单块对玩家的振幅：音量（平方曲线）× 线性距离衰减。
     *
     * <p>平方的理由（决策 Z）：线性曲线下 50% 的音量听起来只比 100% 小一点点，
     * 玩家会以为滑块坏了；平方后更接近等响度，也避免"多块叠加时低频先顶满"。
     */
    private static float amplitude(EntityPlayer player, BlockPos pos, SpeakerTileEntity tile,
                                   ClientSpeakerCache.Snapshot snapshot) {
        if (player == null) {
            return 1.0F;
        }
        // 音量/范围以快照为准：方块实体的 NBT 同步不可靠，多人下各端可能各读各的
        float volume = snapshot != null ? snapshot.volume : tile.getVolume();
        float range = snapshot != null ? snapshot.audibleRange : tile.getAudibleRange();
        // 算式本身在 logic/GainMixer（纯算术、表驱动单测）；这里只负责把快照与距离喂进去
        return GainMixer.amplitude(volume, range, Math.sqrt(player.getDistanceSq(pos)));
    }


    private static void requestStateThrottled(BlockPos pos, long nowMs) {
        Long last = STATE.STATE_REQUESTED_AT.get(pos);
        if (last != null && sinceMs(last.longValue(), nowMs) < STATE_REQUEST_INTERVAL_MS) {
            return;
        }
        STATE.STATE_REQUESTED_AT.put(pos, nowMs);
        ModNetwork.sendToServer(PacketSpeakerAction.requestState(pos));
    }

    /**
     * 开始等这块的快照（已经有截止时间就不动它）。
     *
     * <p>"没有快照"（刚进服 / 刚走进可听范围）用这张表：暂时不知道播到哪，别急着建源。
     */
    private static void armSnapshotWait(BlockPos pos, long nowMs) {
        if (!STATE.RESUME_PENDING.containsKey(pos)) {
            STATE.RESUME_PENDING.put(pos, deadlineAfter(nowMs, RESUME_TIMEOUT_MS));
        }
    }

    /**
     * 还在等这块的快照吗。
     *
     * <p>截止时刻之前返回 true（这一轮不建源、不出声）；超时后返回 false 并**把标记置成
     * {@link #WAIT_EXPIRED}**（别再 arm）——否则每 tick 都会重新开始等，这一块就不在 live 里，
     * 组会被 drop 掉，变成"永远不出声"。服务端一直不回包时退回"从 0 起播"，不能永久静音。
     */
    private static boolean waitingForSnapshot(BlockPos pos, long nowMs) {
        Long until = STATE.RESUME_PENDING.get(pos);
        if (until == null || until.longValue() == WAIT_EXPIRED) {
            return false;
        }
        if (nowMs < until.longValue()) {
            return true;
        }
        STATE.RESUME_PENDING.put(pos, Long.valueOf(WAIT_EXPIRED));
        return false;
    }

    /**
     * 饱和加法：两个非负长整相加溢出时钉在 {@link Long#MAX_VALUE}，绝不回绕成负数
     * （AUD-N-1：回绕成负目标会被 {@link SeekPlan} 判成"本机超前"→ 重开声源）。
     */
    static long saturatedAdd(long a, long b) {
        long sum = a + b;
        if (((a ^ sum) & (b ^ sum)) < 0L) {
            return a < 0L ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
        return sum;
    }

    /** 经过的毫秒数：时钟倒退按 0，差值溢出饱和到 {@link Long#MAX_VALUE}。 */
    private static long sinceMs(long fromMs, long nowMs) {
        if (nowMs <= fromMs) {
            return 0L;
        }
        long elapsed = nowMs - fromMs;
        return elapsed < 0L ? Long.MAX_VALUE : elapsed;
    }

    /** 截止时刻：毫秒加法饱和，极大值不能溢出成负数。 */
    private static long deadlineAfter(long nowMs, long timeoutMs) {
        return nowMs > Long.MAX_VALUE - timeoutMs ? Long.MAX_VALUE : nowMs + timeoutMs;
    }

    /** 曲目名 → 本设备文件（记忆在 {@link TrackFiles}）；文件不存在返回 null。 */
    private static File trackFile(String track) {
        return TrackFiles.fileOf(track);
    }

    /** 目录变了（重扫 / 下载完成 / {@code /es reload}）：把"名字 → 文件"的记忆作废。 */
    private static void clearFileMemo() {
        TrackFiles.clear();
    }

    // ------------------------------------------------------------------ 粒子

    /** 与上游一致：每 5 tick 一次，每次 2 个音符粒子。 */
    private static void spawnNotes(Minecraft minecraft, BlockPos pos) {
        if (minecraft.world.rand.nextInt(5) != 0) {
            return;
        }
        double x = pos.getX() + 0.5D;
        double y = pos.getY() + 1.05D;
        double z = pos.getZ() + 0.5D;
        for (int i = 0; i < 2; i++) {
            double note = minecraft.world.rand.nextInt(24) / 24.0D;
            minecraft.world.spawnParticle(EnumParticleTypes.NOTE,
                x + (minecraft.world.rand.nextDouble() - 0.5D) * 0.6D, y,
                z + (minecraft.world.rand.nextDouble() - 0.5D) * 0.6D,
                note, 0.0D, 0.0D);
        }
    }
}