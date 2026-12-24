package com.ginka.explainstone.net;

import java.util.Collections;
import java.util.List;

import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.media.CatalogAssembler;
import com.ginka.explainstone.media.CatalogBatch;
import com.ginka.explainstone.media.CatalogFilter;
import com.ginka.explainstone.media.Capability;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.server.CatalogStore;
import com.ginka.explainstone.server.ChunkBudget;
import com.ginka.explainstone.util.Log;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 服务端 → 客户端：音频文件列表（id 5）。一个包干三件事，靠 {@link #total} 的取值区分。
 *
 * <table>
 *   <tr><th>{@code total}</th><th>含义</th><th>载荷</th></tr>
 *   <tr><td>{@code >= 0}</td><td>一整批条目，`total` 是全部条数、`offset` 是这一批的起点</td><td>有（id + 名字 + 体积 + 时长 + 编码）</td></tr>
 *   <tr><td>{@link #UNCHANGED}</td><td>版本和你手上的一样，不用更新</td><td>无</td></tr>
 *   <tr><td>{@link #ANNOUNCE}</td><td>"我这有新版本了，来要"（广播用，不推全量）</td><td>无</td></tr>
 * </table>
 *
 * <p><b>为什么广播不直接推全量</b>：十几个玩家各推一份几百条的列表，等于每次补歌都发几百 KB；
 * 而真正落后的可能只有一个客户端。所以广播只发一个版本号，落后的自己带着 `knownVersion` 来问。
 *
 * <p><b>为什么分批</b>：一包塞几百条会让一次广播变成几百 KB 的突发流量；而 1.12.2 的帧一旦
 * 超过上限（2 MiB 量级）是**整帧丢弃**、不报错，表现是"客户端列表缺了一截"，最难查。
 * 所以按 24KB 预算主动切，客户端用 `offset == 已收条数` 拼回去，丢了哪批就重来哪批。
 */
public class PacketCatalogDigest implements IMessage {

    /** 版本未变（回应 `CatalogRequest`）：客户端什么都不用做。 */
    public static final int UNCHANGED = -1;
    /** 有新版本（服务端广播）：客户端应发一次 `CatalogRequest`。 */
    public static final int ANNOUNCE = -2;

    /** 单包载荷预算（字节）：按带宽与反序列化开销定，远低于帧上限。 */
    private static final int MAX_PAYLOAD = 24 * 1024;
    /** 单包条目数硬上限，防止有人构造超长包。 */
    private static final int MAX_ENTRIES_PER_PACKET = 512;

    private int version;
    private int total;
    private int offset;
    private List<TrackEntry> entries = Collections.emptyList();
    /** 解析阶段判定为畸形的原因；null = 正常。畸形的批次整份丢弃，客户端按版本重新要一次。 */
    private String malformed;

    public PacketCatalogDigest() {
    }

    private PacketCatalogDigest(int version, int total, int offset, List<TrackEntry> entries) {
        this.version = version;
        this.total = total;
        this.offset = offset;
        this.entries = entries == null ? Collections.<TrackEntry>emptyList() : entries;
    }

    public int version() {
        return version;
    }

    public int total() {
        return total;
    }

    public int offset() {
        return offset;
    }

    public List<TrackEntry> entries() {
        return entries;
    }

    /** 畸形原因；{@code null} = 这份包正常。 */
    public String malformed() {
        return malformed;
    }

    // ------------------------------------------------------------------ 发送端

    /** 通知这个玩家"有新版本"，不带载荷。 */
    public static void announce(EntityPlayerMP player) {
        CatalogStore.requestEnsureScannedAsync();
        if (!CatalogStore.isTrusted()) {
            // 基线不可信：连"有新版本"都不要喊（版本此刻是 0，喊了只会把客户端引得白问一趟，
            // 见 sendCatalog 那段注释）。恢复可信后第一次恢复登记会把 dirty 置上，那时才通告
            return;
        }
        ModNetwork.sendTo(player, new PacketCatalogDigest(CatalogStore.version(), ANNOUNCE, 0, null));
    }

    /**
     * 回应一次请求：版本相同只回"没变"，不同就把**这个客户端看得见的**列表分批发完。
     *
     * <p>过滤在这里、不在客户端：读不懂 {@code codec} 的客户端，发下去只会得到"看得到点不开"。
     * 规则本身在 {@link CatalogFilter}（纯逻辑 + 单测），这里只负责"藏了几首"落一行日志。
     *
     * <p>每个玩家每 tick 能发几条请求由 {@code ChunkBudget.allowMeta} 限；同一目录版本
     * 最短 1 秒才重发一次整份列表（{@link ChunkBudget#allowCatalogFull}）。
     *
     * @param knownVersion 客户端手上的版本；不知道时传 {@code Integer.MIN_VALUE}
     * @param capabilities 客户端能力位（{@link Capability}）；老客户端的请求读不到 → 0 → 藏起 Opus
     */
    public static void sendCatalog(EntityPlayerMP player, int knownVersion, int capabilities) {
        CatalogStore.requestEnsureScannedAsync();
        if (!CatalogStore.isTrusted()) {
            // **基线不可信时没有"可信的目录"**。这时内存里的表是空的（或只有半份），
            // 但"空"不等于"服务端真的没有歌"：发给客户端会把方块列表里的每一首都标成
            // "已不在目录"，而服务端 5 秒后重读一次，下一秒可能又是另一份。
            //
            // 回"你手上就是最新的"（UNCHANGED）：客户端保留它已经拿到的那份列表，什么都不改。
            // 从没拿到过列表的客户端会保持"未知"，每 40 tick 再问一次——界面显示"服务端目录
            // 暂不可用"，管理员据此去处理索引（/explainstone adopt 或放回备份）。
            ModNetwork.sendTo(player,
                new PacketCatalogDigest(CatalogStore.version(), UNCHANGED, 0, null));
            return;
        }
        int version = CatalogStore.version();
        if (version == knownVersion) {
            ModNetwork.sendTo(player, new PacketCatalogDigest(version, UNCHANGED, 0, null));
            return;
        }
        // 同版本的整份列表退避：正常客户端拿到这一版就会把 knownVersion 更新过来；
        // 同版本还在 1 秒内反复要全量（伪造旧 knownVersion）的，回什么都不划算——静默丢弃，
        // 2 秒一轮的正常兜底轮询会在冷却之后自然放行。目录真的变了（version 不同）立即放行。
        if (!ChunkBudget.allowCatalogFull(player.getUniqueID(), version,
            System.currentTimeMillis())) {
            Log.debug("catalog full throttled player=" + player.getName()
                + " version=" + version);
            return;
        }
        List<TrackEntry> catalog = CatalogStore.entries();
        List<TrackEntry> all = CatalogFilter.visible(catalog, capabilities);
        int hidden = CatalogFilter.hiddenCount(catalog, capabilities);
        if (hidden > 0) {
            // 每次请求都打一行会刷屏：只在"藏了东西"时说清是谁、为什么（字段名 ASCII，见附录 C.34）
            Log.debug("catalog filter player=" + player.getName() + " caps="
                + Capability.describe(capabilities) + " hidden=" + hidden
                + " visible=" + all.size() + "/" + catalog.size());
        }
        if (all.isEmpty()) {
            ModNetwork.sendTo(player, new PacketCatalogDigest(version, 0, 0, null));
            return;
        }
        // 切分规则在 CatalogBatch（纯逻辑 + 单测）：保证不重不漏，且"单条超预算也必须单独发"
        long[] costs = new long[all.size()];
        for (int i = 0; i < all.size(); i++) {
            costs[i] = entryCost(all.get(i));
        }
        for (int[] batch : CatalogBatch.plan(costs, MAX_PAYLOAD, MAX_ENTRIES_PER_PACKET)) {
            ModNetwork.sendTo(player, new PacketCatalogDigest(version, all.size(), batch[0],
                all.subList(batch[0], batch[1])));
        }
    }

    /** 线上是序号；越界（对方乱写）按 Vorbis，不整批作废——这一条不承载任何安全语义。 */
    private static Codec codecOf(byte ordinal) {
        Codec[] values = Codec.values();
        int index = ordinal & 0xFF;
        return index < values.length ? values[index] : Codec.VORBIS;
    }

    private static int entryCost(TrackEntry entry) {
        // id 与名字都用 UTF-8 写（各带 4 字节长度前缀），再加大小与时长两个 long。
        // id 固定 40 字符 = 44 字节，是最容易漏算的一项——漏了批次就会真的超预算。
        // codec 占一个字节：漏算它，边界批次就会真的超预算
        return (4 + TrackId.HEX_LENGTH) + 4
            + entry.name().getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 8 + 8 + 1;
    }

    // ------------------------------------------------------------------ 序列化

    @Override
    public void fromBytes(ByteBuf buffer) {
        // 包头 16 字节。读不满就别往下走（抛在 Netty 线程上 = 断线），退化成"来要一次"
        if (buffer.readableBytes() < 16) {
            malformed = "包头不足（" + buffer.readableBytes() + " 字节）";
            total = ANNOUNCE;
            return;
        }
        version = buffer.readInt();
        total = buffer.readInt();
        offset = Math.max(0, buffer.readInt());
        int count = buffer.readInt();
        if (total > CatalogAssembler.MAX_ENTRIES) {
            // total 极大（或超过曲库上限）整份作废：退化成 ANNOUNCE 让客户端重新要一次
            malformed = "total " + total + " 超出上限 " + CatalogAssembler.MAX_ENTRIES;
            entries = Collections.emptyList();
            total = ANNOUNCE;
            return;
        }
        if (count <= 0) {
            // 两种正常情况都走这里：版本通告（total<0）与**空列表**（total==0）。
            // 只有"声称有条目却一个都没给"才是畸形包，退化成"来要一次"。
            entries = Collections.emptyList();
            if (total > 0) {
                malformed = "声称有 " + total + " 条却一条没给";
                total = ANNOUNCE;
            }
            return;
        }
        if (count > MAX_ENTRIES_PER_PACKET) {
            malformed = "条数 " + count;
            entries = Collections.emptyList();
            total = ANNOUNCE;
            return;
        }
        // offset / count 必须落在 total 里：否则拼出来的目录永远对不上（后面每一批都会错位），
        // 而且客户端会一直"差几首"地重问
        if (total >= 0 && (offset > total || count > total - offset)) {
            malformed = "offset " + offset + " / count " + count + " 超出 total " + total;
            entries = Collections.emptyList();
            total = ANNOUNCE;
            return;
        }
        List<TrackEntry> read = new java.util.ArrayList<TrackEntry>(count);
        for (int i = 0; i < count; i++) {
            TrackId id;
            String name;
            long size;
            long durationMs;
            Codec codec;
            try {
                id = TrackId.parseOrNull(ByteBufUtils.readUTF8String(buffer));
                name = ByteBufUtils.readUTF8String(buffer);
                size = buffer.readLong();
                // 时长：服务端从 Ogg 页头解析后写进索引；解析不出时保持 0（客户端上报只在方块
                // 自己的时间轴上兜底，不再写回全局索引，见 CatalogStore.syncDurationFromFile）
                durationMs = buffer.readLong();
                // 这个字节是必需的：读不到就是畸形包
                if (!buffer.isReadable(1)) {
                    throw new IndexOutOfBoundsException("codec 字段缺失");
                }
                codec = codecOf(buffer.readByte());
            } catch (RuntimeException e) {
                // 半条读到底比"整批作废"更危险：一条残缺就让后面全部错位
                malformed = "第 " + i + " 条读不全";
                entries = Collections.emptyList();
                total = ANNOUNCE;
                return;
            }
            if (id == null || name == null || size < 0L || durationMs < 0L
                || !name.equals(TrackNames.sanitize(name))) {
                // 任何一条不合法就整批作废：半个列表比没列表更难查（与 CatalogAssembler 同一条原则）。
                // 名字必须原样通过 TrackNames.sanitize：控制字符、§、超长、路径分隔符一律拒收（G9-I7）
                malformed = "第 " + i + " 条不合法";
                entries = Collections.emptyList();
                total = ANNOUNCE;
                return;
            }
            read.add(new TrackEntry(id, name, size, durationMs, codec));
        }
        entries = read;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(version);
        buffer.writeInt(total);
        buffer.writeInt(offset);
        buffer.writeInt(entries.size());
        for (TrackEntry entry : entries) {
            ByteBufUtils.writeUTF8String(buffer, entry.id().hex());
            ByteBufUtils.writeUTF8String(buffer, entry.name());
            buffer.writeLong(entry.sizeBytes());
            buffer.writeLong(entry.durationMs());
            buffer.writeByte(entry.codec().ordinal());
        }
    }
}
