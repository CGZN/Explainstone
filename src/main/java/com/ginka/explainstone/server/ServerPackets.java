package com.ginka.explainstone.server;

import com.ginka.explainstone.net.PacketAdminAction;
import com.ginka.explainstone.net.PacketCatalogDigest;
import com.ginka.explainstone.net.PacketCatalogRequest;
import com.ginka.explainstone.net.PacketClientHello;
import com.ginka.explainstone.net.PacketDeletedRequest;
import com.ginka.explainstone.net.PacketFileRequest;
import com.ginka.explainstone.net.PacketRouter;
import com.ginka.explainstone.net.PacketSpeakerAction;
import com.ginka.explainstone.net.PacketSyncRequest;
import com.ginka.explainstone.net.PacketUploadChunk;
import com.ginka.explainstone.net.PacketUploadDone;
import com.ginka.explainstone.net.PacketUploadQuery;
import com.ginka.explainstone.util.Log;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 服务端对 C→S 的落点表：**每条包收下来之后做的那件事，都写在这里**。
 *
 * <p>与 {@code client.ClientPackets} 对称：{@code net} 只放线格式，{@link PacketRouter} 把消息
 * 连同发包的玩家一起送到这里，送到时已经在服务端主线程上（可以直接读目录、写盘、发聊天）。
 *
 * <p><b>每个落点都先扣额度</b>（见 {@link ChunkBudget}）：入口总闸在 {@code PacketRouter}
 * （每玩家每 tick 最多 256 个包进主线程队列），这里再按包的种类分开计——分片/上传/操作包有
 * 自己的大额度，目录、账本、对账请求与握手走元数据窗口（{@link ChunkBudget#allowMeta}），
 * 管理动作单独一条。**畸形包也扣同一格额度**：它虽然什么都不改，但会写一行 WARN；不扣额度
 * 就等于留了一条刷日志的路。超额**静默丢弃**——回包只会让改过的客户端立刻重发。
 *
 * <p>三处畸形包处理得不一样，是刻意的：
 * <ul>
 *   <li>询问 / 请求类（目录、上传询问）→ 丢掉 + WARN。它只是"再问一次"的成本；</li>
 *   <li>动作类（{@code PacketSpeakerAction}）→ 由包里那条路径回 {@code PacketRejected}，
 *       玩家得知道"这次没生效"；</li>
 *   <li>握手 → 只记 WARN，不拦。对面读不懂版本时，FML 的门槛已经在更早一步拦掉了。</li>
 * </ul>
 */
public final class ServerPackets {

    private ServerPackets() {
    }

    /** 模组初始化时调一次（与 {@code ModNetwork.init()} 同一个时机，两个端都会走）。 */
    public static void register() {
        PacketRouter.bindServer(PacketSpeakerAction.class, new PacketRouter.ServerSink() {
            @Override
            public void accept(EntityPlayerMP player, IMessage message) {
                // 操作包整包限速（含畸形包）在 PacketSpeakerAction.handle 开头扣，与动作分支无关
                PacketSpeakerAction.apply(player, (PacketSpeakerAction) message);
            }
        });
        PacketRouter.bindServer(PacketClientHello.class, new PacketRouter.ServerSink() {
            @Override
            public void accept(EntityPlayerMP player, IMessage message) {
                if (!ChunkBudget.allowMeta(player.getUniqueID())) {
                    return;
                }
                PacketClientHello.apply(player, (PacketClientHello) message);
            }
        });
        PacketRouter.bindServer(PacketCatalogRequest.class, new PacketRouter.ServerSink() {
            @Override
            public void accept(EntityPlayerMP player, IMessage message) {
                if (!ChunkBudget.allowMeta(player.getUniqueID())) {
                    return;
                }
                PacketCatalogRequest request = (PacketCatalogRequest) message;
                if (request.malformed() != null) {
                    Log.warn("丢弃一条畸形的目录请求 player=" + player.getName()
                        + " reason=" + request.malformed());
                    return;
                }
                PacketCatalogDigest.sendCatalog(player, request.knownVersion(), request.capabilities());
            }
        });
        PacketRouter.bindServer(PacketUploadQuery.class, new PacketRouter.ServerSink() {
            @Override
            public void accept(EntityPlayerMP player, IMessage message) {
                PacketUploadQuery query = (PacketUploadQuery) message;
                if (query.malformed() != null) {
                    // 畸形分支不走 UploadStore.onQuery，额度要在这里扣（否则畸形包可以无限刷 WARN）
                    if (!ChunkBudget.allowMeta(player.getUniqueID())) {
                        return;
                    }
                    Log.warn("丢弃一条畸形的上传询问 player=" + player.getName()
                        + " reason=" + query.malformed());
                    return;
                }
                UploadStore.onQuery(player, query);
            }
        });
        PacketRouter.bindServer(PacketUploadChunk.class, new PacketRouter.ServerSink() {
            @Override
            public void accept(EntityPlayerMP player, IMessage message) {
                PacketUploadChunk chunk = (PacketUploadChunk) message;
                if (chunk.malformed() != null) {
                    if (!ChunkBudget.allowMeta(player.getUniqueID())) {
                        return;
                    }
                    Log.warn("丢弃一条畸形的上传分片 player=" + player.getName()
                        + " reason=" + chunk.malformed());
                    return;
                }
                UploadStore.onChunk(player, chunk);
            }
        });
        PacketRouter.bindServer(PacketUploadDone.class, new PacketRouter.ServerSink() {
            @Override
            public void accept(EntityPlayerMP player, IMessage message) {
                PacketUploadDone done = (PacketUploadDone) message;
                if (done.malformed() != null) {
                    if (!ChunkBudget.allowMeta(player.getUniqueID())) {
                        return;
                    }
                    Log.warn("丢弃一条畸形的上传收尾 player=" + player.getName()
                        + " reason=" + done.malformed());
                    return;
                }
                UploadStore.onDone(player, done);
            }
        });
        PacketRouter.bindServer(PacketFileRequest.class, new PacketRouter.ServerSink() {
            @Override
            public void accept(EntityPlayerMP player, IMessage message) {
                PacketFileRequest request = (PacketFileRequest) message;
                if (request.malformed() != null) {
                    if (!ChunkBudget.allowMeta(player.getUniqueID())) {
                        return;
                    }
                    // 不回"没有"：那会把这首记成 60 秒内不存在，畸形的空包不该有这个后果
                    Log.warn("丢弃一条畸形的取文件请求 player=" + player.getName()
                        + " reason=" + request.malformed());
                    return;
                }
                PacketFileRequest.apply(player, request);
            }
        });
        PacketRouter.bindServer(PacketSyncRequest.class, new PacketRouter.ServerSink() {
            @Override
            public void accept(EntityPlayerMP player, IMessage message) {
                if (!ChunkBudget.allowMeta(player.getUniqueID())) {
                    return;
                }
                PacketSyncRequest request = (PacketSyncRequest) message;
                if (request.malformed() != null) {
                    // 下一拍（5 秒）客户端自己会再问一次，这里丢掉就行
                    Log.warn("丢弃一条畸形的对账请求 player=" + player.getName()
                        + " reason=" + request.malformed());
                    return;
                }
                PacketSyncRequest.apply(player, request);
            }
        });
        PacketRouter.bindServer(PacketAdminAction.class, new PacketRouter.ServerSink() {
            @Override
            public void accept(EntityPlayerMP player, IMessage message) {
                if (!ChunkBudget.allowAdmin(player.getUniqueID())) {
                    return;
                }
                PacketAdminAction action = (PacketAdminAction) message;
                String target = action.target();
                AdminService.run(player, action.actionId(),
                    target.isEmpty() ? new String[0] : new String[] {target});
            }
        });
        PacketRouter.bindServer(PacketDeletedRequest.class, new PacketRouter.ServerSink() {
            @Override
            public void accept(EntityPlayerMP player, IMessage message) {
                if (!ChunkBudget.allowMeta(player.getUniqueID())) {
                    return;
                }
                DeletedSync.answer(player);
            }
        });
    }
}
