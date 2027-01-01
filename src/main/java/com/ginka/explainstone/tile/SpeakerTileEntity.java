package com.ginka.explainstone.tile;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;

import com.ginka.explainstone.block.SpeakerBlock;
import com.ginka.explainstone.logic.TrackListLimits;
import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketSpeakerState;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.playback.PlaybackTimeline;
import com.ginka.explainstone.speaker.PlayMode;
import com.ginka.explainstone.util.Log;

import net.minecraft.block.state.IBlockState;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.play.server.SPacketUpdateTileEntity;
import net.minecraft.tileentity.TileEntity;

/**
 * 讲解石 / 颂美铃共用的方块实体。广播发信器（6.1.0）只是装饰品，没有方块实体、不用这个类。
 *
 * <p>字段分两组（见 PLAN 3.4）：
 * <ul>
 *   <li><b>配置</b>：{@code Tracks}（勾选的曲目列表）、{@code ListVersion}、{@code Volume}、{@code AudibleRange}、{@code Mode}、{@code Current}（放到列表第几首）、{@code Configured}、{@code LastOperator}</li>
 *   <li><b>播放状态</b>：{@code State}、{@code ElapsedMs}、{@code DurationMs}、{@code Anchor}（三态 + 已播基准 + 锚点 + 时长；没有 {@code Paused} 键，读端也不猜）</li>
 * </ul>
 * 时间轴整段交给 {@link PlaybackTimeline}（三态 + 锚点 + 已播基准），
 * **暂停保留进度**（决策 Q）。是否"正在发声"仍写在 blockstate 的 {@code playing} 里——
 * 它是给渲染与红石看的，状态机才是真相；两者由 {@code setPlaying} 一起写。
 *
 * <p><b>缺键取默认值</b>（PLAN 1.5 约束 2）：这是健壮性，不是兼容——任何键读不到就用默认值、
 * 不抛异常。**不认 0.x 的存档布局**：没有 {@code Tracks} 就是空列表，不从早期版本的单曲目
 * 字段升级，也不猜任何旧键（§4.9）。
 */
public class SpeakerTileEntity extends TileEntity {

    public static final int VOLUME_MIN = 0;
    public static final int VOLUME_MAX = 100;
    public static final int VOLUME_DEFAULT = 100;
    public static final int RANGE_MIN = 8;
    public static final int RANGE_MAX = 48;
    public static final int RANGE_DEFAULT = 32;
    /** 勾选曲目数上限，同时兜住 NBT / 网络包的大小。 */
    public static final int MAX_TRACKS = TrackListLimits.MAX_TRACKS;
    /**
     * 上报时长的合法区间（tick）。
     *
     * <p>下限取 **1 tick**，只拦 0 / 负数：客户端按 {@code Math.round(秒 × 20)} 上报，短试听
     * （如 0.9 秒 → 18 tick）不该被直接丢掉。目录内曲名最终以索引里的时长（{@code TrackEntry}
     * 最小 1000ms，即 20 tick）为准，{@code TimelineTicker} 每拍按索引值对齐；1 tick 只会短暂
     * 出现在列表外名字 / 服务端读不出文件时的首报兜底上，Ticker 下一拍就按该值判曲末，不会空转。
     */
    public static final int DURATION_MIN_TICKS = 1;
    public static final int DURATION_MAX_TICKS = 20 * 60 * 30;

