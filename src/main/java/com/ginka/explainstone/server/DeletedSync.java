package com.ginka.explainstone.server;

import java.util.List;

import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.PacketDeletedList;
import com.ginka.explainstone.util.Log;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.FMLCommonHandler;

/**
 * 删除账本的下发：**服务端自己的节奏，10 秒一拍**。
 *
 * <p>它不是"谁改了谁喊"——那样一次批量删除会打出十几个包，而且下线的玩家永远补不上。
 * 这里每 200 tick 比一次版本号（{@link CatalogStore#deletedVersion()}），变了就把整份简表
 * 推给**在服的每个人**；没变就一个字节都不发。稳态下这条通道是安静的。
 *
 * <p><b>不需要"推送白名单"</b>：门槛是 {@code [6.2.2,7.0.0)}，能连上的对端都认识 27/28
 * （判别器表里没有 27 的对端会被 FML 直接 {@code rejectHandshake}，那种版本连不上）。
 * 于是推送对象就是
 * "当前在服的每个人"，登录时也不必再等客户端先问一句。
 *
 * <p>两个入口：
 * <ul>
 *   <li>定时（本类 {@link #tick()}，由 {@code CatalogTicker} 每 tick 带着走）；</li>
 *   <li>应答（{@link #answer}）：客户端进了服、点了上传 / 重扫，明确要一份最新的。</li>
 * </ul>
 *
 * <p>下线不用特别处理：推送对象就是"当前在服的每个人"，人走了自然就不推了。
 *
 * <p><b>为什么是 10 秒</b>：客户端只用它做"上传前先问一句"的预判，晚 10 秒的代价是"多问一次服务端"，
 * 不是误判；而更频繁的推送在 512 条时是每客户端 2 KB/s 的常驻流量，不值。
 */
public final class DeletedSync {

    /** 推送间隔（tick）：200 = 10 秒。 */
    private static final int INTERVAL_TICKS = 200;

    /** 自己数，不读世界 tick（换存档会归零，见 {@code AutoUploader} 的踩坑记录）。 */
    private static int counter;
    /** 上一次推出去的是哪一版；-1 = 还没推过（第一次一定推）。 */
    private static int lastVersion = -1;

    /** 发包口子（单测可注入捕获器，检查同 tick 重复请求被额度拦下，不依赖 Forge 网络）。 */
    interface Sender {
        void send(EntityPlayerMP player, int version, List<TrackId> ids);
    }

    private static final Sender DEFAULT_SENDER = new Sender() {
        @Override
        public void send(EntityPlayerMP player, int version, List<TrackId> ids) {
            PacketDeletedList.sendTo(player, version, ids);
        }
    };

    private static volatile Sender sender = DEFAULT_SENDER;

    static void setSenderForTest(Sender value) {
        sender = value == null ? DEFAULT_SENDER : value;
    }

    private DeletedSync() {
    }

    /**
     * 服务端关停：节拍与版本一起归零。
     *
     * <p>不归零的后果：单人退出存档再进另一个存档，{@code CatalogStore.reset()} 把账本版本清回 0，
     * 而这里还记着"上次推的就是 0"，于是新世界那份账本（非空）要等下一次删除才会发出去。
     */
    public static void reset() {
        counter = 0;
        lastVersion = -1;
    }

    /** 服务端每 tick 调一次；内部只在第 200 拍做事。 */
    public static void tick() {
        if (++counter % INTERVAL_TICKS != 0) {
            return;
        }
        int version = CatalogStore.deletedVersion();
        if (version == lastVersion) {
            return;
        }
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null) {
            // 没拿到 server 就先别记版本：记了的话这一版永远不会再被推
            return;
        }
        lastVersion = version;
        List<TrackId> ids = CatalogStore.deletedIds();
        int wire = PacketDeletedList.wireBytes(ids);
        long nowMs = System.nanoTime() / 1000000L;
        int sent = 0;
        for (EntityPlayerMP player : server.getPlayerList().getPlayers()) {
            if (!ChunkBudget.allowDeletedResponse(player.getUniqueID(), version, wire, nowMs)) {
                // 同一版本 1 秒内已经给过，或这个 tick 的响应额度用满：这一拍不再重发整份账本
                continue;
            }
            sender.send(player, version, ids);
            sent++;
        }
        // 字段名一律 ASCII（附录 C.34）：中文 Windows 的控制台是 GBK，中文 grep 不到
        Log.debug("deleted push version=" + version + " ids=" + ids.size()
            + " players=" + sent + " bytes=" + wire);
    }

    /** 给一个玩家发一份当前账本；按版本冷却与线字节额度放行才发（G9-I3）。 */
    private static void send(EntityPlayerMP player, long nowMs) {
        int version = CatalogStore.deletedVersion();
        List<TrackId> ids = CatalogStore.deletedIds();
        int wire = PacketDeletedList.wireBytes(ids);
        if (!ChunkBudget.allowDeletedResponse(player.getUniqueID(), version, wire, nowMs)) {
            Log.debug("deleted throttled player=" + player.getName() + " version=" + version
                + " ids=" + ids.size() + " bytes=" + wire);
            return;
        }
        sender.send(player, version, ids);
        Log.debug("deleted send player=" + player.getName() + " version=" + version
            + " ids=" + ids.size() + " bytes=" + wire);
    }

    /** 应答一次 {@code PacketDeletedRequest}：按版本冷却与响应额度给最新一份。 */
    public static void answer(EntityPlayerMP player) {
        answer(player, System.nanoTime() / 1000000L);
    }

    /** 单测可传假时钟的同 tick 应答入口。 */
    static void answer(EntityPlayerMP player, long nowMs) {
        if (player == null) {
            return;
        }
        send(player, nowMs);
    }
}
