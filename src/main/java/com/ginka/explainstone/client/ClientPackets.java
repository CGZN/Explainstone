package com.ginka.explainstone.client;

import com.ginka.explainstone.client.gui.GuiText;
import com.ginka.explainstone.client.gui.SpeakerScreen;
import com.ginka.explainstone.net.PacketCatalogDigest;
import com.ginka.explainstone.net.PacketDeletedList;
import com.ginka.explainstone.net.PacketFileChunk;
import com.ginka.explainstone.net.PacketOpenSpeaker;
import com.ginka.explainstone.net.PacketPlaylistCommitted;
import com.ginka.explainstone.net.PacketRejected;
import com.ginka.explainstone.net.PacketRouter;
import com.ginka.explainstone.net.PacketServerHello;
import com.ginka.explainstone.net.PacketSpeakerList;
import com.ginka.explainstone.net.PacketSpeakerState;
import com.ginka.explainstone.net.PacketSyncState;
import com.ginka.explainstone.net.PacketUploadReply;
import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 客户端对 S→C 的落点表：**每条包收下来之后做的那件事，都写在这里**。
 *
 * <p>为什么不写在网包里：{@code net} 只放线格式，它不该认识 {@code ClientSpeakerCache} 或
 * {@code SpeakerScreen}——否则专用服加载 {@code net} 时会连带加载客户端类，而且"哪条包落到哪里"
 * 散在 21 个文件里，加一条新包时只能靠翻。{@link PacketRouter} 负责把消息送到这里，
 * 送到时已经在客户端主线程上（所以这里的代码可以直接碰界面与世界）。
 *
 * <p><b>畸形包一律整份丢弃 + 一行 WARN</b>：半个快照、半张列表比没有更难查
 * （见 §4.10 的"宁可没有，也不要半份"）。丢掉之后下一次快照 / 下一拍对账会自己补上。
 */
@SideOnly(Side.CLIENT)
public final class ClientPackets {

    private ClientPackets() {
    }