    private final List<String> tracks = new ArrayList<String>();
    /**
     * 列表版本：内容真的变了才 +1。客户端拿快照里的版本与自己那份比，
     * 不同就按 {@code PacketSpeakerList} 拉一次名单——不再让每份快照都拖着一整份名字。
     *
     * <p>存进 NBT：服务端重启后接着往上递增，不会出现"重启后版本回到 1、客户端同版本不重拉"
     * 而显示旧名单的情况。
     */
    private int listVersion = 1;
    /**
     * 列表版本读端上限：手改 NBT 把 {@code ListVersion} 写成 Integer.MAX_VALUE 后 {@code ++}
     * 会溢出成负数，而负版本经 {@link PacketSpeakerState} 读端夹成 0，客户端就再也不会重拉名单。
     * 读端夹到 [1, LIST_VERSION_MAX]，递增到顶回卷到 1（仍是变化后的版本号，客户端照样重拉）。
     */
    public static final int LIST_VERSION_MAX = 1_000_000_000;
    private int volume = VOLUME_DEFAULT;
    private int audibleRange = RANGE_DEFAULT;
    private PlayMode mode = PlayMode.SEQUENCE;
    /** 播放列表里的当前位置（索引）；列表为空时无意义。对应 NBT 键 {@code Current}。 */
    private int currentIndex;
    /**
     * 时间轴：三态 + 已播基准 + 锚点 + 时长（决策 Q）。
     *
     * <p>它同时是**服务端唯一裁决者**（曲末推进看它）与**客户端渲染来源**（收到同步后用它
     * 换算到本设备时钟）。0.7.x 那套 {@code startTick/paused/durationTicks/localStartTick} 四个字段
     * 各自为政，正是"进度条在走、没声音"的温床。
     */
    private PlaybackTimeline timeline = new PlaybackTimeline();
    /** 玩家是否动过配置。未配置的方块在开界面时会套用客户端"上次设置"的值。 */
    private boolean configured;
    /**
     * 最后一个动了这个方块的人（玩家名，空 = 没人动过 / 旧存档）。
     *
     * <p>现在会填。**只用于显示**——状态行的「由 X 暂停」、`/es status` 的归属，以及将来
     * 冲突提示（"你改的时候 A 也在改"）。**不参与任何权限判断**：8 格内任何玩家都能操作，
     * 这一条没有变。
     *
     * <p>存进 NBT：重启之后「谁暂停的」还答得出来。旧存档没有这个键 → 空串，不是什么要迁移的东西。
     */
    private String lastOperator = "";

    // ------------------------------------------------------------------ 操作者

    /** 最后一个操作这个方块的玩家名；空串 = 不知道（旧存档 / 没人动过）。 */
    public String lastOperator() {
        return lastOperator;
    }

    /**
     * 记下这次是谁动的。传 null/空等于"不知道"，不会写成 "null"。
     *
     * <p>只在**动作类**操作里调（见 {@code PacketSpeakerAction}）：上报时长和要快照不算"动过"，
     * 否则"谁最后碰了它"会被每隔几秒就来的对账请求刷成一个只是站在旁边听的人。
     */
    public void setLastOperator(String name) {
        String safe = normalizeOperator(name);
        if (!safe.equals(lastOperator)) {
            // 只改字段，随后由 sync 广播：同值 setter 与提前 return 的分支不会自己 sync
            // （例如同值 SET_VOLUME 改了「由 X」却不改音量），所以操作者变化必须在这里收口。
            // 普通改值动作会因此多一次很小的状态快照，换来的是任何分支都不会漏推操作者。
            lastOperator = safe;
            sync();
        }
    }

    /**
     * 操作者名称的唯一归一化口径：去首尾空白并截到 32 字符。写入（{@link #setLastOperator}）与
     * 读盘（{@link #readFromNBT}）共用——读端直接赋值会让手改 NBT 的超长名字经
     * {@link PacketSpeakerState#toBytes} 的 writeUTF8String 抛出（AUD-G-2）。
     */
    private static String normalizeOperator(String name) {
        String safe = name == null ? "" : name.trim();
        if (safe.length() > 32) {
            safe = safe.substring(0, 32);
        }
        return safe;
    }

    // ------------------------------------------------------------------ 曲目列表

    public List<String> tracks() {
        return Collections.unmodifiableList(tracks);
    }

    public boolean hasTracks() {
        return !tracks.isEmpty();
    }

