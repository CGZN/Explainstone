package com.ginka.explainstone.net;

import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.server.AudioStore;
import com.ginka.explainstone.server.ChunkBudget;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 客户端 → 服务端：**要 id 的第 index 片**。id 12（按内容寻址；7 号已退役，不复用）。
 *
 * <p>按片请求而不是"给我整个文件"：一首 5MB 的歌整包发出去就是一次 5MB 的突发，还要在内存里
 * 攒齐才能落盘；分片让客户端边收边写、断线后从下一片继续。
 *
 * <p><b>为什么从名字换成 id</b>：名字只是别名。同一个文件被管理员改过名，按名字要就会拿不到；
 * 而 id 是内容，改多少名字都对得上。顺带解决了"同名不同内容"——那种情况下按名字根本回答不了
 * "客户端拿到的到底是哪一首"。
 */
public class PacketFileRequest implements IMessage {

    private String id = "";
    private int index;
    /** 解析阶段判定为畸形（null = 正常）。畸形请求由服务端入口丢掉（不回"没有"，那会误伤 60 秒）。 */
    private String malformed;

    public PacketFileRequest() {
    }

    public PacketFileRequest(TrackId id, int index) {
        this.id = id == null ? "" : id.hex();
        this.index = Math.max(0, index);
    }

    /** 解析后的 id；形状不合法返回 null（畸形包不该让服务端去猜）。 */
    public TrackId trackId() {
        return TrackId.parseOrNull(id);
    }

    /** 原始字符串，只用于日志与回绝。 */
    public String rawId() {
        return id;
    }

    public int index() {
        return index;
    }

    public String malformed() {
        return malformed;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        if (buffer.readableBytes() < 1) {
            malformed = "包头不足";
            return;
        }
        try {
            id = ByteBufUtils.readUTF8String(buffer);
        } catch (RuntimeException e) {
            malformed = "编号读不出来";
            return;
        }
        if (!buffer.isReadable(4)) {
            malformed = "片号缺失";
            return;
        }
        index = Math.max(0, buffer.readInt());
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, id);
        buffer.writeInt(index);
    }

    /**
     * 入口（{@code server.ServerPackets} 已切到服务端主线程后调用）。
     *
     * <p>读文件是阻塞 IO，而且**每一片都要读一次**（不是"只在该玩家第一次需要这首时"）。
     * 正常客户端一片一回、一台设备一个在途请求；改过的客户端可以按网络速度刷包，所以这里按玩家
     * 每 tick 限个数（见 {@link ChunkBudget}）。**畸形 id 也先扣下载额度**：否则可以靠非法 id
     * 白刷回包。超额**静默丢弃**：回一句"没有"会让客户端把这首记成 60 秒内不存在，那是误伤。
     */
    public static void apply(EntityPlayerMP player, PacketFileRequest message) {
        if (!ChunkBudget.allowDownload(player.getUniqueID())) {
            return;
        }
        TrackId id = message.trackId();
        if (id == null) {
            // 畸形 id：明确回一句"没有"，别让客户端干等满 5 秒超时
            ModNetwork.sendTo(player, PacketFileChunk.missing(message.rawId()));
            return;
        }
        AudioStore.send(player, id, message.index());
    }
}
