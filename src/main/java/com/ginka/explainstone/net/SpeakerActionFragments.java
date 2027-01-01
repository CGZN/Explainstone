package com.ginka.explainstone.net;

import java.util.ArrayList;
import java.util.List;

/**
 * {@link PacketSpeakerAction} 分片传输的算术与拆分（纯函数，不引用 Minecraft / netty 类型）。
 *
 * <p>复用上传 / 下载同一套切片大小（{@link ChunkPlan#CHUNK_BYTES} = 28 KB）：一片 = 一次 28 KB
 * 的拷贝，且单片整条 Forge 载荷 ≤ 28 689 字节，稳稳落在 1.12.2 C→S 自定义载荷 32 767 字节上限内。
 * 分片不改变 0 号动作包的线格式；只有整包（18 字节开销 + 文本）超过 32 767 才走这里。
 *
 * <p>数值口径（合法 {@code .ogg} 名：124 个中文字符 + ".ogg" = 376 UTF-8 字节）：
 * <ul>
 *   <li>86 首满长：文本 32 421，整包 18 + 32 421 = 32 439 ≤ 32 767，单包直发；</li>
 *   <li>87 首满长：文本 32 798，整包 32 816 &gt; 32 767，分片（2 片）；</li>
 *   <li>256 首满长：文本 96 511，整包 96 529，分片（4 片）；</li>
 *   <li>协议文本上限 128 KB 时整包 131 090，分 5 片（{@link #MAX_FRAGMENTS}）。</li>
 * </ul>
 */
public final class SpeakerActionFragments {

    /** 分片包判别器：0–28 已占，按 §4.4 号段余量从 29 起开号。 */
    public static final int DISCRIMINATOR = 29;

    /** 单片正文上限：与上传 / 下载共用 {@link ChunkPlan#CHUNK_BYTES}。 */
    public static final int CHUNK_BYTES = ChunkPlan.CHUNK_BYTES;

    /** 分片包固定头：transferId(4) + totalLength(4) + index(4) + length(4) = 16 字节。 */
    public static final int FRAGMENT_HEADER_BYTES = 16;

    /** 分片包整条 Forge 载荷的最大字节数：判别器 1 + 头 16 + 单片 28 672 = 28 689。 */
    public static final int FRAGMENT_MAX_WIRE_BYTES = 1 + FRAGMENT_HEADER_BYTES + CHUNK_BYTES;

    /** 动作包整条 Forge 载荷的固定开销：判别器 1 + 正文固定字段 17 = 18 字节。 */
    public static final int ACTION_OVERHEAD_BYTES =
        PacketSpeakerAction.DISCRIMINATOR_BYTES + PacketSpeakerAction.FIXED_BYTES;

    /** 1.12.2 Forge C→S 自定义载荷上限（{@code CPacketCustomPayload}）。 */
    public static final int MAX_WIRE_BYTES = PacketSpeakerAction.MAX_WIRE_BYTES;

    /** 单个动作包的文本字节上限（与 {@code PacketSpeakerAction} 同一常量）。 */
    public static final int MAX_TEXT_BYTES = PacketSpeakerAction.MAX_TEXT_BYTES;

    /** 动作包可承载的最大整条 Forge 载荷：18 + 128 KB = 131 090。 */
    public static final int MAX_ACTION_WIRE_BYTES = ACTION_OVERHEAD_BYTES + MAX_TEXT_BYTES;

    /** 分片传输的总长上限：动作包正文（不含判别器）17 + 128 KB = 131 089。 */
    public static final int MAX_FRAGMENTED_PAYLOAD_BYTES =
        PacketSpeakerAction.FIXED_BYTES + MAX_TEXT_BYTES;

    /** 最大片数：ceil(131 089 / 28 672) = 5。 */
    public static final int MAX_FRAGMENTS = chunkCount(MAX_FRAGMENTED_PAYLOAD_BYTES);

    private SpeakerActionFragments() {
    }

    /** 一份正文要切成几片；空 / 非正长度返回 0（与 {@link ChunkPlan#chunkCount} 同口径）。 */
    public static int chunkCount(int payloadBytes) {
        return ChunkPlan.chunkCount(payloadBytes, CHUNK_BYTES);
    }

    /** 整条 Forge 载荷是否超过 32 767 字节、必须分片。 */
    public static boolean needsFragmentation(int wireBytes) {
        return wireBytes > MAX_WIRE_BYTES;
    }

    /** 第 index 片的整条 Forge 载荷字节数（判别器 1 + 头 16 + 该片数据长度）。 */
    public static int fragmentWireBytes(int index, int payloadBytes) {
        return 1 + FRAGMENT_HEADER_BYTES
            + ChunkPlan.chunkLength(index, payloadBytes, CHUNK_BYTES);
    }

    /**
     * 把一份完整的动作包正文切成有序分片（index 0..count-1）。
     *
     * @throws IllegalArgumentException 正文为空或超过 {@link #MAX_FRAGMENTED_PAYLOAD_BYTES}
     */
    public static List<SpeakerActionFragment> split(byte[] payload, int transferId) {
        if (payload == null || payload.length <= 0 || payload.length > MAX_FRAGMENTED_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("动作包正文长度不合法: "
                + (payload == null ? -1 : payload.length));
        }
        int count = chunkCount(payload.length);
        List<SpeakerActionFragment> out = new ArrayList<SpeakerActionFragment>(count);
        for (int i = 0; i < count; i++) {
            int start = (int) ChunkPlan.chunkStart(i, CHUNK_BYTES);
            int length = ChunkPlan.chunkLength(i, payload.length, CHUNK_BYTES);
            byte[] slice = new byte[length];
            System.arraycopy(payload, start, slice, 0, length);
            out.add(new SpeakerActionFragment(transferId, payload.length, i, slice));
        }
        return out;
    }
}