    /**
     * 整份替换勾选列表。客户端把最终结果算好发上来——全选、反选、单点切换都是
     * "客户端算、服务端存"，服务端不必知道客户端目录里有什么。
     *
     * <p><b>进度怎么处理</b>：按**曲名**判断，不按下标。
     * <ul>
     *   <li>当前这首还在新列表里 → 按名字重新定位下标，进度保留
     *       （删掉它前面的曲目只会让下标变，不该让歌从中间开始）；</li>
     *   <li>当前这首被删掉、或列表被清空 → **进度作废**：回到列表头、`STOPPED`、时长归零。
     *       否则删掉 A 再塞一首 B，B 会从 A 播到的位置开始。</li>
     * </ul>
     * `PLAY` 每次都自带列表，所以"列表没变"必须走保留分支，不能一律重置。
     */
    public void setTracks(Collection<String> names) {
        applyTracks(names);
        configured = true;
        sync();
    }

    /**
     * 「提交并播放」（U21）：整份替换列表，并**从第一首开头**起播。
     *
     * <p><b>为什么要在方块实体里合成一个方法</b>：调用方若分两次写（{@code setTracks} 然后
     * {@code startTrack}），中间会各广播一次快照——客户端可能先收到"列表换了但还在停着"，
     * 再收到"在播"；多人下更糟：两次 sync 之间别的玩家界面会闪一下。这里把"换列表 + 下标归零
     * + 时间轴从头"写成一个方法，只同步一次，服务端也不存在中间态。
     *
     * <p><b>下标为什么强制归零</b>：{@link #setTracks} 的规矩是"当前这首还在新列表里就保留进度"
     * （删掉它前面的曲目不该让歌从头开始）。但「提交并播放」的语义是玩家明确要求"重新来一遍"，
     * 保留进度反而违背按钮本身的意思。
     *
     * <p>时长归零是必须的：上一首的 {@code durationMs} 若留着，Ticker 会拿它判曲末，
     * 新的第一首还没测出时长就可能被判"已经播完"而直接跳走。
     */
    public void setTracksAndPlay(Collection<String> names, long now) {
        applyTracks(names);
        configured = true;
        currentIndex = 0;
        timeline.stop();
        timeline.setDurationMs(0L);
        timeline.play(now);
        sync();
    }

    /**
     * {@link #setTracks} 与 {@link #setTracksAndPlay} 共用的那一半：只改列表与下标，
     * 不碰 {@code configured}，也不同步——同步的时机由调用方决定（一次还是两次）。
     */
    private void applyTracks(Collection<String> names) {
        String previous = currentTrack();
        List<String> before = new ArrayList<String>(tracks);
        tracks.clear();
        if (names != null) {
            // LinkedHashSet 去重且保序：顺序就是播放顺序
            LinkedHashSet<String> unique = new LinkedHashSet<String>();
            for (String name : names) {
                String safe = sanitizeTrackName(name);
                if (safe != null) {
                    unique.add(safe);
                }
                if (unique.size() >= MAX_TRACKS) {
                    break;
                }
            }
            tracks.addAll(unique);
        }
        if (tracks.isEmpty()) {
            currentIndex = 0;
            resetProgress();
        } else {
            int keep = previous == null ? -1 : tracks.indexOf(previous);
            if (keep >= 0) {
                currentIndex = keep;
            } else {
                currentIndex = 0;
                resetProgress();
            }
        }
        // 内容真变了才换版本：PLAY 每次都自带列表、SET_TRACKS 也可能提交同一份，
        // 无条件递增会让客户端白拉一遍几百首的名字。
        // 名单不再在 sync 里主动推给附近所有玩家（那会把一条改名单的包放大成 N 份 ~98 KB）；
        // 客户端收到随后的状态快照发现版本不同，会按版本自己发 REQUEST_LIST 拉取。
        if (!tracks.equals(before)) {
            // 到顶回卷到 1：绝不能溢出成负版本（负版本会被读端夹成 0，客户端永不重拉名单）
            listVersion = listVersion >= LIST_VERSION_MAX ? 1 : listVersion + 1;
        }
    }

    /** 当前列表版本；{@link #applyTracks} 只在内容变化时递增。0 不会被用（初始为 1）。 */
    public int listVersion() {
        return listVersion;
    }

