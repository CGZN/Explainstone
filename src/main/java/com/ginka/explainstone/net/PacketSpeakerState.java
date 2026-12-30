package com.ginka.explainstone.net;

import io.netty.buffer.ByteBuf;

import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.playback.PlaybackState;

import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 服务端 → 客户端的**状态快照**。
 *
 * <p><b>为什么不用方块实体的 NBT 同步</b>：日志里出现过这样一幕——
 * 服务端刚打印完「播放 … 列表 73 首」，同一秒 Ticker 就看到 `state=STOPPED`，随后客户端也变成
 * 0 首。也就是说 `notifyBlockUpdate` → `getUpdateTag` → 客户端 `readFromNBT` 这条链路在某些时序下
 * 会把整份状态**重置**（列表、状态、时长一起没）。我们查不到那条链路内部到底被谁动了手，
 * 但它显然不能作为"播放状态"的交通方式。
 *
 * <p>所以状态改由我们自己推：每次 {@code SpeakerTileEntity.sync()} 都顺手发一份紧凑快照。
 * 这份数据走我们的通道，不经过区块/方块实体的序列化，**不受那边任何重置影响**。
 *
 * <p>内容刻意做小：状态、已播、时长、**当前曲目序号**、音量、可听范围、播放模式，
 * 以及列表的**版本号与条数**。音量/范围/模式也放进来，是因为方块实体的 NBT 同步本身不可靠
 * （见下）——多人下每个客户端都读自己那份 TE 副本时，音量可能各端不同。
 *
 * <p><b>列表不随快照走</b>（{@link PacketSpeakerList}）：快照每次状态变化都广播，
 * 而列表几乎不变；满编 256 首 × 128 字符能到 ~100 KB，跟着每一份快照（每次状态变化都广播）
 * 重发既浪费带宽，也没必要。现在只带
 * {@code listVersion} + {@code trackCount}，客户端发现版本不同再单独拉。
 *
 * <p>{@code current}：没有它的话，客户端只能假设"播的是第一首"，于是第 2 首以后
 * `/es status` 显示的曲名、以及 Esc 恢复时选的曲目都会错（决策 AC 要求"连曲目名一起要"）。
 *
 * <p>{@code serverTick}（**发包瞬间的服务端世界时间**）：客户端收到时用它与本设备的 {@code tick}
 * 相减，得到**这一包在路上花了多久**，再把起播点往前补这一段——否则客户端总是比服务端"晚出发"，
 * 曲末也就总是服务端先到（实测的"没播完就切"）。
 * 注意只做**限幅补偿**（0..20 tick）：两端世界时间可能差几百 tick（踩坑 37 的"晚加入 908 tick"），
 * 无限制地相减会把进度一次性跳几十秒，所以只采信"像个正常网络延迟"的那一段。
 */
public class PacketSpeakerState implements IMessage {

    private long pos;
    private byte state;
    private boolean playing;
    private long elapsedMs;
    private long durationMs;
    /** 当前曲目在列表里的序号。没有它，客户端只能假设"播的是第一首"。 */
    private int current;
    /** 音量 0..100、可听范围 8..48、播放模式（ordinal）。 */
    private int volume;
    private int audibleRange;
    private byte mode;
    /** 发包瞬间的服务端世界时间（tick）。0 = 没带（旧包）。 */
    private long serverTick;
    /** 时间轴锚点（服务端世界时间）：客户端据此算"还要等多久才出声"（决策 BI ②）。 */
    private long anchorTick;
    /** 最后一个操作者（玩家名）。空串 = 不知道。**只用于显示**，不参与权限判定。 */
    private String operator = "";
    /**
     * 列表版本：列表每变一次由方块实体递增。客户端手上版本不同就去要
     * {@link PacketSpeakerList}，不再让快照兜着一整份名单。
     */
    private int listVersion;
    /** 列表条数。只用来把 {@code current} 夹到有效范围、以及让界面在列表到达前显示正确的首数。 */
    private int trackCount;
    /** 列表条数上限：方块实体自身 256，这里留一倍余量（防伪造包把 count 写成天文数字）。 */
    private static final int MAX_TRACKS_READ = 512;
    /** 解析时限幅的范围：与 SpeakerTileEntity 的 0..100 / 8..48 一致；范围下限放到 0 以兼容全零最小包。 */
    private static final int VOLUME_MIN_READ = 0;
    private static final int VOLUME_MAX_READ = 100;
    private static final int RANGE_MIN_READ = 0;
    private static final int RANGE_MAX_READ = 48;
    /**
     * 这份包在解析阶段就判定为畸形（原因串，null = 正常）。
     *
     * <p>畸形包**整份丢掉**，不往缓存里写半个快照：一份"列表空着、其余字段还有值"的快照会被
     * 当成"服务端说没有曲目"用下去，比没有快照更难查。丢弃的代价只是回到"等下一份"。
     */
    private String malformed;

    public PacketSpeakerState() {
    }

