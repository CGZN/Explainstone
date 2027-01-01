package com.ginka.explainstone.net;

import java.util.UUID;

import com.ginka.explainstone.server.ChunkBudget;
import com.ginka.explainstone.util.Log;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 服务端收 {@link SpeakerActionFragment} 的专用入口（判别器 29，G15-1）。
 *
 * <p><b>为什么不经 {@code PacketRouter} 的共享入口与 {@code ServerPackets} 落点表</b>：
 * 分片包不是一条新的方块动作，而是既有 {@link PacketSpeakerAction} 的传输载体——它不进
 * {@code PacketIds.ENTRIES}（那张表的 21 条与 10/11 方向计数被 {@code PacketWireTest}
 * 与 {@code PacketRouterTest} 钉住），由 {@code ModNetwork.init} 直接注册本处理器。
 *
 * <p><b>额度</b>：与 {@code PacketRouter.SERVER_HANDLER} 同一道入口总闸 {@link ChunkBudget#allowInbound}
 * （Netty 线程上按玩家扣，每 tick 256 包）；重组阶段的在途传输数 / 留字节上限见
 * {@link SpeakerActionReassembler}；整包重组完成后交给 {@link PacketSpeakerAction#apply}，
 * 仍扣每玩家每 tick 8 条的操作额度。
 *
 * <p><b>线程</b>：与 {@code PacketRouter.SERVER_HANDLER} 一致，切回服务端主线程再重组与派发。
 */
public final class SpeakerActionFragmentHandler implements IMessageHandler<SpeakerActionFragment, IMessage> {

    /** 注册给 {@code SimpleNetworkWrapper} 的无状态实例。 */
    public static final SpeakerActionFragmentHandler INSTANCE = new SpeakerActionFragmentHandler();

    private static final SpeakerActionReassembler REASSEMBLER = new SpeakerActionReassembler();

    private SpeakerActionFragmentHandler() {
    }

    @Override
    public IMessage onMessage(final SpeakerActionFragment message, MessageContext context) {
        final EntityPlayerMP player = context.getServerHandler().player;
        if (player == null) {
            Log.warn("发包的玩家已经不在 type=SpeakerActionFragment");
            return null;
        }
        // 与 PacketRouter.SERVER_HANDLER 同一道入口总闸：排进主线程前先按玩家扣额度
        if (!ChunkBudget.allowInbound(player.getUniqueID())) {
            return null;
        }
        if (player.getServerWorld() == null) {
            Log.warn("speaker action fragment dropped player=" + player.getName() + " why=no-world");
            return null;
        }
        player.getServerWorld().addScheduledTask(new Runnable() {
            @Override
            public void run() {
                accept(player, message);
            }
        });
        return null;
    }

    /** 主线程上收一片：重组收齐后解码成动作包，交回既有 handle（整包校验 / 23 拒收不变）。 */
    static void accept(EntityPlayerMP player, SpeakerActionFragment fragment) {
        if (player == null) {
            return;
        }
        SpeakerActionReassembler.Outcome outcome = REASSEMBLER.accept(
            player.getUniqueID(), player.getName(), fragment, System.currentTimeMillis());
        if (outcome.kind() != SpeakerActionReassembler.Outcome.Kind.COMPLETE) {
            return;
        }
        PacketSpeakerAction action = PacketSpeakerAction.decodePayload(outcome.payload());
        PacketSpeakerAction.apply(player, action);
    }

    /** 下线：丢掉该玩家未收齐的分片。 */
    public static void forget(UUID playerId) {
        REASSEMBLER.forget(playerId);
    }

    /** 服务端关停 / 单元测试：清空所有在途分片。 */
    public static void reset() {
        REASSEMBLER.reset();
    }
}