    /** 进度作废：停止 + 清时长。换曲目（推进）与列表变更都走这里，语义只有一条"从头"。 */
    private void resetProgress() {
        timeline.stop();
        timeline.setDurationMs(0L);
    }

    /** 当前该播的文件名；列表为空返回 null。 */
    public String currentTrack() {
        if (tracks.isEmpty()) {
            return null;
        }
        return tracks.get(clampIndex(currentIndex));
    }

    /**
     * 一首播完：按模式选下一首，并把时间轴挪到 {@code now}（时长归零，等客户端重新上报）。
     *
     * <p>把"推进"与"起新时间轴"合成一次写：分成两次的话，每次 {@code sync()} 都要序列化整份
     * NBT（最多 256 个曲目名）并广播给周围玩家，换一首歌能连发三四次。
     *
     * @return true 表示还要继续播（已换到下一首）；false 表示列表放完了，由调用方收尾
     */
    public boolean advanceAndBegin(long now) {
        boolean more = advanceInternal();
        if (more) {
            timeline.selectTrack(currentIndex, now);
            timeline.setDurationMs(0L);
            timeline.play(now);
            sync();
        }
        // 列表放完（more == false）时**不在这里 sync**：advanceInternal 已把 currentIndex 归 0，
        // 而此时时间轴还是 PLAYING/旧时长 + 旧进度，广播出去就是一份"PLAYING/current=0/已到曲末"
        // 的矛盾快照（AUD-G-1）。放完由调用方调 {@link #finishPlaylist()} 一次写成 STOPPED。
        return more;
    }

    /** 列表放完的收尾：位置归零、清时间轴、退出暂停态。一次 sync。 */
    public void finishPlaylist() {
        this.currentIndex = 0;
        timeline.stop();
        sync();
    }

    /** 推进逻辑本体，不负责同步；由 {@link #advanceAndBegin(long)} 统一收口。 */
    private boolean advanceInternal() {
        if (tracks.isEmpty()) {
            return false;
        }
        switch (mode) {
            case REPEAT_ONE:
                return true;
            case SEQUENCE:
            default:
                int next = clampIndex(currentIndex) + 1;
                if (next >= tracks.size()) {
                    currentIndex = 0;
                    return false;
                }
                currentIndex = next;
                return true;
        }
    }

    // ------------------------------------------------------------------ 音量 / 范围 / 模式

    public int getVolume() {
        return volume;
    }

    public void setVolume(int value) {
        int next = clamp(value, VOLUME_MIN, VOLUME_MAX);
        if (next == this.volume) {
            // 值没变就不算配置变化，也不广播（客户端重发同值不该换来一次状态快照）
            return;
        }
        this.volume = next;
        configured = true;
        sync();
    }

    public int getAudibleRange() {
        return audibleRange;
    }

    public void setAudibleRange(int value) {
        int next = clamp(value, RANGE_MIN, RANGE_MAX);
        if (next == this.audibleRange) {
            return;
        }
        this.audibleRange = next;
        configured = true;
        sync();
    }

    public PlayMode getMode() {
        return mode;
    }

    public void setMode(PlayMode mode) {
        // 只有两个值，进来的必然是其中之一；null 兜底成顺序播放
        PlayMode next = mode == null ? PlayMode.SEQUENCE : mode;
        if (next == this.mode) {
            return;
        }
        this.mode = next;
        configured = true;
        sync();
    }

    // ------------------------------------------------------------------ 播放状态

    public PlaybackState state() {
        return timeline.state();
    }

    /** 当前曲目在列表里的序号（对账回包要用它判断"是不是同一首"）。 */
    public int currentIndex() {
        return currentIndex;
    }

    // ------------------------------------------------------------------ 时间轴

    /** 时间轴锚点（服务端世界时间）；0 = 没有锚点。Ticker 用它判"时间轴有没有在走"。 */
    public long anchorTick() {
        return timeline.anchorTick();
    }