    public PacketSpeakerState(BlockPos pos, PlaybackState state, boolean playing,
                              long elapsedMs, long durationMs, int current,
                              int volume, int audibleRange, byte mode,
                              int listVersion, int trackCount,
                              long serverTick, long anchorTick, String operator) {
        this.pos = pos.toLong();
        this.state = (byte) state.ordinal();
        this.playing = playing;
        this.elapsedMs = elapsedMs;
        this.durationMs = durationMs;
        this.current = current;
        this.volume = volume;
        this.audibleRange = audibleRange;
        this.mode = mode;
        this.listVersion = Math.max(0, listVersion);
        this.trackCount = Math.max(0, Math.min(MAX_TRACKS_READ, trackCount));
        this.serverTick = Math.max(0L, serverTick);
        this.anchorTick = Math.max(0L, anchorTick);
        this.operator = operator == null ? "" : operator;
    }

    public BlockPos pos() {
        return BlockPos.fromLong(pos);
    }

    public PlaybackState state() {
        return PlaybackState.byOrdinal(state);
    }

    public boolean isPlaying() {
        return playing;
    }

    public long elapsedMs() {
        return elapsedMs;
    }

    public long durationMs() {
        return durationMs;
    }

    /** 当前曲目序号（已按列表条数夹过，可以直接当下标用）。 */
    public int currentIndex() {
        return trackCount <= 0 ? 0 : Math.max(0, Math.min(current, trackCount - 1));
    }

    /** 列表版本（见 {@link PacketSpeakerList}）；0 = 服务端还没给过版本。 */
    public int listVersion() {
        return listVersion;
    }


    public int volume() {
        return volume;
    }

    public int audibleRange() {
        return audibleRange;
    }

    /** 播放模式的 ordinal；越界由 {@code PlayMode.byOrdinal} 兜底成 SEQUENCE。 */
    public byte mode() {
        return mode;
    }

    /** 发包瞬间的服务端世界时间（tick）；0 = 没带。 */
    public long serverTick() {
        return serverTick;
    }

    /** 服务端时间轴的锚点；0 = 没带（旧包，按"立刻起播"处理）。 */
    public long anchorTick() {
        return anchorTick;
    }

    /** 最后一个操作者；空串 = 不知道（旧包 / 旧存档）。 */
    public String operator() {
        return operator == null ? "" : operator;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // pos(8) + state(1) + playing(1) + elapsed(8) + duration(8) + current/volume/range(12)
        // + mode(1) + listVersion(4) + trackCount(4) = 47，再加 serverTick(8) + anchorTick(8) = 63。
        // operator 用 ByteBufUtils 的 **varint 长度前缀**（1–2 字节：它只允许 2 字节以内的 varint）
        // + UTF-8 正文，空串也要占 1 字节，
        // 所以最小合法长度是 **64**。别按 4 字节前缀算成 67——那会把"上一次操作者未知"的
        // 正常快照整份丢掉。
        if (buffer.readableBytes() < 64) {
            malformed = "字段不足（" + buffer.readableBytes() + " 字节）";
            return;
        }
        pos = buffer.readLong();
        state = buffer.readByte();
        playing = buffer.readBoolean();
        elapsedMs = clampTime(buffer.readLong());
        durationMs = clampTime(buffer.readLong());
        current = buffer.readInt();
        volume = clampInt(buffer.readInt(), VOLUME_MIN_READ, VOLUME_MAX_READ);
        audibleRange = clampInt(buffer.readInt(), RANGE_MIN_READ, RANGE_MAX_READ);
        mode = buffer.readByte();
        listVersion = Math.max(0, buffer.readInt());
        trackCount = buffer.readInt();
        // 条数只用于夹 current，不分配数组：但越界仍然整份作废，
        // 因为"服务端说 999999 首"说明这份包已经不可信了
        if (trackCount < 0 || trackCount > MAX_TRACKS_READ) {
            malformed = "列表条数 " + trackCount;
            trackCount = 0;
            return;
        }
        serverTick = Math.max(0L, buffer.readLong());
        anchorTick = Math.max(0L, buffer.readLong());
        try {
            operator = TrackNames.displaySafe(ByteBufUtils.readUTF8String(buffer));
        } catch (RuntimeException e) {
            // 长度前缀坏了 = 这份包已经不可信：整份丢掉，等下一拍
            malformed = "operator 读不出来";
            return;
        }
    }

    /** 时间字段限幅：0 = 未知，最大 30 分钟（与 TrackEntry 一致），负值与极值都不能溢出（G9-I7）。 */
    private static long clampTime(long value) {
        if (value <= 0L) {
            return 0L;
        }
        return Math.min(value, TrackEntry.MAX_DURATION_MS);
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    /** 解析阶段判定为畸形的原因；null = 正常。畸形包由客户端入口（ClientPackets）整份丢弃。 */
    public String malformed() {
        return malformed;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeLong(pos);
        buffer.writeByte(state);
        buffer.writeBoolean(playing);
        buffer.writeLong(elapsedMs);
        buffer.writeLong(durationMs);
        buffer.writeInt(currentIndex());
        buffer.writeInt(volume);
        buffer.writeInt(audibleRange);
        buffer.writeByte(mode);
        buffer.writeInt(listVersion);
        buffer.writeInt(trackCount);
        buffer.writeLong(serverTick);
        buffer.writeLong(anchorTick);
        ByteBufUtils.writeUTF8String(buffer, operator());
    }
}
