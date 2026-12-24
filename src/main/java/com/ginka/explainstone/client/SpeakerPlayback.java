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
import com.ginka.explainstone.logic.OpenFailureNotice;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketSpeakerAction;
import com.ginka.explainstone.net.PacketSyncRequest;
import com.ginka.explainstone.net.PacketSyncState;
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
 *   <li>曲目从哪来——**优先服务端快照**，方块实体的 NBT 只作兜底（D.21 / D.28）；</li>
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
 * <p><b>晚到 / 走近 / 重连</b>：建源时直接 seek 到方块实体给出的已播毫秒
 * （{@code tile.elapsedTicks(now) × 50}），所以从正确的位置出声，而不是曲首。
 *
 * <p>线程：全部在客户端主线程调用（{@link #tick()} 挂在客户端 tick 事件上）。
 */
public final class SpeakerPlayback {

    /** 扫描周期（tick）。操作后立即重扫（{@link #requestScan()}），最长等待 5 tick。 */
    private static final int SCAN_INTERVAL = 5;
    /** 扫描半径：不小于可听范围上限（48）。 */
    private static final double SCAN_RADIUS = 48.0D;
    /**
     * 预留余量。A1 时代是 0.6（引擎把增益钳在 1.0）；自建源的兜底上限是 8 倍，
     * 且 {@link GainBudget} 已按素材峰值归一，所以这里回到 1.0，不再白白压低 4dB。
     */
    private static final float HEADROOM = 1.0F;
    /** 空组诊断的最小间隔（tick）。 */
    private static final int DIAG_INTERVAL = 40;

    /** 音频后端。由 {@link #install} 注入，之后只读。 */
    private static AudioBackend backend;

    private static int scanCooldown;
    private static final List<BlockPos> SPEAKERS = new ArrayList<BlockPos>();
    /** 在播方块 → 它自己那一路流。**一块一个组**：进度、位置、对账都按方块各走各的。 */
    private static final Map<BlockPos, SourceGroup> GROUPS = new LinkedHashMap<BlockPos, SourceGroup>();
    private static boolean escSuspended;
    /**
     * Esc 恢复后"等快照"的截止 tick：pos → 截止 tick（决策 AC）。
     *
     * <p>恢复时宁可先不出声（几十毫秒），也不从 0 起播——错位置出声比晚一点出声难查得多。
     * 超过 {@link #RESUME_TIMEOUT_TICKS} 还没等到快照就退回旧行为（从 0 起播），
     * 免得服务端不回包时永久静音。
     */
    private static final Map<BlockPos, Long> RESUME_PENDING = new HashMap<BlockPos, Long>();
    /** 等快照的上限（tick）：60 tick ≈ 3 秒，正常几十毫秒就回来。 */
    private static final int RESUME_TIMEOUT_TICKS = 60;
    /** 对账周期：5 秒（决策 W）。 */
    private static final int SYNC_INTERVAL_TICKS = 100;
    /** 包年龄补偿上限（tick），与状态快照同一口径。 */
    private static final long SYNC_MAX_AGE_TICKS = 20L;
    /** 每个方块最后一次对账请求的序号：只认自己最后发出的那个。 */
    private static final Map<BlockPos, Integer> SYNC_SEQ = new HashMap<BlockPos, Integer>();
    /** 每个方块下一次该发对账的 tick。
     *
     * <p>存的是**世界 tick**，所以它的寿命只能是一个世界实例——换存档 / 换维度必须整体作废，
     * 见 {@link #resetSyncStateIfWorldChanged(WorldClient)}。 */
    private static final Map<BlockPos, Long> SYNC_NEXT_AT = new HashMap<BlockPos, Long>();
    /** 最近一次对账请求发出时的本设备世界 tick：回包年龄只用本设备往返估，不再拿两端时钟相减。 */
    private static final Map<BlockPos, Long> SYNC_SENT_AT = new HashMap<BlockPos, Long>();
    /** 上一 tick 见到的客户端世界。用弱引用：维度切换会换实例，又不会把旧世界拖住不放。 */
    private static WeakReference<WorldClient> lastSyncWorld = new WeakReference<WorldClient>(null);
    private static long lastEmptyDiagTick = Long.MIN_VALUE / 2L;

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
        backend = audioBackend;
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
        scanCooldown = 0;
        // 新文件可能刚落进缓存或目录：那份"名字 → 文件"的记忆必须重算，
        // 否则刚下完的歌要等到下一次目录重扫才被看见（最多 2 秒的空档）
        clearFileMemo();
    }

    /**
     * 立刻对账：把每个在播方块的"下一次对账"清零，下一 tick 就发 {@code PacketSyncRequest}。
     *
     * <p>平时靠 {@link #SYNC_INTERVAL_TICKS} 那个 5 秒周期（决策 W）；这里给「全局同步」一个
     * 不用等的入口。只清排期——**不动流、不动进度**，要不要纠偏仍由 {@link #acceptSync} 按
     * {@code SeekPlan} 判。没有在播的方块时什么也不会发。
     */
    public static void requestSyncNow() {
        // 用哨兵 tick 表示"下一次 tick 立刻发"：直接清空会让新逻辑把首次对账再排到 5 秒后
        SYNC_NEXT_AT.clear();
        for (BlockPos pos : GROUPS.keySet()) {
            SYNC_NEXT_AT.put(pos, Long.MIN_VALUE);
        }
    }

    // ------------------------------------------------------------------ 对外查询

    /**
     * 方块在本设备不出声的**具体**原因。
     *
     * <p>只回一句"本设备未加入本文件"的话，"站太远""音量为 0""文件不存在""刚起播"会混成一个
     * 无法自查的提示。这里每种给一个值，界面翻译成人话（E.7 的 G14 就是这条）。
     */
    public enum Audible {
        /** 正在出声。 */
        AUDIBLE,
        /** 方块实体不在（区块没加载 / 已被移除）。 */
        NOT_FOUND,
        /** 音频文件不在本设备。 */
        FILE_MISSING,
        /**
         * 音频文件在，但**打不开**（内容不成立 / 这一版解不了 / 读不到）。
         *
         * <p>这一条是"界面显示正在播放、实际不出声"的实话：服务端确实在播，
         * 而本设备连声源都建不起来。不把它单列出来，就会被后面的"刚起播"盖住，
         * 玩家永远不知道自己这份文件根本放不出来。
         */
        CANNOT_OPEN,
        /** 这一块的音量为 0。 */
        VOLUME_ZERO,
        /** 玩家不在这一块的可听范围内。 */
        OUT_OF_RANGE,
        /** 刚起播，本设备还没来得及建源（扫描周期内），不是故障。 */
        STARTING,
        /** 本文件已放完，等服务端换歌。 */
        FINISHED,
        /** 玩家开着暂停菜单（Esc），本设备挂起；服务端照播、别人照听。 */
        SUSPENDED_ESC
    }

    /**
     * 这一块"现在该播哪一首"：**优先服务端快照**（D.28）；没有快照，或快照已到但名单还没拼出当前曲目时，退回方块实体。
     *
     * <p>为什么要统一走这里：{@link #tickGroups} 建源与查询类接口必须用同一个曲目来源，若查询类
     * 接口直接读方块实体，两处就会对不上——TE 的 NBT 同步会整份重置 / 晚到（D.21），表现为
     * "引擎明明在响、状态行却说正在起播"，而且 {@link #positionMsOf} 拿不到声源。取曲目只留这一个入口。
     */
    private static String currentTrackOf(BlockPos pos, SpeakerTileEntity tile) {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        return trackFrom(snapshot, tile == null ? null : tile.currentTrack());
    }

    /**
     * 曲目来源判定（纯逻辑，单测用）：有快照时只认快照——名单还没拼出来（{@code currentTrack()==null}）
     * 返回 null 等名单，不退回可能被 NBT 整份重置的方块实体（G9-C6）；没有快照时才退回实体。
     */
    static String trackFrom(ClientSpeakerCache.Snapshot snapshot, String tileTrack) {
        if (snapshot != null) {
            return snapshot.currentTrack();
        }
        return tileTrack;
    }

    public static Audible audibleReason(BlockPos pos, SpeakerTileEntity tile) {
        if (tile == null) {
            return Audible.NOT_FOUND;
        }
        if (ClientSuspension.isSuspended(pos)) {
            return Audible.SUSPENDED_ESC;
        }
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        int volume = snapshot != null ? snapshot.volume : tile.getVolume();
        double range = snapshot != null ? snapshot.audibleRange : tile.getAudibleRange();
        String track = currentTrackOf(pos, tile);
        SourceGroup group = GROUPS.get(pos);
        if (group != null && track != null && group.track.equals(track) && group.audio != null) {
            return group.awaitingStart ? Audible.STARTING : Audible.AUDIBLE;
        }
        if (group != null && group.isFinished()) {
            return Audible.FINISHED;
        }
        // 打不开：文件在，但这份内容建不出声源。别把它说成"刚起播"——那会把问题藏起来。
        // 只认"这一组正在放的就是当前这首"的失败：换了歌以后，上一首的失败不该算到新歌头上。
        if (group != null && group.openFailureReason != null
                && (track == null || group.track.equals(track))) {
            return Audible.CANNOT_OPEN;
        }
        if (volume <= 0) {
            return Audible.VOLUME_ZERO;
        }
        EntityPlayer player = Minecraft.getMinecraft().player;
        if (player != null && player.getDistanceSq(pos) > range * range) {
            return Audible.OUT_OF_RANGE;
        }
        if (track != null && trackFile(track) == null) {
            return Audible.FILE_MISSING;
        }
        return Audible.STARTING;
    }

    /**
     * 这块在本设备"打不开音频文件"的原因（人类可读）；没有打不开过返回 null。
     *
     * <p>给 {@code /es status} 用：它要报的是**本设备为什么不出声**，而不是服务端在不在播。
     */
    public static String openFailureReasonOf(BlockPos pos) {
        SourceGroup group = GROUPS.get(pos);
        return group == null ? null : group.openFailureReason;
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
        SourceGroup group = GROUPS.get(pos);
        if (group == null || group.audio == null) {
            return -1L;
        }
        return group.track.equals(currentTrackOf(pos, (SpeakerTileEntity) tile))
            ? group.enginePositionMs() : -1L;
    }

    public static int activeCount() {
        int count = 0;
        for (SourceGroup group : GROUPS.values()) {
            if (group.audio != null && !group.awaitingStart) {
                count++;
            }
        }
        return count;
    }

    public static void stopAll() {
        for (SourceGroup group : GROUPS.values()) {
            group.dispose();
        }
        GROUPS.clear();
        SPEAKERS.clear();
        ClientSpeakerCache.clear();
        ClientSuspension.clear();
        STATE_REQUESTED_AT.clear();
        RESUME_PENDING.clear();
        SYNC_SEQ.clear();
        SYNC_NEXT_AT.clear();
        SYNC_SENT_AT.clear();
        // 断开/换服：在途的取回任务也要收掉（句柄与 .part 只在断线时没人管）
        FileFetcher.reset();
        // 断开/换服：曲目列表与缓存目录都可能换一套，"名字 → 文件"的记忆没有跨会话的意义
        clearFileMemo();
        // 换服后同名曲目未必是同一份内容：摘要缓存也跟着会话清掉（G9-C4）
        TrackAnalysisCache.clear();
        // 断线 / 换服：上一段会话报过的"打不开"重新算一次（否则新会话里不再提示）
        OpenFailureNotice.reset();
        lastSyncWorld = new WeakReference<WorldClient>(null);
    }

    /**
     * 换世界 / 换维度 / 重进存档时，把"以世界 tick 记截止时刻"的状态整体作废。
     *
     * <p><b>为什么必须做</b>：{@code SYNC_NEXT_AT}、{@code RESUME_PENDING}、{@code STATE_REQUESTED_AT}
     * 存的都是**世界 tick**，而两个存档（以及同一存档的两个维度）的 `totalTime` 毫不相干
     * （新维度从 0 起）。不清的话：
     * <ul>
     *   <li>同一坐标上的方块要等新世界的 tick 追上旧值才会重新对账——玩到 5 万 tick 再换新存档，
     *       就是四十多分钟一条 {@code 对账} 日志都没有，看起来像"一直在播却从不纠偏"（附录 C 踩坑 38）；</li>
     *   <li>等快照的截止时刻留在未来，{@link #waitingForSnapshot} 会一直判"还在等"，
     *       那块方块在新世界里长时间不出声（只有坐标恰好相同才会撞上，但撞上就查不出原因）；</li>
     *   <li>{@code now - last} 在时钟后退后是负数，{@link #requestStateThrottled} 的节流会一直拦着，
     *       新快照永远要不回来——正好和上一条叠加成"永久静音"。</li>
     * </ul>
     *
     * <p>用世界实例比较而不是"时间倒退就清"：{@code /time set} 不动 `totalTime`，
     * 而客户端时钟会因为晚到的时间同步包往回跳最多 20 tick——拿时间当判据会误清。
     */
    private static void resetSyncStateIfWorldChanged(WorldClient world) {
        if (lastSyncWorld.get() == world) {
            return;
        }
        lastSyncWorld = new WeakReference<WorldClient>(world);
        SYNC_SEQ.clear();
        SYNC_NEXT_AT.clear();
        SYNC_SENT_AT.clear();
        RESUME_PENDING.clear();
        STATE_REQUESTED_AT.clear();
    }

    // ------------------------------------------------------------------ tick

    public static void tick() {
        if (backend == null) {
            return; // 初始化还没走到（理论上不会发生）
        }
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.world == null || minecraft.player == null) {
            stopAll();
            escSuspended = false;
            return;
        }
        resetSyncStateIfWorldChanged(minecraft.world);

        // 挂起只从"暂停菜单"开始；**恢复必须等真的回到游戏（没有界面）**。
        // 否则在暂停菜单里点"选项/统计信息"，currentScreen 从 GuiIngameMenu 换成别的界面，
        // 会被误判成"回来了"，声音就在菜单里自己响起来。
        if (!escSuspended) {
            if (minecraft.currentScreen instanceof GuiIngameMenu) {
                escSuspended = true;
                suspendSources();
            }
        } else if (minecraft.currentScreen == null) {
            escSuspended = false;
            beginResume(minecraft);
        }
        // 挂起期间**整段跳过**：多人下世界不暂停，不在这里挡住的话，
        // 扫描会把刚挂起的源重新建出来，Esc 就等于没按（决策 AC）
        if (escSuspended) {
            return;
        }

        FileFetcher.tick();

        if (--scanCooldown <= 0) {
            scanCooldown = SCAN_INTERVAL;
            scan(minecraft);
        }

        float category = minecraft.gameSettings.getSoundLevel(SoundCategory.RECORDS);
        tickGroups(minecraft, category);
    }

    /** Esc：所有自建源一起暂停（保留位置），并把"本来要在响"的方块记进挂起集合。 */
    private static void suspendSources() {
        suspendGroups(GROUPS);
    }

    /**
     * 挂起这些组（Esc 用）：已建声源的暂停并记进挂起集合；还在后台打开中的组没有声源可停，
     * 但同样要记——否则恢复时不会为这个位置重取快照，它会带着挂起前的旧快照从旧进度建源。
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
        }
    }

    /**
     * 关掉菜单回到游戏（决策 AC）：不直接继续播，而是**先要快照**。
     *
     * <p>Esc 期间服务端照播，别人还可能换歌、暂停——本设备那份旧快照（和旧位置）已经不可信。
     * 这里把涉及方块的快照作废、逐个请求一份新的，并记下截止 tick；快照到达后
     * {@link #tickGroups} 才会按它建源。调试源不依赖服务端，直接继续。
     */
    private static void beginResume(Minecraft minecraft) {
        long now = minecraft.world.getTotalWorldTime();
        // 已建好的源都停在 Esc 那一刻的位置上，继续 play 就会与服务端差出整段 Esc 时间。
        // 一律丢掉、下一 tick 按快照的 elapsed 重建（open() 会 seek），这也是"按服务端进度起播"的落点。
        for (SourceGroup group : GROUPS.values()) {
            group.dispose();
            forgetSyncState(group.pos);
        }
        GROUPS.clear();
        for (BlockPos pos : ClientSuspension.drain()) {
            ClientSpeakerCache.invalidate(pos);
            RESUME_PENDING.put(pos, now + RESUME_TIMEOUT_TICKS);
            STATE_REQUESTED_AT.put(pos, now);
            ModNetwork.sendToServer(PacketSpeakerAction.requestState(pos));
        }
    }

    private static void scan(Minecraft minecraft) {
        ClientSpeakerCache.forgetMissing(minecraft.world);
        SPEAKERS.clear();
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
            SPEAKERS.add(pos);
        }
    }

    private static void tickGroups(Minecraft minecraft, float category) {
        // 先收集、再统一决定"哪些组该在"（规则在 SourceRegistry，可单测），最后回填字段。
        // 这一段原来是一边遍历一边建组、换歌、丢弃，规则混在副作用里，拆不开也测不了。
        List<SourceRegistry.Live> live = new ArrayList<SourceRegistry.Live>();
        Map<BlockPos, Pending> pending = new LinkedHashMap<BlockPos, Pending>();
        EntityPlayer player = minecraft.player;
        long now = minecraft.world.getTotalWorldTime();
        int playingSeen = 0;
        int skippedNoTrack = 0;
        int skippedSilent = 0;
        int skippedSuspended = 0;
        int skippedStarting = 0;

        for (BlockPos pos : SPEAKERS) {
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
                skippedSuspended++;
                continue;
            }
            // 曲目**优先取服务端快照**（PacketSpeakerState）：方块实体的 NBT 同步出现过
            // "整份状态被重置"，不能拿它当播放依据。TE 只作为快照还没到时的兜底。
            ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
            if (snapshot != null) {
                RESUME_PENDING.remove(pos);
            } else if (waitingForSnapshot(pos, now)) {
                // Esc 刚恢复：还没拿到新快照。这一段宁可不出声，也不从 0 起播（决策 AC）
                skippedSuspended++;
                continue;
            } else {
                // 刚进服 / 中途走进来 / 从存档重进：手上没有快照，**先不出声**，等它（最多 60 tick）。
                //
                // 若先按方块实体的列表从 0 起播、指望快照晚到再纠正，结果没人纠正：建源之后只按
                // 本地时钟往前跑，快照晚到也不会 seek，于是有几率从 0 一直放到曲末，暂停再播才对齐。
                // 宁可晚 1 秒出声，也不要错位一整首。
                armSnapshotWait(pos, now);
                requestStateThrottled(pos, now);
                if (waitingForSnapshot(pos, now)) {
                    skippedSuspended++;
                    continue;
                }
            }
            String track = currentTrackOf(pos, speaker);
            if (track == null) {
                // 名字一时查不到（名单正在重拉、方块实体那份被重置）**不等于歌没了**：
                // 这一块还在播，就把手上这一路留着。拆掉的话要等下一份名单回来才能重建，
                // 中间那一段就是可听的空档。
                SourceGroup playing = GROUPS.get(pos);
                if (playing == null) {
                    // 本来就没有声源，也确实没有可播的东西：明确计数后跳过
                    skippedNoTrack++;
                    continue;
                }
                track = playing.track;
            }
            if (trackFile(track) == null) {
                // 本设备没有这首：向服务端要一份（多人下这首可能是别人放的）
                FileFetcher.request(track);
            }
            float amplitude = amplitude(player, pos, speaker, snapshot);
            if (!GainMixer.audible(amplitude)) {
                skippedSilent++;
                continue;
            }
            playingSeen++;
            // 起播/换歌有 1.7 秒准备时间（决策 BI ②）：锚点还没到时**照样建组并提前准备声源**，
            // 但锚点前不出声（drive 收到 suspended=true）。准备期用来读盘 / 建源，锚点一到就 play；
            // 若等到锚点才建源，准备耗时会让本机比服务端晚出声，起播后第一次对账看到落后
            // 超过 750ms 就会 SKIP_FORWARD 直接跳掉一段。
            boolean awaitingStart = snapshot != null && snapshot.msUntilStart(now) > 0L;
            if (awaitingStart) {
                skippedStarting++;
            }
            // 已播位置：**只认快照**（快照 + 本设备时钟累加）。等不到快照（等待超时兜底）才从 0 起；
            // 快照晚到不会主动改现有声源，偏差由后续 5 秒对账纠正。
            long elapsedMs = snapshot != null ? snapshot.elapsedMs(now) : 0L;
            long serverDurationMs = snapshot != null ? snapshot.durationMs : 0L;
            PlayMode mode = snapshot != null ? snapshot.mode : speaker.getMode();
            live.add(new SourceRegistry.Live(pos, track));
            pending.put(pos, new Pending(elapsedMs, serverDurationMs,
                mode == PlayMode.REPEAT_ONE, amplitude, awaitingStart));
        }

        // 一块一个组、曲目没变不重建、这一 tick 不播了就丢——三条规则都在 SourceRegistry 里
        applyPlan(SourceRegistry.reconcile(live, tracksOf(GROUPS)));

        List<SourceGroup> running = new ArrayList<SourceGroup>(live.size());
        for (SourceRegistry.Live item : live) {
            // applyPlan 之后这一块必然有组；没有就是 reconcile 与 applyPlan 对不上了
            SourceGroup group = GROUPS.get(item.pos);
            Pending numbers = pending.get(item.pos);
            // 对账判了 RESTART 之后、建源消费掉之前，以那次算出的目标为准（快照那份是旧的，
            // 直接写 elapsedMs 会把刚判出的跳转目标冲掉）
            group.elapsedMs = group.effectiveElapsedMs(numbers.elapsedMs, now);
            group.lastWorldTick = now;
            group.serverDurationMs = numbers.serverDurationMs;
            group.repeatOne = numbers.repeatOne;
            group.amplitude = numbers.amplitude;
            group.awaitingStart = numbers.awaitingStart;
            running.add(group);
            requestSync(item.pos, now);
            spawnNotes(minecraft, item.pos);
        }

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
            PlaybackDriver.drive(backend, group, gains[i], escSuspended || group.awaitingStart);
        }
        // 驱动之后才看：打开失败是这一 tick 的驱动里发生的
        notifyOpenFailures();

        // 诊断：有方块在播、却一个组都没建起来——这是"点了播放没声音且日志空白"的唯一形态，
        // 每 40 tick 最多一行，避免刷屏
        // 起播等待期内没有源是**正常现象**，不能报成故障
        if (playingSeen > 0 && GROUPS.isEmpty() && skippedStarting == 0
            && now - lastEmptyDiagTick >= DIAG_INTERVAL) {
            lastEmptyDiagTick = now;
            Log.warn("有 " + playingSeen + " 块在播但没有建声源："
                + "无曲目名 " + skippedNoTrack + " 块、振幅为 0 " + skippedSilent + " 块、Esc 挂起/等快照 "
                + skippedSuspended + " 块；"
                + "扫描到方块 " + SPEAKERS.size() + " 块");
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
    private static void notifyOpenFailures() {
        for (SourceGroup group : GROUPS.values()) {
            String reason = group.openFailureReason;
            if (reason == null) {
                continue;
            }
            if (!OpenFailureNotice.firstTime(group.track, reason)) {
                continue;
            }
            Minecraft minecraft = Minecraft.getMinecraft();
            if (minecraft == null || minecraft.player == null) {
                continue;
            }
            minecraft.player.sendMessage(new TextComponentString(Explainstone.CHAT_PREFIX
                + GuiText.format("msg.explainstone.playback.open_failed", group.track, reason)));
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
            SourceGroup stale = GROUPS.remove(pos);
            forgetSyncState(pos);
            if (stale != null) {
                stale.dispose();
            }
        }
        for (SourceRegistry.Live item : plan.replace) {
            SourceGroup old = GROUPS.remove(item.pos);
            forgetSyncState(item.pos);
            if (old != null) {
                old.dispose();
            }
            GROUPS.put(item.pos, new SourceGroup(item.pos, item.track));
        }
        for (SourceRegistry.Live item : plan.create) {
            forgetSyncState(item.pos);
            GROUPS.put(item.pos, new SourceGroup(item.pos, item.track));
        }
    }

    /** 丢掉一个位置的同步排期 / 序号 / 请求发出时刻（组被丢弃、替换或重建时）。 */
    private static void forgetSyncState(BlockPos pos) {
        SYNC_NEXT_AT.remove(pos);
        SYNC_SENT_AT.remove(pos);
        SYNC_SEQ.remove(pos);
    }

    // ------------------------------------------------------------------ 5 秒对账

    /** 这个方块自己那一路流；不在播返回 null。 */
    private static SourceGroup groupAt(BlockPos pos) {
        return GROUPS.get(pos);
    }

    /** 每 5 秒问一次服务端"这首该在播到哪"（决策 W 的兜底那条腿）。 */
    private static void requestSync(BlockPos pos, long now) {
        SourceGroup group = groupAt(pos);
        if (group == null || group.audio == null || group.awaitingStart) {
            return;
        }
        Long next = SYNC_NEXT_AT.get(pos);
        if (next == null) {
            // 新一组声源：第一次对账排到出声后 5 秒。刚起播时服务端时间轴可能还在追帧 /
            // 本机刚打开声源，立刻对账会把瞬态差异当成真实落后直接跳段。
            SYNC_NEXT_AT.put(pos, now + SYNC_INTERVAL_TICKS);
            return;
        }
        if (now < next.longValue()) {
            return;
        }
        SYNC_NEXT_AT.put(pos, now + SYNC_INTERVAL_TICKS);
        Integer previous = SYNC_SEQ.get(pos);
        int seq = (previous == null ? 0 : previous.intValue()) + 1;
        SYNC_SEQ.put(pos, seq);
        SYNC_SENT_AT.put(pos, now);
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
        Integer seq = SYNC_SEQ.get(pos);
        if (seq == null || seq.intValue() != message.seq()) {
            return; // 过期回包：网络抖动时前一次可能比后一次晚到
        }
        SourceGroup group = groupAt(pos);
        if (group == null || group.audio == null) {
            return; // 还没建源：起播等待期里不要乱动
        }
        Minecraft minecraft = Minecraft.getMinecraft();
        long now = minecraft.world == null ? 0L : minecraft.world.getTotalWorldTime();
        // 包年龄只用本设备往返时间估：不能拿本设备 tick 去减服务端包的 serverTick——
        // 两端世界 tick 是两套时钟，追帧 / 暂停恢复 / 掉帧后的偏移会被限幅成 +20 tick（+1000ms），
        // 目标凭空提前 1 秒，起播后第一次对账就 SKIP_FORWARD 跳掉一段。
        Long sentAt = SYNC_SENT_AT.get(pos);
        long age = sentAt == null ? 0L : syncAgeTicks(sentAt.longValue(), now);
        long target = message.state() == PlaybackState.PLAYING
            ? message.elapsedMs() + age * 50L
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
            group.pendingSkipMs += plan.skipMs();
            return;
        }
        group.dispose();
        // 目标记在 group 上，等下一次建源消费（tickGroups 每 tick 从快照重算 elapsedMs，
        // 只写 elapsedMs 会被下一 tick 冲掉）
        group.requestSeek(target, now);
        group.elapsedMs = target;
    }

    /**
     * 对账回包的包年龄（tick）：只用本设备时钟量"请求发出 → 回包到达"的往返，取一半
     * （服务端在往返中段算出 elapsed）。两端世界 tick 不参与相减，不受 tick 偏移影响。
     */
    static long syncAgeTicks(long sentAtTick, long nowTick) {
        long rttTicks = Math.max(0L, nowTick - sentAtTick);
        long half = (rttTicks + 1L) / 2L;
        return Math.min(SYNC_MAX_AGE_TICKS, half);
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
        for (SourceGroup group : GROUPS.values()) {
            if (track.equals(group.track)) {
                group.analysis = null;
                group.analysisKey = null;
            }
        }
    }

    /** 整表分析缓存作废（reload / 换服）：所有在播组下一 tick 按当前文件重新查摘要。 */
    static void onTrackAnalysisCleared() {
        for (SourceGroup group : GROUPS.values()) {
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

    /** 每块方块的"上次请求快照"的 tick，避免每 tick 都发。 */
    private static final Map<BlockPos, Long> STATE_REQUESTED_AT =
        new ConcurrentHashMap<BlockPos, Long>();

    private static void requestStateThrottled(BlockPos pos, long now) {
        Long last = STATE_REQUESTED_AT.get(pos);
        if (last != null && now - last < 40L) {
            return;
        }
        STATE_REQUESTED_AT.put(pos, now);
        ModNetwork.sendToServer(PacketSpeakerAction.requestState(pos));
    }

    /**
     * 开始等这块的快照（已经有截止时间就不动它）。
     *
     * <p>Esc 恢复（{@code RESUME_PENDING.put(…)}）与"没有快照"共用同一张表：两者的意思都是
     * "暂时不知道播到哪，别急着建源"。
     */
    private static void armSnapshotWait(BlockPos pos, long now) {
        if (!RESUME_PENDING.containsKey(pos)) {
            RESUME_PENDING.put(pos, now + RESUME_TIMEOUT_TICKS);
        }
    }

    /**
     * 还在等这块的快照吗。
     *
     * <p>截止 tick 之前返回 true（这一轮不建源、不出声）；超时后返回 false 并**把标记置成 -1**
     * （别再 arm）——否则每 tick 都会重新开始等，这一块就不在 live 里，组会被 drop 掉，
     * 变成"永远不出声"。服务端一直不回包时退回"从 0 起播"，不能永久静音。
     */
    private static boolean waitingForSnapshot(BlockPos pos, long now) {
        Long until = RESUME_PENDING.get(pos);
        if (until == null || until.longValue() <= 0L) {
            return false;
        }
        if (now < until.longValue()) {
            return true;
        }
        RESUME_PENDING.put(pos, Long.valueOf(-1L));
        return false;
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