    /** 时长（毫秒）；0 = 还不知道（等客户端解完上报）。 */
    public long durationMs() {
        return timeline.durationMs();
    }

    /** 已播毫秒（本设备时钟；客户端在收到同步后由基准锚定）。 */
    public long elapsedMs(long now) {
        return timeline.elapsedAt(now);
    }

    /**
     * 播放 / 续播。
     *
     * <p><b>幂等</b>：已经在播时什么都不做（界面已经没有"从头播放"，要重头请先停止）。
     * 暂停态**从暂停点继续**——（决策 Q）。
     */
    public void play(long now) {
        timeline.play(now);
        sync();
    }

    /**
     * 暂停：不出声，**保留进度**（决策 M）：把"现在"冻进已播基准，续播从暂停点继续。
     *
     * <p>注意别被 0.7.x 的旧行为带偏：那时候 A1 不能 seek，暂停只能"停止发声 + 记住列表位置"，
     * 所以续播必然回到曲首。现在源是我们自己的（A3），暂停可以真暂停，进度没有任何理由丢。
     */
    public void pause(long now) {
        timeline.pause(now);
        sync();
    }

    /** 停止：进度归零、回到列表第一首。 */
    public void stop(long now) {
        timeline.stop();
        currentIndex = 0;
        sync();
    }

    /** 从这一首的开头开始（换歌 / 单曲循环 / 停止态按播放）。 */
    public void startTrack(long now) {
        timeline.stop();
        timeline.setDurationMs(0L);
        timeline.play(now);
        sync();
    }

    /**
     * 同一首重播（{@code REPEAT_ONE}）：进度归零，保留已测出的时长。
     *
     * <p>方块状态没变（一直 PLAYING），所以不走整份 {@code sync()} 的 {@code notifyBlockUpdate}——
     * 单曲循环每绕一圈都重发方块更新包没有意义；只标脏（新锚点要随 NBT 存盘）并把新快照经
     * 状态通道推给附近听者（没人在范围内就一个包都不发）。
     */
    public void restartTimeline(long now) {
        timeline.seekTo(0L, now);
        markDirty();
        if (world != null && !world.isRemote) {
            broadcastState();
        }
    }

    /**
     * 客户端时长上报的方块层兜底：**只认第一个有效值**，之后不再覆盖（不朝长改、也不朝短改）。
     *
     * <p>服务端能从 `store/&lt;id&gt;.ogg` 页头算时长时走 {@link #applyKnownDuration(int)}，
     * 那条路的值来自磁盘（可信）；本方法只给列表外名字 / 服务端读不出文件时的方块级兜底用
     * （值不写全局索引，见 {@code CatalogStore.syncDurationFromFile}）。
     * 值域兜底：上报来自客户端，坏客户端能把时长写成 1 tick（每 0.5 秒换歌）或天文数字。
     *
     * <p>为什么不能"只朝更长修正"：那等于把时长永久交给第一个伪造者——任何站在 48 格内的玩家
     * 都能把曲目一路顶到 30 分钟上限，全服顺序播放跟着被拉长。
     */
    public void reportDuration(int ticks) {
        if (ticks < DURATION_MIN_TICKS || ticks > DURATION_MAX_TICKS) {
            return;
        }
        if (timeline.durationMs() > 0L) {
            return;
        }
        timeline.setDurationMs(ticks * PlaybackTimeline.MILLIS_PER_TICK);
        sync();
    }

    /**
     * 应用服务端从曲目文件页头算出的权威时长（可向上或向下修正本方块已记的值）。
     *
     * <p>只由服务端内部调用（{@code PacketSpeakerAction} / {@code TimelineTicker}），参数不是
     * 客户端原样上报的数；与 {@link #reportDuration(int)} 分开，避免把"允许覆盖"的口子开给上报路径。
     */
    public void applyKnownDuration(int ticks) {
        if (ticks < DURATION_MIN_TICKS || ticks > DURATION_MAX_TICKS) {
            return;
        }
        long incoming = ticks * PlaybackTimeline.MILLIS_PER_TICK;
        long current = timeline.durationMs();
        if (current == incoming) {
            return;
        }
        timeline.setDurationMs(incoming);
        if (current > 0L) {
            Log.debug("duration corrected on tile pos=" + pos + " name="
                + currentTrack() + " " + current + "ms -> " + incoming + "ms");
        }
        sync();
    }


