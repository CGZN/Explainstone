package com.ginka.explainstone.client;

import java.io.File;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.audio.openal.OpenAlBackend;
import com.ginka.explainstone.client.gui.ConfirmScreen;
import com.ginka.explainstone.client.gui.UploadScreen;
import com.ginka.explainstone.logic.LocalServerKey;
import com.ginka.explainstone.logic.RejectGate;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketClientHello;
import com.ginka.explainstone.net.Protocol;
import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 客户端初始化：注册调试命令与 tick 回调。
 *
 * <p>整个类标 {@code @SideOnly(CLIENT)}，服务端不会加载。
 *
 * <p>没有"运行时资源包"这一步：曲目由 {@link TrackLibrary} 扫目录得到，
 * 播放由 {@link SpeakerPlayback} 直接读文件流。</p>
 */
@SideOnly(Side.CLIENT)
public final class ClientSetup {

    /** 配置目录与连接期状态：init 装好目录，tick 按会话读写。 */
    private static final class State {
        /**
         * 投放口：config/explainstone/music。
         *
         * <p>**它不是播放源**。放进来只是让扫描按名字登记；播放、提交前判"本机有没有"
         * 都按内容 id 走曲库（{@link TrackLibrary#fileOf}）。单人存档里这个目录同时是服务端的投放口
         * ——两端共用同一个 config。
         */
        File musicDir;
        /**
         * 从别的服取回来的曲库：config/explainstone/cache/{@code <sha1>.ogg}。
         *
         * <p>为什么不再下进 {@code music/}：那里是"玩家自己的歌"，混进别人服里下发的东西之后
         * 就分不清哪些是本地曲源、哪些是缓存，`/es reload` 与上传源也会互相污染。
         *
         * <p>为什么单人不用它：单人存档里服务端就在同一进程，它的实体库（{@code store/}）就是本机
         * 曲库，客户端直读即可（{@link TrackLibrary#setStoreDir}）；再抄一份到 {@code cache/}
         * 只是白占一倍盘。
         */
        File cacheDir;
        /**
         * 这次连接上报过 {@code ClientHello} 没有。
         *
         * <p>不用登录事件而用 tick 里的"第一次看到玩家"：1.12.2 的登录事件在单人/多人两条路径上
         * 触发时机不一样，而 {@code player != null} 是所有路径的共同点。离开世界时清掉。
         */
        boolean helloSent;
        /** 注册进客户端命令表的那个实例：延迟时长的那条等待队列由它推进（见 {@code tickDeferred}）。 */
        CommandExplainstone commands;
    }

    private static final State STATE = new State();

    /** 投放口目录（{@code config/explainstone/music}）。 */
    public static File musicDir() {
        return STATE.musicDir;
    }

    /** 取回缓存目录（{@code config/explainstone/cache}）。 */
    public static File cacheDir() {
        return STATE.cacheDir;
    }

    private ClientSetup() {
    }

    public static void init(File configDir) {
        // S→C 的落点表：必须在收到任何包之前登记好（init 早于进世界）
        ClientPackets.register();
        File modDir = new File(configDir, Explainstone.MODID);
        STATE.musicDir = new File(modDir, Explainstone.MUSIC_DIR);
        if (!STATE.musicDir.exists() && !STATE.musicDir.mkdirs()) {
            Log.error("无法创建音频文件目录: " + STATE.musicDir.getAbsolutePath());
        }
        STATE.cacheDir = new File(modDir, Explainstone.CACHE_DIR);
        if (!STATE.cacheDir.exists() && !STATE.cacheDir.mkdirs()) {
            Log.error("无法创建下载缓存目录: " + STATE.cacheDir.getAbsolutePath());
        }
        // 音频层与播放调度只在这里装一次：解码/出声归 audio 包，扫描/对账/粒子归 SpeakerPlayback。
        // 顺序有讲究——onTrackDirChanged() 清的是解码缓存，必须在分析器装好之后才有意义。
        OpenAlBackend backend = new OpenAlBackend();
        TrackAnalysisCache.install(backend);
        SpeakerPlayback.install(backend);
        // 方块播放（扫描驱动）与命令行播放都要从这里找曲目
        SpeakerPlayback.onTrackDirChanged();
        // 界面列表的数据源（扫目录，不再生成资源包）；缓存目录给它，用来按 id 找已下载的文件
        TrackLibrary.setMusicDir(STATE.musicDir);
        TrackLibrary.setCacheDir(STATE.cacheDir);
        // 启动清理交给下载落地线程（决策 DQ ⑥）：主线程只交路径，不 listFiles、不删文件；
        // 清的是上次进程遗留的 *.ogg.part，已完成 <sha1>.ogg 不动
        CacheStore.cleanupPartials();
        // 内容实体库：单人里就是服务端那份（共用一个 config，客户端只读）；多人下命中能省一次下载
        TrackLibrary.setStoreDir(new File(modDir, Explainstone.STORE_DIR));
        // 本机目录索引（上传界面 / 自动上传共用的后台扫描）
        LocalMusicIndex.setDir(STATE.musicDir);
        // 拒收区只给上传页看"不见了的那几首"去哪了（§4.13 U32）：直接读 music/ 旁边那一格，
        // 不建目录——多人服上本机没有它，快照就是空的
        LocalMusicIndex.setRejectDir(new File(STATE.musicDir.getParentFile(), "rejected"));
        // 本地音频索引（决策 DO）：只交路径，读盘 / 写盘都在 LocalIndexStore 的后台线程异步完成，
        // init 主线程不碰索引文件；加载完成后再由 LocalMusicIndex 对账与预哈希
        LocalMusicIndex.setIndexFile(new File(modDir, "local-index.ndjson"));
        STATE.commands = new CommandExplainstone(STATE.musicDir);
        ClientCommandHandler.instance.registerCommand(STATE.commands);
        MinecraftForge.EVENT_BUS.register(new Ticker());
    }