    /** 客户端初始化时调一次（{@code ClientSetup.init}）。**服务端不会走到这里**。 */
    public static void register() {
        PacketRouter.bindClient(PacketServerHello.class, new PacketRouter.ClientSink() {
            @Override
            public void accept(IMessage message) {
                ClientSession.accept((PacketServerHello) message);
            }
        });
        PacketRouter.bindClient(PacketSpeakerState.class, new PacketRouter.ClientSink() {
            @Override
            public void accept(IMessage message) {
                PacketSpeakerState state = (PacketSpeakerState) message;
                // **整份丢掉**，不写半个快照：列表空、其余字段仍然有值的那种快照会被
                // 当成"服务端说没有曲目"用下去，比没有快照难查得多。
                if (dropMalformedWithChat("丢弃一份畸形的方块状态快照：", state.malformed())) {
                    return;
                }
                ClientSpeakerCache.accept(state);
            }
        });
        PacketRouter.bindClient(PacketSpeakerList.class, new PacketRouter.ClientSink() {
            @Override
            public void accept(IMessage message) {
                PacketSpeakerList list = (PacketSpeakerList) message;
                // 畸形批次整份丢弃：客户端会按版本重新要一次（见 ClientSpeakerCache）
                if (dropMalformedWithChat("丢弃一批畸形的方块曲目列表：", list.malformed())) {
                    return;
                }
                ClientSpeakerCache.acceptList(list);
            }
        });
        PacketRouter.bindClient(PacketCatalogDigest.class, new PacketRouter.ClientSink() {
            @Override
            public void accept(IMessage message) {
                PacketCatalogDigest digest = (PacketCatalogDigest) message;
                // 解析时已经把 total 退化成 ANNOUNCE：accept 会按"服务端有新版"去重问一次，
                // 所以这里只补一行日志，不拦（dropMalformed 返回 true 也不 return）
                dropMalformed("丢弃一份畸形的目录批次：", digest.malformed());
                ClientCatalog.accept(digest);
            }
        });
        PacketRouter.bindClient(PacketFileChunk.class, new PacketRouter.ClientSink() {
            @Override
            public void accept(IMessage message) {
                PacketFileChunk chunk = (PacketFileChunk) message;
                // 丢掉这一片：在途请求靠 5 秒超时重发，读半片反而会把偏移写歪
                if (dropMalformed("丢弃一片畸形的文件分片：", chunk.malformed())) {
                    return;
                }
                FileFetcher.onChunk(chunk);
            }
        });
        PacketRouter.bindClient(PacketOpenSpeaker.class, new PacketRouter.ClientSink() {
            @Override
            public void accept(IMessage message) {
                PacketOpenSpeaker open = (PacketOpenSpeaker) message;
                if (dropMalformed("丢弃一条畸形的入口包：", open.malformed())) {
                    return;
                }
                Minecraft minecraft = Minecraft.getMinecraft();
                // 已经开着同一个方块的界面就别重开（右键连点会反复 initGui、丢掉输入框焦点）
                if (minecraft.currentScreen instanceof SpeakerScreen
                    && ((SpeakerScreen) minecraft.currentScreen).pos().equals(open.pos())) {
                    return;
                }
                minecraft.displayGuiScreen(new SpeakerScreen(open.pos()));
            }
        });
        PacketRouter.bindClient(PacketPlaylistCommitted.class, new PacketRouter.ClientSink() {
            @Override
            public void accept(IMessage message) {
                PacketPlaylistCommitted committed = (PacketPlaylistCommitted) message;
                // 空列表会被界面当成"草稿转正"（列表真的清空了），比丢掉更糟
                if (dropMalformed("丢弃一条畸形的回执：", committed.malformed())) {
                    return;
                }
                SpeakerScreen.onCommitted(committed.pos(), committed.tracks());
            }
        });
        PacketRouter.bindClient(PacketSyncState.class, new PacketRouter.ClientSink() {
            @Override
            public void accept(IMessage message) {
                PacketSyncState sync = (PacketSyncState) message;
                // 下一拍（5 秒）会再问一次，丢一份不补
                if (dropMalformed("丢弃一份畸形的对账回包：", sync.malformed())) {
                    return;
                }
                SpeakerPlayback.acceptSync(sync);
            }
        });
        PacketRouter.bindClient(PacketUploadReply.class, new PacketRouter.ClientSink() {
            @Override
            public void accept(IMessage message) {
                PacketUploadReply reply = (PacketUploadReply) message;
                // 丢掉这一句，上传任务会按自己的超时收摊；读半句反而会把任务判成别的状态
                if (dropMalformed("丢弃一条畸形的上传回执：", reply.malformed())) {
                    return;
                }
                Uploader.onReply(reply);
            }
        });
        PacketRouter.bindClient(PacketDeletedList.class, new PacketRouter.ClientSink() {
            @Override
            public void accept(IMessage message) {
                PacketDeletedList list = (PacketDeletedList) message;
                // 畸形 / 超限（AUD-C3-3）：记一行 WARN 并整份丢弃，客户端保留手上那份（比"收半份"安全）
                if (dropMalformed("丢弃一份畸形的删除账本：", list.malformed())) {
                    return;
                }
                if (list.version() < 0) {
                    // 版本 -1 = 解析时判定超限/畸形（旧路径兜底），同样保留手上那份
                    return;
                }
                DeletedMirror.accept(list.version(), list.ids());
            }
        });
        PacketRouter.bindClient(PacketRejected.class, new PacketRouter.ClientSink() {
            @Override
            public void accept(IMessage message) {
                PacketRejected rejected = (PacketRejected) message;
                // 聊天栏 + 日志两条都要：玩家得知道"这次操作没生效"，排查的人得能对上服务端那一行
                String detail = rejected.detail().isEmpty() ? "-" : rejected.detail();
                String key = PacketRejected.messageKey(rejected.code());
                Log.warn("服务端拒收了这次操作：code=" + rejected.code() + " detail=" + detail);
                Minecraft minecraft = Minecraft.getMinecraft();
                EntityPlayer player = minecraft == null ? null : minecraft.player;
                if (player != null) {
                    player.sendMessage(new TextComponentTranslation(GuiText.key(key), detail));
                }
                // 界面还开着的话，别让它停在"提交中…"：状态行直接写原因
                SpeakerScreen.onRejected(GuiText.format(key, detail));
            }
        });
    }

    /**
     * 畸形包的那条聊天提示。
     *
     * <p>玩家侧得知道"刚才那条没生效"，否则他会以为是按钮没点上；同时日志里已经有一行 WARN
     * 供排查。玩家对象可能为空（正退世界），那就只留日志。
     */
    private static void chat(String key, String detail) {
        // Minecraft 实例可能还没起来 / 已经收掉（退出过程中收到迟到包）：没有它就不发聊天提示，
        // 只留上面那行 WARN。以前直接 .player 会在这种时序下 NPE，也挡住了裸 JVM 的落点单测
        Minecraft minecraft = Minecraft.getMinecraft();
        EntityPlayer player = minecraft == null ? null : minecraft.player;
        if (player != null) {
            player.sendMessage(new TextComponentTranslation(key, detail));
        }
    }
    /**
     * 畸形 S→C 包的统一出口：记一行 WARN 并回 true（调用方直接 return）。
     * prefix 保留每条包原有的提示前缀，日志字段与旧模板一致。
     */
    private static boolean dropMalformed(String prefix, String malformed) {
        if (malformed == null) {
            return false;
        }
        Log.warn(prefix + malformed);
        return true;
    }

    /** 同 {@link #dropMalformed}，再给玩家一条聊天提示（快照 / 列表这类玩家点开就可见的包）。 */
    private static boolean dropMalformedWithChat(String prefix, String malformed) {
        if (!dropMalformed(prefix, malformed)) {
            return false;
        }
        chat("msg.explainstone.state.bad", malformed);
        return true;
    }

}