    private boolean isClientSide() {
        return world != null && world.isRemote;
    }

    // ------------------------------------------------------------------ 同步

    /**
     * 写入后调用：标记脏（存档用）+ 通知附近客户端（界面与客户端音量用）。
     * 只在服务端发通知，客户端调 {@code notifyBlockUpdate} 没有意义。
     *
     * <p><b>名单不在这里推</b>：快照只带 {@code listVersion}，客户端发现版本比手上的新，
     * 会自己发一条 {@code REQUEST_LIST} 按 24 KB 分批拉取（每玩家还有响应额度）。
     * 在这里主动推的话，一个人改一次名单就会给 64 格内每个玩家各推一份完整名单——
     * 一条 ~98 KB 的包变成 N 份，反复改就是每 tick 数 MB 的出站放大。
     */
    protected void sync() {
        markDirty();
        if (world != null && !world.isRemote) {
            IBlockState state = world.getBlockState(pos);
            world.notifyBlockUpdate(pos, state, state, 3);
            // 方块实体的 NBT 同步在这台机器上出现过"整份状态被重置"（见 D.21），
            // 所以状态另走一条自己的通道推给客户端：播不播、播哪首、播到哪，都以它为准。
            broadcastState();
        }
    }

    /** 组装一份状态快照（服务端用）。 */
    public PacketSpeakerState statePacket() {
        long now = world == null ? 0L : world.getTotalWorldTime();
        // 方块可能已经不在（实体被替换 / 被打掉的瞬间）：读 blockstate 前必须先确认它还是讲解石，
        // 否则 getValue 会直接抛 IllegalArgumentException
        IBlockState state = world == null ? null : world.getBlockState(pos);
        boolean playing = state != null && state.getBlock() instanceof SpeakerBlock
            && state.getValue(SpeakerBlock.PLAYING).booleanValue();
        return new PacketSpeakerState(pos, timeline.state(), playing,
            timeline.elapsedAt(now), timeline.durationMs(), currentIndex,
            volume, audibleRange, (byte) mode.ordinal(),
            // 名单不跟着快照走，只带版本与条数（见 PacketSpeakerList）
            listVersion, tracks.size(),
            // 发包瞬间的服务端世界时间：客户端据它估"包在路上多久"，把起播点往前补
            world == null ? 0L : now,
            // 时间轴锚点：客户端据此算"还有多久才该出声"（决策 BI ②，起播留 1.7 秒准备）
            timeline.anchorTick(),
            // 最后一个操作者：状态行显示「由 X 暂停」。只显示，不做权限判定
            lastOperator);
    }

    /** 把当前状态推给附近客户端（不写存档、不动 blockstate）。 */
    public void broadcastState() {
        if (world == null || world.isRemote) {
            return;
        }
        ModNetwork.broadcastSpeakerState(world, pos, statePacket());
    }

    @Override
    public NBTTagCompound writeToNBT(NBTTagCompound compound) {
        super.writeToNBT(compound);
        NBTTagList list = new NBTTagList();
        for (String track : tracks) {
            list.appendTag(new NBTTagString(track));
        }
        compound.setTag("Tracks", list);
        compound.setInteger("ListVersion", listVersion);
        compound.setInteger("Volume", volume);
        compound.setInteger("AudibleRange", audibleRange);
        compound.setString("Mode", mode.getId());
        compound.setInteger("Current", currentIndex);
        compound.setBoolean("Configured", configured);
        if (!lastOperator.isEmpty()) {
            compound.setString("LastOperator", lastOperator);
        }

        PlaybackState state = timeline.state();
        compound.setInteger("State", state.ordinal());
        compound.setLong("ElapsedMs", timeline.baseElapsedMs());
        compound.setLong("DurationMs", timeline.durationMs());
        // 播放锚点（服务端世界时间）。0 = 没有锚点。这是**我们自己的键**，
        // 与 0.7.x 的 StartTick 无关——不做兼容，所以连名字都不用沿用。
        compound.setLong("Anchor",
            state == PlaybackState.PLAYING ? Math.max(1L, timeline.anchorTick()) : 0L);
        return compound;
    }

