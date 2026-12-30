package com.ginka.explainstone.net;

import io.netty.buffer.ByteBuf;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

import com.ginka.explainstone.logic.InteractionRadius;
import com.ginka.explainstone.tile.SpeakerTileEntity;


/**
 * 客户端 → 服务端：**这块方块现在到底播到哪**（5 秒对账，id 20）。
 *
 * <p><b>为什么要有它</b>：状态快照只在"状态变化"时推（决策 W 的"变化即时推"）。一旦某台客户端
 * 的解码比别的机器慢、或者中途卡了一下，它就会一直按自己的本地时钟往前跑，再没有人把它拉回来——
 * 表现就是"三个人听同一首歌，越到后面差得越多"。5 秒问一次权威进度，是这条链路唯一的兜底。
 *
 * <p><b>为什么带 {@code seq}</b>：对账是周期性的，前一次的回包可能比后一次晚到（网络抖动）。
 * 客户端只认自己最后发出的那个序号，过期的回包直接丢——否则会用一份旧进度把已经对齐的进度再打歪。
 *
 * <p><b>为什么带 {@code clientPosMs}</b>：服务端暂时不用它做裁决，但排障时能一眼看出
 * "客户端认为自己在哪"与"服务端认为它该在哪"，比只看单侧日志省一轮复现。
 *
 * <p>只读、不改状态：服务端收到后只回 {@link PacketSyncState}，不写任何字段。
 */
public class PacketSyncRequest implements IMessage {

    /** 对账放行距离的平方：48 格（与 {@code REQUEST_STATE} 同一口径，见 PLAN 4.4 的"取数据的距离"）。 */
    private static final double MAX_SYNC_DISTANCE_SQ = InteractionRadius.DATA_DISTANCE_SQ;

    private long pos;
    private int seq;
    private long clientPosMs;
    /** 解析阶段判定为畸形（null = 正常）。畸形包由服务端入口丢掉，不补发。 */
    private String malformed;

    public PacketSyncRequest() {
    }

    public PacketSyncRequest(BlockPos pos, int seq, long clientPosMs) {
        this.pos = pos.toLong();
        this.seq = seq;
        this.clientPosMs = clientPosMs;
    }

    public BlockPos pos() {
        return BlockPos.fromLong(pos);
    }

    public int seq() {
        return seq;
    }

    public long clientPosMs() {
        return clientPosMs;
    }

    public String malformed() {
        return malformed;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // pos(8) + seq(4) + clientPosMs(8) = 20。读不满就别往 Netty 线程上抛
        // （抛在那里 = 整条连接断掉，而这条包每 5 秒就有一条，断了就再也回不来）
        if (buffer.readableBytes() < 20) {
            malformed = "字段不足（" + buffer.readableBytes() + " 字节）";
            return;
        }
        pos = buffer.readLong();
        seq = buffer.readInt();
        clientPosMs = buffer.readLong();
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeLong(pos);
        buffer.writeInt(seq);
        buffer.writeLong(clientPosMs);
    }

    /**
     * 入口（{@code server.ServerPackets} 已切到服务端主线程后调用）。
     *
     * <p>三处"静默丢弃"都是刻意的：方块没加载、超距、不是讲解石——对账失败不该变成一条聊天提示，
     * 客户端 5 秒后会自己再问一次。
     */
    public static void apply(EntityPlayerMP player, PacketSyncRequest message) {
        World world = player.getServerWorld();
        BlockPos pos = message.pos();
        if (!world.isBlockLoaded(pos)) {
            return;
        }
        if (player.getDistanceSq(pos.getX() + 0.5D, pos.getY() + 0.5D, pos.getZ() + 0.5D)
            > MAX_SYNC_DISTANCE_SQ) {
            return;
        }
        TileEntity raw = world.getTileEntity(pos);
        if (!(raw instanceof SpeakerTileEntity)) {
            return;
        }
        SpeakerTileEntity speaker = (SpeakerTileEntity) raw;
        long now = world.getTotalWorldTime();
        ModNetwork.sendTo(player, new PacketSyncState(pos, message.seq(), speaker.state(),
            speaker.elapsedMs(now), speaker.durationMs(), speaker.currentIndex(), now,
            speaker.anchorTick(), message.clientPosMs()));
    }
}