    /**
     * 需要玩家回答"这首服务端删过，还传吗"时弹一个确认框。
     *
     * <p>三条约束：
     * <ul>
     *   <li>**不抢已有界面**：玩家正开着背包/聊天/别的页时先不弹，等他关掉（待答状态会保留，
     *       不算超时）——把游戏里的界面顶掉比晚两秒问更烦人；</li>
     *   <li>上传页开着时就用它当父页：回答完回到这一页，行状态已经变了；</li>
     *   <li>每 tick 都问一次 {@code confirmToken()}，但同一个待答只弹一次——弹出来的那一帧
     *       父页就不再是 null/UploadScreen，条件自然不成立。</li>
     * </ul>
     *
     * <p>框挂着但队头已经换人（超时取消 / 被摘 / 已答）：收起旧框，下一 tick 再按新队头弹。
     * 不收起的话旧框上的按钮会对着下一首作答。
     */
    private static void maybeAskConfirm(Minecraft minecraft) {
        final int token = Uploader.confirmToken();
        GuiScreen current = minecraft.currentScreen;
        if (current instanceof ConfirmScreen) {
            if (((ConfirmScreen) current).token() != token) {
                ((ConfirmScreen) current).dismiss();
            }
            return;
        }
        final String name = Uploader.confirmName();
        if (name == null) {
            return;
        }
        if (current != null && !(current instanceof UploadScreen)) {
            return;
        }
        // 超时从"上屏"这一刻算：上面的两个 return 意味着框还没弹，那段等待不能算进 60 秒
        Uploader.markConfirmShown();
        minecraft.displayGuiScreen(ConfirmScreen.deletedContent(current, name, token,
            new ConfirmScreen.Answer() {
                @Override
                public void onAnswer(boolean yes) {
                    // 带回弹框时那条任务的号：队头若已换热，Uploader 会丢弃这个迟到的回答
                    Uploader.answerConfirm(token, yes);
                }
            }));
    }