    @Override
    public void readFromNBT(NBTTagCompound compound) {
        super.readFromNBT(compound);
        tracks.clear();
        if (compound.hasKey("Tracks")) {
            NBTTagList list = compound.getTagList("Tracks", 8);
            // **读端也守 MAX_TRACKS 与去重**：这两道上限原本只在写入路径（applyTracks）上生效，
            // 手改 / 拼错的 NBT 能塞进任意条数与重复名，之后 writeToNBT 与名单包都会照着它展开。
            int count = Math.min(list.tagCount(), MAX_TRACKS);
            for (int i = 0; i < count; i++) {
                String safe = sanitizeTrackName(list.getStringTagAt(i));
                if (safe != null && !tracks.contains(safe)) {
                    tracks.add(safe);
                }
            }
        }
        // **不做旧存档兼容**（用户 2026-11-25 决定）：没有 Tracks 就是空列表，
        // 不认单个 Track 字段，也不猜任何旧键。玩家的操作路径是重新勾一次。
        volume = clamp(compound.hasKey("Volume") ? compound.getInteger("Volume") : VOLUME_DEFAULT,
            VOLUME_MIN, VOLUME_MAX);
        audibleRange = clamp(
            compound.hasKey("AudibleRange") ? compound.getInteger("AudibleRange") : RANGE_DEFAULT,
            RANGE_MIN, RANGE_MAX);
        mode = PlayMode.byId(compound.getString("Mode"));
        currentIndex = compound.hasKey("Current") ? compound.getInteger("Current") : 0;
        currentIndex = tracks.isEmpty() ? 0 : Math.max(0, Math.min(tracks.size() - 1, currentIndex));
        // 旧存档没有这个键 → 1（第一次变化后就会递增到 2）；手改的极大版本号夹到上限，
        // 否则后续 ++ 溢出为负、客户端永不重拉名单（AUD-G-2）
        listVersion = Math.max(1, Math.min(LIST_VERSION_MAX, compound.getInteger("ListVersion")));
        configured = compound.getBoolean("Configured");
        // 旧存档没有这个键 → 空串（不知道谁动的），不是要迁移的东西；
        // 与写入端共用同一套截断（trim + 32 字符），超长名字不能照单全收（AUD-G-2）
        lastOperator = normalizeOperator(compound.getString("LastOperator"));

        // 没有 State 一律当停止：不猜 Paused/StartTick。宁可让方块显示"已停止"，
        // 也不要在两套语义之间做隐式转换。
        PlaybackState state = compound.hasKey("State")
            ? PlaybackState.byOrdinal(compound.getInteger("State"))
            : PlaybackState.STOPPED;

        // 时长夹到合法区间 [0, 30 分钟]：超上限的时长会让在播永远等不到曲末（AUD-G-2）
        long durationMs = clampDurationMs(compound.getLong("DurationMs"));
        long baseMs = compound.getLong("ElapsedMs");

        if (isClientSide()) {
            // **客户端不再自己算时间轴**：进度一律用服务端快照（PacketSpeakerState）。
            // 靠 `AgeMs` + 本设备时钟倒推属于"两个时钟相减"的变体，同步一晚到就算错
            // （D.21/D.28）。客户端只保留配置，不保留时钟。
            timeline = PlaybackTimeline.restore(PlaybackState.STOPPED, currentIndex, 0L, 0L, durationMs);
        } else {
            long anchorTick = compound.getLong("Anchor");
            if (state == PlaybackState.PLAYING && tracks.isEmpty()) {
                // 在播却没有可播曲目（名单为空，或被读端过滤光——例如旧存档里只有 6.2.4 起拒收的
                // Windows 保留设备名）：按坏数据降级成 STOPPED，blockstate playing 留给 Ticker 收口
                // （Ticker 遇到空列表同样会先 stop 再清 playing，读取路径不依赖 currentTrack() 非空）。
                state = PlaybackState.STOPPED;
                baseMs = 0L;
                anchorTick = PlaybackTimeline.NO_ANCHOR;
            }
            timeline = PlaybackTimeline.restore(state, currentIndex, baseMs,
                anchorTick, durationMs);
        }
    }

