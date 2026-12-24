package com.ginka.explainstone.net;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ginka.explainstone.logic.DeletedView;
import com.ginka.explainstone.media.TrackId;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 服务端 → 客户端：**删除账本的简表**（id 27）。只有内容 sha1，**没有名字**。
 *
 * <p>为什么要下发：服务端知道"这首删过"，客户端不知道——于是玩家把同一份文件再传一遍，
 * 服务端要么直接收下（复活了管理员刚删的歌），要么一句提示都没有。上传前的第一道比对要靠这份表
 * （决策 AR）。
 *
 * <p><b>整份替换，不做增量</b>：账本的语义是"当前删过哪些"，增量包一旦丢一个就永久对不上；
 * 整份最大 512 条 × 40 位十六进制 ≈ 21 KB，一个包发得下（1.12.2 上限 32 KB）。
 * 服务端每 10 秒比一次版本、变了才推（{@link DeletedSync}），所以稳态下这条通道是安静的。
 *
 * <p>客户端只读它、不落盘：换服即作废（AR 的作用域：A 服删过不代表 B 服删过）。
 *
 * <p><b>推给在服的每个人</b>：不必"等客户端先要过才推"——门槛是 {@code [6.2.2,7.0.0)}，
 * 能连上的对端都认识 27，不会被 FML 以"不认识的判别器" {@code rejectHandshake} 掉
 * （见 {@code DeletedSync}）。
 */
public class PacketDeletedList implements IMessage {

    private int version = -1;
    private List<TrackId> ids = Collections.emptyList();
    /** 解析阶段判定为畸形（null = 正常）。看 {@link #version()}（{@code -1}）就够了，这里只为日志。 */
    private String malformed;

    public PacketDeletedList() {
    }

    private PacketDeletedList(int version, List<TrackId> ids) {
        this.version = version;
        this.ids = ids == null ? Collections.<TrackId>emptyList() : ids;
    }

    /** 把整份账本发给一个玩家（登录、应答请求、10 秒推送都走这里）。 */
    public static void sendTo(EntityPlayerMP player, int version, List<TrackId> ids) {
        if (player == null) {
            return;
        }
        ModNetwork.sendTo(player, new PacketDeletedList(version, ids));
    }

    public int version() {
        return version;
    }

    public List<TrackId> ids() {
        return ids;
    }

    /**
     * 整份账本上线后的字节数（服务端发送前按它扣响应额度，G9-I3）。
     * 8 字节包头（版本 + 条数）+ 每条（varint 长度前缀 + UTF-8 正文）。
     */
    public static int wireBytes(List<TrackId> ids) {
        int total = 8;
        if (ids != null) {
            for (TrackId id : ids) {
                if (id == null) {
                    continue;
                }
                int len = id.hex().getBytes(StandardCharsets.UTF_8).length;
                total += varIntSize(len) + len;
            }
        }
        return total;
    }

    private static int varIntSize(int value) {
        int size = 1;
        int remaining = value;
        while ((remaining & ~0x7F) != 0) {
            remaining >>>= 7;
            size++;
        }
        return size;
    }

    public String malformed() {
        return malformed;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // 包头 8 字节（版本 + 条数）。读不满就别往 Netty 线程上抛
        if (!buffer.isReadable(8)) {
            malformed = "包头不足（" + buffer.readableBytes() + " 字节）";
            version = -1;
            ids = Collections.emptyList();
            return;
        }
        version = buffer.readInt();
        int count = buffer.readInt();
        if (count < 0) {
            // 负条数不是合法空账本：与坏条目同口径，整份判畸形并保留客户端手上那份（G9-I5）
            malformed = "条数 " + count;
            version = -1;
            ids = Collections.emptyList();
            return;
        }
        if (count == 0) {
            ids = Collections.emptyList();
            return;
        }
        if (count > DeletedView.MAX_IDS) {
            // 超出上限的包不可能是我们发的：整份丢掉，客户端保留手上那份（比"收半份"安全）
            malformed = "条数 " + count;
            ids = Collections.emptyList();
            version = -1;
            return;
        }
        List<TrackId> read = new ArrayList<TrackId>(count);
        for (int i = 0; i < count; i++) {
            TrackId id;
            try {
                id = TrackId.parseOrNull(ByteBufUtils.readUTF8String(buffer));
            } catch (RuntimeException e) {
                malformed = "第 " + i + " 条读不全";
                version = -1;
                ids = Collections.emptyList();
                return;
            }
            if (id == null) {
                // **一条坏 = 整份坏**：静默跳过会让客户端把"少了条目"的账本当成最新版，
                // 于是删过的歌又能传进来（与"超限整份丢"同一条口径）
                malformed = "第 " + i + " 条不是合法 id";
                version = -1;
                ids = Collections.emptyList();
                return;
            }
            read.add(id);
        }
        ids = read;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(version);
        buffer.writeInt(ids.size());
        for (TrackId id : ids) {
            ByteBufUtils.writeUTF8String(buffer, id.hex());
        }
    }
}
