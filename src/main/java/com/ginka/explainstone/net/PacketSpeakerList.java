package com.ginka.explainstone.net;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ginka.explainstone.logic.TrackListLimits;
import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.media.CatalogBatch;
import com.ginka.explainstone.server.ChunkBudget;
import com.ginka.explainstone.tile.SpeakerTileEntity;
import com.ginka.explainstone.util.Log;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 服务端 → 客户端：一个方块的**曲目列表**（id 24），按 {@link #offset} 分批。
 *
 * <p><b>为什么从 {@link PacketSpeakerState} 里拆出来</b>：快照在每次状态变化时都要广播，
 * 而列表绝大多数时候不变。整份列表若跟着快照走，满编（256 首 × 128 字符）能到 ~100 KB，
 * 每推一次状态就重发一遍：既没有大小预算，也把"状态"这件小事变成了大流量。
 * 现在快照只带 {@code listVersion}，列表按版本单独拉一次，且单包限制在 24 KB。
 *
 * <p><b>版本语义</b>：{@code listVersion} 由方块实体在列表变化时递增，服务端重启后从 1 重新开始。
 * 客户端收到快照发现版本与自己手上的不同，就发一条 {@code REQUEST_LIST} 来要；
 * 拿到的每一批按 {@code offset == 已收条数} 拼接，收满 {@code total} 才算完整。
 *
 * <p><b>只按需发给请求者</b>：名单变化不再由服务端主动推给 64 格内的每个玩家（那会把一条
 * 改名单的包放大成 N 份 ~98 KB），客户端看快照里的版本决定要不要拉；拉取本身受每玩家
 * 每 tick 的响应额度限制（{@link ChunkBudget#allowListResponse}：最多 2 条、128 KB）。
 * 超额的请求静默丢弃，客户端按版本在 2 秒后重试（见 {@code ClientSpeakerCache}）。
 *
 * <p><b>单个名字的长度前缀用 int</b>，不是 {@code writeUTF8String} 的 2 字节 varint：
 * 那边 16383 字节封顶、超了抛异常（见 {@link PacketSpeakerAction} 的同一条说明）。
 */
public class PacketSpeakerList implements IMessage {

    /** 单包载荷预算（字节），与目录列表同一条口径（按带宽定，不是帧上限）。 */
    private static final int MAX_PAYLOAD = 24 * 1024;
    /** 单包条数硬上限，与方块实体满编上限同源，防构造超长包。 */
    private static final int MAX_NAMES_PER_PACKET = TrackListLimits.MAX_TRACKS;
    /**
     * 单个名字的字节上限：{@code TrackNames.MAX_LENGTH} 个 BMP 字符按 UTF-8 最坏 3 字节/字符
     * 折算（{@link TrackNames#MAX_UTF8_BYTES}），不再放大到 4 KB。
     */
    private static final int MAX_NAME_BYTES = TrackNames.MAX_UTF8_BYTES;

    private BlockPos pos;
    private int version;
    private int total;
    private int offset;
    private List<String> names = Collections.emptyList();
    /** 解析阶段判定为畸形（null = 正常）。畸形批次整份丢弃，不发请求回调。 */
    private String malformed;

    public PacketSpeakerList() {
    }

    private PacketSpeakerList(BlockPos pos, int version, int total, int offset, List<String> names) {
        this.pos = pos;
        this.version = version;
        this.total = total;
        this.offset = offset;
        // **拷一份，不持有引用**：发送方传的是方块实体那张活表（编码在 Netty 线程，主线程随时可能 clear 它）。
        // 拷贝发生在这里（主线程），所以包一旦造出来就与外界无关。
        this.names = names == null
            ? Collections.<String>emptyList() : new ArrayList<String>(names);
    }

    public BlockPos pos() {
        return pos;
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

    public List<String> names() {
        return names;
    }

    public String malformed() {
        return malformed;
    }

    // ------------------------------------------------------------------ 发送端

    /**
     * 把这份列表分批发给一个玩家。
     *
     * <p>空列表也要发一包（{@code total = 0}）：客户端靠"收到完整的 0 条"来确认
     * "服务端确实没有曲目"，而不是一直等。
     */
    public static void sendTo(EntityPlayerMP player, SpeakerTileEntity tile) {
        if (player == null || tile == null) {
            return;
        }
        BlockPos at = tile.getPos();
        List<String> all = tile.tracks();
        int version = tile.listVersion();
        if (all.isEmpty()) {
            if (!ChunkBudget.allowListResponse(player.getUniqueID(), 24)) {
                Log.debug("speaker list throttled player=" + player.getName() + " pos=" + at);
                return;
            }
            ModNetwork.sendTo(player, new PacketSpeakerList(at, version, 0, 0, null));
            return;
        }
        long[] costs = new long[all.size()];
        long totalCost = 24L;
        for (int i = 0; i < all.size(); i++) {
            costs[i] = costOf(all.get(i));
            totalCost += costs[i];
        }
        // 先扣响应额度再分批构造：超额时连包都不造（每个玩家每 tick 的名单类出站有上界）
        int wire = (int) Math.min(Integer.MAX_VALUE, totalCost);
        if (!ChunkBudget.allowListResponse(player.getUniqueID(), wire)) {
            Log.debug("speaker list throttled player=" + player.getName()
                + " pos=" + at + " bytes=" + wire);
            return;
        }
        for (int[] batch : CatalogBatch.plan(costs, MAX_PAYLOAD, MAX_NAMES_PER_PACKET)) {
            // **必须拷一份**：{@code all} 是方块实体那张活表（{@code unmodifiableList} 只挡写、不挡变），
            // 而序列化发生在 Netty 线程上。这中间主线程一次 {@code setTracks} 就会 {@code clear()} 同一张表，
            // 于是编码时遍历到一半表空了 —— CME 或半份名单，玩家看到的是断线或"名单少几首"。
            ModNetwork.sendTo(player, new PacketSpeakerList(at, version, all.size(), batch[0],
                new ArrayList<String>(all.subList(batch[0], batch[1]))));
        }
    }

    /** 线上开销：4 字节长度前缀 + UTF-8 正文。 */
    private static int costOf(String name) {
        return 4 + name.getBytes(StandardCharsets.UTF_8).length;
    }

    // ------------------------------------------------------------------ 序列化

    @Override
    public void fromBytes(ByteBuf buffer) {
        // pos(8) + version(4) + total(4) + offset(4) + count(4) = 24
        if (buffer.readableBytes() < 24) {
            malformed = "字段不足（" + buffer.readableBytes() + " 字节）";
            return;
        }
        pos = BlockPos.fromLong(buffer.readLong());
        version = buffer.readInt();
        total = buffer.readInt();
        offset = Math.max(0, buffer.readInt());
        int count = buffer.readInt();
        if (total < 0 || total > TrackListLimits.MAX_TRACKS || count < 0
            || count > MAX_NAMES_PER_PACKET || offset > total || count > total - offset) {
            malformed = "条数越界（total=" + total + " offset=" + offset + " count=" + count + "）";
            names = Collections.emptyList();
            return;
        }
        List<String> read = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) {
            if (!buffer.isReadable(4)) {
                malformed = "第 " + i + " 条没有长度前缀";
                names = Collections.emptyList();
                return;
            }
            int length = buffer.readInt();
            if (length < 0 || length > MAX_NAME_BYTES || !buffer.isReadable(length)) {
                malformed = "第 " + i + " 条名字长度 " + length;
                names = Collections.emptyList();
                return;
            }
            byte[] bytes = new byte[length];
            buffer.readBytes(bytes);
            String name = new String(bytes, StandardCharsets.UTF_8);
            if (name.length() > TrackNames.MAX_LENGTH) {
                malformed = "第 " + i + " 条名字过长（" + name.length() + " 字符）";
                names = Collections.emptyList();
                return;
            }
            if (!name.equals(TrackNames.sanitize(name))) {
                // 控制字符 / § / 路径分隔符等非法曲名不进缓存（G9-I7）
                malformed = "第 " + i + " 条名字不合法";
                names = Collections.emptyList();
                return;
            }
            read.add(name);
        }
        names = read;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeLong(pos.toLong());
        buffer.writeInt(version);
        buffer.writeInt(total);
        buffer.writeInt(offset);
        buffer.writeInt(names.size());
        for (String name : names) {
            byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
            buffer.writeInt(bytes.length);
            buffer.writeBytes(bytes);
        }
    }
}