    /**
     * 同步给客户端的 NBT。
     *
     * <p><b>不含 {@code Tracks}</b>：名单走 {@code PacketSpeakerList}，按版本拉一次；
     * 而这条包每次 {@code sync()}（状态变化）都会发，带着满编 256 首 × 128 字符就是上百 KB。
     * 客户端不需要这份副本 —— 播放、界面、命令都读 {@code ClientSpeakerCache} 的快照。
     *
     * <p>因此客户端方块实体的 {@code tracks} **永远为空**（本方法去掉 Tracks，客户端
     * {@link #readFromNBT} 也没有别的来源），播放曲目不能退回读方块实体（AUD-G-3 / D.28）；
     * 不要把 Tracks 加回这条同步。
     */
    @Override
    public NBTTagCompound getUpdateTag() {
        NBTTagCompound tag = writeToNBT(new NBTTagCompound());
        tag.removeTag("Tracks");
        return tag;
    }

    @Override
    public SPacketUpdateTileEntity getUpdatePacket() {
        return new SPacketUpdateTileEntity(pos, 3, getUpdateTag());
    }

    /** 把一个实例的完整状态搬到另一个实例（方块实体被重建时用）。 */
    public void adoptFrom(SpeakerTileEntity other) {
        if (other == null || other == this) {
            return;
        }
        tracks.clear();
        tracks.addAll(other.tracks);
        listVersion = Math.max(listVersion, other.listVersion);
        // 换了实例：listVersion 取较大值后 sync 广播状态，客户端按版本自己拉名单
        volume = other.volume;
        audibleRange = other.audibleRange;
        mode = other.mode;
        currentIndex = other.currentIndex;
        configured = other.configured;
        // 换实体（blockstate 写入导致 setBlockState 重建 TE）时，"由 X 暂停"这一行也要跟着走，
        // 否则状态行会突然变成没有操作者。
        lastOperator = other.lastOperator;
        timeline = PlaybackTimeline.restore(other.timeline.state(), other.currentIndex,
            other.timeline.baseElapsedMs(), other.timeline.anchorTick(), other.timeline.durationMs());
        sync();
    }

    @Override
    public void onDataPacket(NetworkManager net, SPacketUpdateTileEntity packet) {
        readFromNBT(packet.getNbtCompound());
    }

    @Override
    public void handleUpdateTag(NBTTagCompound tag) {
        readFromNBT(tag);
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 校验并归一化曲目名：只允许单层文件名，必须 {@code .ogg} 结尾。
     * 不合法返回 null（调用方按"不存在"处理）。
     *
     * <p>实现在 {@link TrackNames}，纯函数、可单测；这里保留一个入口是为了不改所有调用点。
     */
    public static String sanitizeTrackName(String name) {
        return TrackNames.sanitize(name);
    }

    private int clampIndex(int index) {
        return index < 0 ? 0 : (index >= tracks.size() ? tracks.size() - 1 : index);
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    /** 读端时长限幅：0 = 未知，上限与上报/权威路径共用 {@link #DURATION_MAX_TICKS}。 */
    private static long clampDurationMs(long value) {
        long maxMs = (long) DURATION_MAX_TICKS * PlaybackTimeline.MILLIS_PER_TICK;
        if (value <= 0L) {
            return 0L;
        }
        return value > maxMs ? maxMs : value;
    }
}
