package com.ginka.explainstone.net;

import io.netty.buffer.ByteBuf;

import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.playback.PlaybackState;

/**
 * 服务端 → 客户端：**权威进度**（5 秒对账回包，id 21）。
 *
 * <p>只回答"该在哪"，不说"你该怎么办"——分不分区、要不要 seek，由客户端用
 * {@link com.ginka.explainstone.playback.SeekPlan} 自己判（偏差 ≤750ms 只改界面数字，
 * 不重建声源，见决策 W）。
 *
 * <p>{@code seq} 原样带回请求里的那个：客户端只认最后发出的序号，晚到的旧回包直接丢。
 */
public class PacketSyncState implements IMessage {

    private long pos;
    private int seq;
    private byte state;
    private long elapsedMs;
    private long durationMs;
    private int current;
    /** 发包瞬间的服务端世界时间（tick）。 */
    private long serverTick;
    /** 时间轴锚点；客户端用它与 {@code serverTick} 一起判断"是不是还在起播等待期"。 */
    private long anchorTick;
    /** 回显客户端自报的位置，只用于日志排障。 */
    private long clientPosMs;
    /** 解析阶段判定为畸形的原因；null = 正常。 */
    private String malformed;

    public PacketSyncState() {
    }

    public PacketSyncState(BlockPos pos, int seq, PlaybackState state, long elapsedMs,
                           long durationMs, int current, long serverTick, long anchorTick,
                           long clientPosMs) {
        this.pos = pos.toLong();
        this.seq = seq;
        this.state = (byte) (state == null ? PlaybackState.STOPPED.ordinal() : state.ordinal());
        this.elapsedMs = clampTime(elapsedMs);
        this.durationMs = clampTime(durationMs);
        this.current = current;
        this.serverTick = Math.max(0L, serverTick);
        this.anchorTick = Math.max(0L, anchorTick);
        this.clientPosMs = clientPosMs;
    }

    public BlockPos pos() {
        return BlockPos.fromLong(pos);
    }

    public int seq() {
        return seq;
    }

    public PlaybackState state() {
        return PlaybackState.byOrdinal(state);
    }

    public long elapsedMs() {
        return elapsedMs;
    }

    public long durationMs() {
        return durationMs;
    }

    /** 线上原值，**负数按 0**：它当下标用，调用方不必自己防。 */
    public int currentIndex() {
        return Math.max(0, current);
    }

    public long serverTick() {
        return serverTick;
    }

    public long anchorTick() {
        return anchorTick;
    }

    public long clientPosMs() {
        return clientPosMs;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // pos(8) + seq(4) + state(1) + elapsed(8) + duration(8) + current(4) + 三个 long(24) = 57。
        // 以前这里没有守卫：截断的包会直接在 Netty 线程上抛，玩家看到的是断线
        if (buffer.readableBytes() < 57) {
            malformed = "字段不足（" + buffer.readableBytes() + " 字节）";
            return;
        }
        pos = buffer.readLong();
        seq = buffer.readInt();
        state = buffer.readByte();
        // 与 PacketSpeakerState 同口径限幅到 [0, 30 分钟]：异常/恶意服务端回 Long.MAX_VALUE
        // 会让下游 elapsedMs + ageMs 溢出成负数，SeekPlan 误判 RESTART 把声源无端重开（AUD-N-1）
        elapsedMs = clampTime(buffer.readLong());
        durationMs = clampTime(buffer.readLong());
        current = buffer.readInt();
        serverTick = buffer.readLong();
        anchorTick = buffer.readLong();
        clientPosMs = buffer.readLong();
    }

    /** 时间字段限幅：0 = 未知，最大 30 分钟（与 TrackEntry / PacketSpeakerState 一致）。 */
    private static long clampTime(long value) {
        if (value <= 0L) {
            return 0L;
        }
        return Math.min(value, TrackEntry.MAX_DURATION_MS);
    }

    /** 畸形原因；{@code null} = 正常。畸形包由客户端入口丢掉（下一拍 5 秒对账会重来）。 */
    public String malformed() {
        return malformed;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeLong(pos);
        buffer.writeInt(seq);
        buffer.writeByte(state);
        buffer.writeLong(elapsedMs);
        buffer.writeLong(durationMs);
        buffer.writeInt(current);
        buffer.writeLong(serverTick);
        buffer.writeLong(anchorTick);
        buffer.writeLong(clientPosMs);
    }
}