    /**
     * 远端连接对应的本地音频索引作用域键（拿不到 / 非法返回 null）。
     *
     * <p>1.12.2 的 ServerData 没有独立端口字段，地址与端口都写在 {@code serverIP} 里
     * （{@code host} / {@code host:port} / {@code [ipv6]:port}）；这里只做纯字符串解析，
     * 不走 {@code ServerAddress.fromString}（它会做 SRV DNS 查询，不能在 tick 主线程阻塞）。
     */
    private static String remoteScope(ServerData data) {
        if (data == null || data.serverIP == null) {
            return null;
        }
        String address = data.serverIP.trim();
        if (address.isEmpty()) {
            return null;
        }
        String host = address;
        int port = 0;
        if (address.startsWith("[")) {
            int close = address.indexOf(']');
            if (close < 0) {
                return null;
            }
            host = address.substring(1, close);
            String rest = address.substring(close + 1).trim();
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":")) {
                    return null;
                }
                port = parseScopePort(rest.substring(1).trim());
                if (port < 0) {
                    return null;
                }
            }
        } else {
            int colon = address.indexOf(':');
            if (colon >= 0) {
                if (address.indexOf(':', colon + 1) >= 0) {
                    // 未加方括号的裸 IPv6 无法区分主机与端口：按无效地址处理（绝不猜键）
                    return null;
                }
                host = address.substring(0, colon);
                port = parseScopePort(address.substring(colon + 1).trim());
                if (port < 0) {
                    return null;
                }
            }
        }
        return LocalServerKey.remote(host, port);
    }

    /** 解析端口文字；非数字 / 空串返 -1（越界值交给 LocalServerKey.remote 判 null）。 */
    private static int parseScopePort(String text) {
        if (text.isEmpty() || text.length() > 5) {
            return -1;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        return Integer.parseInt(text);
    }

    private static final class Ticker {
        @SubscribeEvent
        public void onClientTick(TickEvent.ClientTickEvent event) {
            if (event.phase == TickEvent.Phase.END) {
                Minecraft minecraft = Minecraft.getMinecraft();
                boolean inWorld = minecraft != null && minecraft.world != null
                    && minecraft.player != null;
                // 本地音频索引按服务器分账（决策 DO）：进世界 / 换服时切活动账本，离开世界置空。
                // 必须赶在 ClientCatalog.tick 之前：新服的首个目录包要在正确的账本上对账；
                // 单人固定 local，远端按 ServerData 地址与端口，拿不到 / 非法时为 null（不猜键混账）。
                String scope = null;
                if (inWorld) {
                    scope = minecraft.isSingleplayer()
                        ? LocalServerKey.local() : remoteScope(minecraft.getCurrentServerData());
                }
                LocalMusicIndex.setActiveScope(scope);
                // 换服 / 回主菜单：**先**推进会话代次并清掉尚未补投的旧回调，再 flushPending。
                // 顺序反过来的话，上一会话排队的回调会在本 tick 被补投到 Minecraft 调度队列里，
                // 随后 reset 清不到它们，旧世界回调就会在新会话里执行（G9-C3）。
                if (!inWorld) {
                    ClientThreads.reset();
                }
                // 先把后台线程排回主线程的任务按原顺序补投（Minecraft 实例恢复后不丢任务）
                ClientThreads.flushPending();
                // 先同步服务端列表（可能触发重扫），再让引擎按最新列表建源
                ClientCatalog.tick(minecraft);
                // 名单请求的节流补发：版本在节流窗口内连续变化时，到点后拉最新那一版
                ClientSpeakerCache.tick();
                SpeakerPlayback.tick();
                // 上传任务：换世界/断线时作废，其余时候推进分片
                if (!inWorld) {
                    Uploader.reset();
                    // 断线 / 换服：取消活动取回任务、清手动等待表并作废缓存令牌（决策 DQ 第 4 批）
                    FileFetcher.reset();
                    // 删除账本只属于**当前这台服务器**：换服/回主菜单即作废（A 服删过不代表 B 服删过）
                    DeletedMirror.reset();
                    // 当前操作目标与"等时长"的等待队列都属于上一个世界/连接
                    CommandExplainstone.reset();
                    // 拒收回包的目标关联也不跨世界保留
                    RejectGate.reset();
                    // 缓存校验也按会话隔离：推进代次，旧会话的迟到结果不删新会话的缓存，
                    // 同时清掉 RUNNING，避免取消在途后同一首永远被挡在"正在算"外面（G9-C3）
                    CacheVerifier.reset();
                    // 换服/回主菜单时把上一个服的身份清掉，否则单人里的 OP 会带进别人的服
                    if (STATE.helloSent || ClientSession.isKnown()) {
                        STATE.helloSent = false;
                        ClientSession.reset();
                    }
                } else {
                    // 每次连接报一次协议版本。服务端据此提醒"两侧版本不一致"
                    if (!STATE.helloSent) {
                        STATE.helloSent = true;
                        ModNetwork.sendToServer(
                            new PacketClientHello(Protocol.PROTOCOL_VERSION, Explainstone.VERSION));
                    }
                    Uploader.tick();
                    // 删除账本：**握手确认服务端会这个包之后才要**（见 ClientSession.accept）。
                    // 这里只补一次"还没收到过"的兜底——那份请求万一丢了，2 秒节流内会再问一次，
                    // 不会刷包，也不会对着老服务端乱发（request 内部会挡）
                    if (DeletedMirror.version() < 0) {
                        DeletedMirror.request(false);
                    }
                    // 投放口新文件自动上传：一趟只处理一个，与手工上传共用同一条通道
                    AutoUploader.tick();
                    // `/es status` 没量到时长时排的那条等待：在本 tick 上查结果、补报（不再另起线程）
                    if (STATE.commands != null) {
                        STATE.commands.tickDeferred();
                    }
                    // "服务端删过这首"的确认框：在这里弹而不是在上传页里弹——
                    // 玩家可能已经把上传页关掉去干别的了，那一首仍然等着他回答
                    maybeAskConfirm(minecraft);
                }
            }
        }
    }
}
