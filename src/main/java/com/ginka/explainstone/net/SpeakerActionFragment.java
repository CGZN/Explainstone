package com.ginka.explainstone.net;

import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 客户端 → 服务端：一份超长 {@link PacketSpeakerAction} 的一个分片（判别器 29，G15-1）。
 *
 * <p><b>为什么需要它</b>：1.12.2 Forge 的 C→S 自定义载荷（{@code CPacketCustomPayload}）硬上限
 * 32 767 字节；满编名单的动作包（18 字节开销 + 96 511 字节文本 = 96 529）发不出去。
 * 客户端 {@code ModNetwork.sendToServer} 只在整包超限时才分片，未超限仍发原来的 0 号单包。
 *
 * <p><b>线格式</b>（全部 int，大端）：{@code transferId, totalLength, index, length, data[length]}。
 * 头 16 字节，单片正文 ≤ {@link SpeakerActionFragments#CHUNK_BYTES}（28 672），
 * 整条 Forge 载荷最大 1 + 16 + 28 672 = 28 689 ≤ 32 767。
 *
 * <p><b>解析期校验</b>：字段不足、总长越界、片号越界、片长与该片应有长度不符（含末片）、
 * 数据不足，一律记成 {@code malformed} 并交给重组器丢弃（不抛到 Netty 线程）。
 * 重组与整包校验在 {@link SpeakerActionReassembler} / {@link PacketSpeakerAction} 里做。
 */
public class SpeakerActionFragment implements IMessage {

    /** 一次分片传输的标识（客户端生成，同一玩家下区分并发的多次提交）。 */
    private int transferId;
    /** 整份动作包正文的总字节数（即 split 前的 payload 长度）。 */
    private int totalLength;
    /** 本片序号，0 起。 */
    private int index;
    /** 本片数据；畸形时为 0 长。 */
    private byte[] data = new byte[0];
    /** 解析阶段判定为畸形的原因；null = 正常。 */
    private String malformed;

    public SpeakerActionFragment() {
    }

    public SpeakerActionFragment(int transferId, int totalLength, int index, byte[] data) {
        this.transferId = transferId;
        this.totalLength = totalLength;
        this.index = index;
        this.data = data == null ? new byte[0] : data;
    }

    public int transferId() {
        return transferId;
    }

    public int totalLength() {
        return totalLength;
    }

    public int index() {
        return index;
    }

    public byte[] data() {
        return data;
    }

    public String malformed() {
        return malformed;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        if (buffer.readableBytes() < SpeakerActionFragments.FRAGMENT_HEADER_BYTES) {
            malformed = "字段不足（" + buffer.readableBytes() + " 字节）";
            data = new byte[0];
            return;
        }
        transferId = buffer.readInt();
        totalLength = buffer.readInt();
        index = buffer.readInt();
        int length = buffer.readInt();
        if (totalLength <= 0 || totalLength > SpeakerActionFragments.MAX_FRAGMENTED_PAYLOAD_BYTES) {
            malformed = "总长 " + totalLength;
            data = new byte[0];
            return;
        }
        int count = SpeakerActionFragments.chunkCount(totalLength);
        if (index < 0 || index >= count) {
            malformed = "片号 " + index + "/" + count;
            data = new byte[0];
            return;
        }
        int expected = ChunkPlan.chunkLength(index, totalLength, SpeakerActionFragments.CHUNK_BYTES);
        if (length != expected) {
            malformed = "片长 " + length + " 应为 " + expected;
            data = new byte[0];
            return;
        }
        if (!buffer.isReadable(length)) {
            malformed = "片数据不足（" + buffer.readableBytes() + "/" + length + "）";
            data = new byte[0];
            return;
        }
        byte[] bytes = new byte[length];
        buffer.readBytes(bytes);
        data = bytes;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        byte[] bytes = data == null ? new byte[0] : data;
        buffer.writeInt(transferId);
        buffer.writeInt(totalLength);
        buffer.writeInt(index);
        buffer.writeInt(bytes.length);
        buffer.writeBytes(bytes);
    }
}
