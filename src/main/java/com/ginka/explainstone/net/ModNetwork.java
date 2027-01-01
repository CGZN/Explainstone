package com.ginka.explainstone.net;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.InteractionRadius;
import com.ginka.explainstone.util.Log;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.network.NetworkRegistry;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import net.minecraftforge.fml.relauncher.Side;

/**
 * 本模组唯一的网络通道。
 *
 * <p>1.12.2 用 {@link SimpleNetworkWrapper}，没有 1.13+ 的 {@code CustomPacketPayload}。
 * 通道在 preInit 建一次（两个端都要建），之后各处只调这里的方法，不直接碰 wrapper。
 *
 * <p><b>判别器与落点都不在这里</b>：id 与"这条包归谁"在 {@link PacketIds}（一张表，单测照着它验），
 * 收到之后做什么在 {@code client.ClientPackets} / {@code server.ServerPackets}（由
 * {@link PacketRouter} 分派）。这里只做三件事：建通道、照表注册、提供发送入口。
 *
 * <p><b>加一条新包要动的地方</b>：{@link PacketIds} 加一行（id 不许复用退役号）→ 写实现
 * {@code IMessage} 的类 → 在 {@code ClientPackets} 或 {@code ServerPackets} 里登记落点。
 * 漏了最后一步，{@code PacketWireTest} 与架构检查里那条"每个包都在表里"会当场红。
 *
 * <p><b>例外：判别器 29 的动作分片</b>（G15-1）：{@link SpeakerActionFragment} 是既有
 * {@link PacketSpeakerAction} 的传输载体，不进 {@code PacketIds.ENTRIES}（那张表被
 * {@code PacketWireTest} / {@code PacketRouterTest} 钉住），在 {@link #init()} 里单独注册给
 * {@link SpeakerActionFragmentHandler}；{@link #sendToServer} 只在整条 Forge 载荷超过 32 767 字节时
 * 才把动作包切片发出。
 */
public final class ModNetwork {

    private static final String CHANNEL_NAME = Explainstone.MODID;

    private static SimpleNetworkWrapper channel;

    /** 分片传输号（客户端）：每次超限发送递增，同一玩家下区分并发的多次提交。 */
    private static final AtomicInteger NEXT_TRANSFER_ID = new AtomicInteger();

    private ModNetwork() {
    }

    public static void init() {
        SimpleNetworkWrapper net = NetworkRegistry.INSTANCE.newSimpleChannel(CHANNEL_NAME);
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            register(net, entry);
        }
        // 判别器 29：动作分片专用入口（不属于 PacketIds.ENTRIES 的 21 条，见类注释）
        net.registerMessage(SpeakerActionFragmentHandler.INSTANCE, SpeakerActionFragment.class,
            SpeakerActionFragments.DISCRIMINATOR, Side.SERVER);
        channel = net;
    }

    /**
     * 照表注册一条。
     *
     * <p>{@code SimpleNetworkWrapper} 允许"同一个 handler 实例注册给多条消息"：判别器决定反序列化成
     * 哪个类，handler 只是被调用的那一个。所以两个通用入口（{@link PacketRouter#CLIENT_HANDLER} /
     * {@link PacketRouter#SERVER_HANDLER}）就够覆盖全部 21 条，不必每条包各写一个 {@code Handler}。
     */
    private static <REQ extends IMessage> void register(SimpleNetworkWrapper net,
                                                        Class<REQ> type, int discriminator,
                                                        Side side) {
        IMessageHandler<? super REQ, ? extends IMessage> handler =
            side == Side.CLIENT ? PacketRouter.CLIENT_HANDLER : PacketRouter.SERVER_HANDLER;
        net.<REQ, IMessage>registerMessage(handler, type, discriminator, side);
    }

    private static void register(SimpleNetworkWrapper net, PacketIds.Entry entry) {
        register(net, entry.type, entry.id, entry.side);
    }

    public static SimpleNetworkWrapper channel() {
        if (channel == null) {
            throw new IllegalStateException("ModNetwork 尚未初始化（应在 preInit 调 init）");
        }
        return channel;
    }

    /**
     * 发一条 C→S 消息。{@link PacketSpeakerAction} 整条 Forge 载荷超过 32 767 字节时按
     * {@link SpeakerActionFragments} 切片走判别器 29（G15-1）；未超限仍是原来的单包、线格式不变。
     */
    public static void sendToServer(IMessage message) {
        if (message instanceof PacketSpeakerAction) {
            PacketSpeakerAction action = (PacketSpeakerAction) message;
            int wireBytes = action.wireBytes();
            if (SpeakerActionFragments.needsFragmentation(wireBytes)) {
                if (wireBytes > SpeakerActionFragments.MAX_ACTION_WIRE_BYTES) {
                    Log.warn("动作包超过上限，已丢弃 bytes=" + wireBytes
                        + " max=" + SpeakerActionFragments.MAX_ACTION_WIRE_BYTES);
                    return;
                }
                int transferId = NEXT_TRANSFER_ID.getAndIncrement();
                byte[] payload = action.encodePayload();
                List<SpeakerActionFragment> fragments =
                    SpeakerActionFragments.split(payload, transferId);
                SimpleNetworkWrapper net = channel();
                for (int i = 0; i < fragments.size(); i++) {
                    net.sendToServer(fragments.get(i));
                }
                Log.debug("动作包超限分片 bytes=" + wireBytes + " transfer=" + transferId
                    + " fragments=" + fragments.size());
                return;
            }
        }
        channel().sendToServer(message);
    }

    public static void sendTo(EntityPlayerMP player, IMessage message) {
        channel().sendTo(message, player);
    }

    /** 把状态快照推给"能看到这个方块"的玩家（64 格内，够覆盖可听范围上限 48）。 */
    public static void broadcastSpeakerState(World world, BlockPos pos,
                                             IMessage message) {
        if (world == null || world.isRemote) {
            return;
        }
        double limitSq = InteractionRadius.BROADCAST_DISTANCE_SQ;
        for (EntityPlayer raw : new ArrayList<EntityPlayer>(world.playerEntities)) {
            if (!(raw instanceof EntityPlayerMP)) {
                continue;
            }
            if (raw.getDistanceSq(pos) <= limitSq) {
                sendTo((EntityPlayerMP) raw, message);
            }
        }
    }

}
