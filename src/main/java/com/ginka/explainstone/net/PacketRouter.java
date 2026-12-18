package com.ginka.explainstone.net;

import java.util.HashMap;
import java.util.Map;

import com.ginka.explainstone.server.ChunkBudget;
import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 网包的**落点注册表**：{@code net} 只认线格式，收下来之后交给谁由这里决定。
 *
 * <p><b>为什么不再在包里写 {@code Handler}</b>：1.12.2 的 {@code SimpleNetworkWrapper} 允许
 * "一个 handler 类注册给多条消息"（判别器决定反序列化成哪个类，handler 只是被调用的那个）。
 * 于是 21 个包内各自的 {@code static class Handler} 可以收成两个通用入口：
 * <ul>
 *   <li>S→C 一律在客户端主线程执行，落点在 {@code client.ClientPackets}；</li>
 *   <li>C→S 一律在服务端主线程执行，落点在 {@code server.ServerPackets}。</li>
 * </ul>
 * 好处有两个：{@code net} 不再 import {@code client}（这条边界现在由
 * {@code arch.ImportRulesTest} 盯着）；"回主线程"这件事只写一遍，不会某个包漏掉。
 *
 * <p><b>没登记的包怎么办</b>：记一行 WARN 然后丢掉。这比在 Netty 线程上抛异常好——
 * 抛出去等于让玩家断线，而"服务端发了、客户端不认识"在协议号一致的版本里本来就不该发生，
 * 真发生了也是"少一条提示"而不是"掉线"。这条兜底正是 {@link Protocol#PROTOCOL_VERSION} 的门槛
 * 从"逐字段兼容"改成"整代不兼容"之后仍然需要它的理由：门槛管得住握手，管不住手滑。
 *
 * <p><b>C→S 有两道闸</b>：本类的 {@code SERVER_HANDLER} 先在 Netty 线程上按玩家扣
 * {@link ChunkBudget#allowInbound}（排进主线程队列的总包数），各条包的落点再扣自己那类额度
 * （见 {@code server.ServerPackets}）。
 */
public final class PacketRouter {

    /** 客户端落点：拿到消息，已经在客户端主线程。 */
    public interface ClientSink {
        void accept(IMessage message);
    }

    /** 服务端落点：拿到消息与发包的玩家，已经在服务端主线程。 */
    public interface ServerSink {
        void accept(EntityPlayerMP player, IMessage message);
    }

    private static final Map<Class<?>, ClientSink> CLIENT_SINKS = new HashMap<Class<?>, ClientSink>();
    private static final Map<Class<?>, ServerSink> SERVER_SINKS = new HashMap<Class<?>, ServerSink>();

    /** S→C 的统一入口（{@code ModNetwork} 把它按 {@link PacketIds.Entry} 注册给每条 S→C 包）。 */
    public static final IMessageHandler<IMessage, IMessage> CLIENT_HANDLER =
        new IMessageHandler<IMessage, IMessage>() {
            @Override
            public IMessage onMessage(final IMessage message, MessageContext context) {
                final ClientSink sink = CLIENT_SINKS.get(message.getClass());
                if (sink == null) {
                    // 类名进日志：这条 WARN 的全部价值就是"哪条包没人接"
                    Log.warn("未登记的客户端入口 type=" + message.getClass().getSimpleName());
                    return null;
                }
                // 一律回主线程：落点要读世界、写缓存、开界面，都只能在渲染线程上做
                Minecraft.getMinecraft().addScheduledTask(new Runnable() {
                    @Override
                    public void run() {
                        sink.accept(message);
                    }
                });
                return null;
            }
        };

    /** C→S 的统一入口。玩家身份在 Netty 线程上取好，再连同消息一起交给主线程。 */
    public static final IMessageHandler<IMessage, IMessage> SERVER_HANDLER =
        new IMessageHandler<IMessage, IMessage>() {
            @Override
            public IMessage onMessage(final IMessage message, MessageContext context) {
                final ServerSink sink = SERVER_SINKS.get(message.getClass());
                if (sink == null) {
                    Log.warn("未登记的服务端入口 type=" + message.getClass().getSimpleName());
                    return null;
                }
                final EntityPlayerMP player = context.getServerHandler().player;
                if (player == null) {
                    Log.warn("发包的玩家已经不在 type=" + message.getClass().getSimpleName());
                    return null;
                }
                // 入口总闸：在 Netty 线程上、排进主线程调度队列之前先按玩家扣额度。
                // 没有这道闸，改过的客户端按网络速率刷包，主线程调度队列就跟着无限长。
                // 超额静默丢弃（正常客户端最坏突发也只有卡顿后补发的几十片分片）。
                if (!ChunkBudget.allowInbound(player.getUniqueID())) {
                    return null;
                }
                player.getServerWorld().addScheduledTask(new Runnable() {
                    @Override
                    public void run() {
                        sink.accept(player, message);
                    }
                });
                return null;
            }
        };

    private PacketRouter() {
    }

    /** 登记一条 S→C 的落点。**同一个类登记两次是错的**（后一次会悄悄覆盖前一次）。 */
    public static void bindClient(Class<? extends IMessage> type, ClientSink sink) {
        ClientSink previous = CLIENT_SINKS.put(type, sink);
        if (previous != null) {
            Log.warn("客户端入口被重复登记 type=" + type.getSimpleName());
        }
    }

    /** 登记一条 C→S 的落点。 */
    public static void bindServer(Class<? extends IMessage> type, ServerSink sink) {
        ServerSink previous = SERVER_SINKS.put(type, sink);
        if (previous != null) {
            Log.warn("服务端入口被重复登记 type=" + type.getSimpleName());
        }
    }

    /** 单元测试用：这张表不清，同一进程里连着跑两个用例会互相看见对方的登记。 */
    public static void clearForTest() {
        CLIENT_SINKS.clear();
        SERVER_SINKS.clear();
    }

    /** 单元测试与诊断用：已登记条数。 */
    public static int clientSinkCount() {
        return CLIENT_SINKS.size();
    }

    public static int serverSinkCount() {
        return SERVER_SINKS.size();
    }

    /** 单元测试与诊断用：这个类有没有落点。 */
    public static boolean hasClientSink(Class<? extends IMessage> type) {
        return CLIENT_SINKS.containsKey(type);
    }

    public static boolean hasServerSink(Class<? extends IMessage> type) {
        return SERVER_SINKS.containsKey(type);
    }

    /**
     * 单元测试用：直接取已登记的客户端落点（没有则 null），**不经过** Netty / 主线程调度。
     *
     * <p>为什么需要它：{@code CLIENT_HANDLER} 一进来就 {@code Minecraft.getMinecraft().addScheduledTask}，
     * 裸 JVM 里没有那个实例；而"畸形包整份丢弃且不改状态"要测的正是落点本身那几行判断。
     */
    public static ClientSink clientSinkForTest(Class<? extends IMessage> type) {
        return CLIENT_SINKS.get(type);
    }

    /** 单元测试用：直接取已登记的服务端落点（没有则 null）。 */
    public static ServerSink serverSinkForTest(Class<? extends IMessage> type) {
        return SERVER_SINKS.get(type);
    }
}
