package com.ginka.explainstone;

import com.ginka.explainstone.client.ClientSetup;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.server.CatalogStore;
import com.ginka.explainstone.server.ServerPackets;
import com.ginka.explainstone.server.ServerSettings;
import com.ginka.explainstone.server.ServerState;
import com.ginka.explainstone.server.command.CommandExplainstoneServer;

import java.io.File;

import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStartingEvent;
import net.minecraftforge.fml.common.event.FMLServerStoppingEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Explainstone and Songmelyn —— Minecraft 1.12.2 移植版。
 *
 * <p>上游是 1.21 / 26.x 的 Fabric + NeoForge 双平台实现，本项目按 1.12.2 的 API 重写。
 * 代码分五层：{@code logic} / {@code media} / {@code playback} / {@code audio} 是纯逻辑
 * （零 {@code net.minecraft} 引用、带单测），{@code server} 与 {@code client} 各自接平台 API，
 * {@code net} 只走本模组自己的通道。
 *
 * <p>{@code audio} 只有接口与"与平台无关的那半"（{@link com.ginka.explainstone.audio.AudioBackend}、
 * {@code AudioTrack}、{@code TrackAnalyzer}）；真正出声的实现是
 * {@code audio.openal}（自建 OpenAL 流式音源，用 lwjgl 与 JOrbis，**只能在客户端加载**）。
 * 客户端侧的播放调度 {@code client.SpeakerPlayback} 只认接口，不认识 OpenAL。
 */
/*
 * `acceptableRemoteVersions` 是联机版本门槛在 Forge 侧的唯一落点：
 * 不写它时 FML 的默认校验要求客户端与服务端的**版本号逐字相同**，握手直接拒收
 * （聊天栏 "Server Mod rejections: Requires version X but client has Y."，连接断开）。
 *
 * <p>当前取 `[6.2.2,7.0.0)`（决策 BZ / CF）。下限跟着"动了本地资源"的版本走：6.0.0 加方块变体
 * 抬到 6.0.0，6.0.3 换掉颂美铃的模型、贴图与判定盒又抬到 6.0.3，6.1.0 又加进广播发信器方块与
 * 特朗谱物品再抬到 6.1.0；6.2.2 删除特朗谱物品（注册表项、物品模型与贴图一并撤掉）又抬到 6.2.2。
 * 协议号仍是 4：没有"追加字段 + 读不到取默认"的兜底，所以**与 5.x 及更老双向都不通**。
 * 6.0.1 / 6.0.2 只换配方 JSON——配方是服务端注册表里的事、两端不一致也照样连得上——
 * 那两版没有跟着动下限。6.1.1 / 6.2.0 / 6.2.1 只改客户端资源引用、界面与显示名，注册表与协议未动，
 * 下限保持 6.1.0。
 * 下限由"两端必须一致的本地资源与判定"决定——外观、碰撞箱与选中框都是**客户端本地**的东西，
 * 两端不一致时同一个方块长得不一样、能点到的地方也不一样；与其"能连但看着不一样"，不如在
 * 握手阶段就明确拒掉。**凡改模型、贴图或判定盒，就把下限抬到当版。**
 *
 * <p>上限 `7.0.0` 目前只是"下一代"的占位：6.x 线还没有 7.x 计划。
 *
 * <p>区间左闭右开，**上限必须高于本版**（否则会把自己拒掉）。这个范围由**客户端与服务端两侧
 * 各自的 jar** 提供，判定时两边都会检查。
 */
@Mod(modid = Explainstone.MODID, name = Explainstone.NAME, version = Explainstone.VERSION,
     acceptableRemoteVersions = "[6.2.2,7.0.0)",
     acceptedMinecraftVersions = "[1.12,1.13)")
public class Explainstone {

    public static final String MODID = "explainstone";
    public static final String NAME = "Explainstone";
    public static final String VERSION = "6.7.5";

    /** 客户端聊天行首的标识。**不翻译**：它是标识不是句子；放在一处，免得两处各写一遍。 */
    public static final String CHAT_PREFIX = "\u00A7b[Explainstone] \u00A7r";

    /** preInit 时记录，供客户端初始化使用（1.12.2 没有 FMLPaths）。 */
    public static File configDir;

    /**
     * 投放口目录名：{@code config/explainstone/music/}。**两端同名**（单人存档里是同一个目录）。
     *
     * <p>它只管"发现"：文件放进去、扫描按名字登记；播放按内容 id 从曲库取（见
     * {@link com.ginka.explainstone.logic.LibraryFiles}）。**它不是播放源**——里面是名字，不是身份。
     */
    public static final String MUSIC_DIR = "music";

    /**
     * 内容实体库目录名：{@code config/explainstone/store/}，文件是 {@code <sha1>.ogg}。
     *
     * <p>**客户端也读它**：单人存档里两端共用同一个 {@code config/}，它就是本机曲库。两端拼路径
     * 都从这里取，不能各写一个字面量。
     */
    public static final String STORE_DIR = "store";

    /**
     * 下载缓存目录名：{@code config/explainstone/cache/}，文件同样是 {@code <sha1>.ogg}。
     *
     * <p>只在客户端有意义（服务端从不读）：从别人的服取回来的内容先落这里，按 id 校验过才留下。
     * {@code /es adoptcache} 会把它收进 {@code store/}。
     */
    public static final String CACHE_DIR = "cache";

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        configDir = event.getModConfigurationDirectory();
        // 触发 CreativeTabs 的构造登记（必须在方块设置 creativeTab 之前）
        ExplainstoneTab.INSTANCE.getClass();
        ModBlocks.register();
        // 网络通道两个端都要建；判别器与方向在 PacketIds 那张表里，照着注册
        ModNetwork.init();
        // C→S 的落点表。两端都登记没坏处：服务端的 Side 决定了它只在服务端被调用
        ServerPackets.register();
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        if (event.getSide().isClient()) {
            clientInit();
        }
    }

    /**
     * 服务端启动：注册管理命令。
     *
     * <p>只给控制台 / RCON / 命令方块用——装了本模组的玩家在聊天栏里敲 {@code /explainstone} 会先被
     * 客户端命令拦住，玩家侧走 {@code /es server …} 的包通道。两条入口共用 {@code AdminService}。
     */
    @Mod.EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        event.registerServerCommand(new CommandExplainstoneServer());
        // 启动时清扫一次 `store/`——残片（`.part` / `.copy`）与没有任何条目引用的实体
        // 挪进 `rejected/`（不是删：它们可能是某次事故里唯一一份真身）。
        // 索引丢了（闸触发）时只挪残片，实体一个都不动，见 CatalogStore#sweepOrphansAsync
        // 列目录与挪文件交给后台 explainstone-sweep（决策 DN：启动路径不阻塞服务端线程）
        CatalogStore.sweepOrphansAsync("startup");
        // 设置首次读取也交给后台 explainstone-settings（决策 DN）：读完由 tick 的 applyLoaded 应用，
        // 加载完成前所有调用方按默认值运行
        ServerSettings.loadAsync();
    }

    /**
     * 服务端关停：清掉所有 {@code static} 运行时状态（见 {@link ServerState}）。
     *
     * <p>单人游戏退出存档时 IntegratedServer 也会走这个事件，所以"换存档后列表全是上一个存档的歌"
     * 这类问题在这里收口。**只清内存，不动磁盘**——`index.ndjson` / `store/` / `music/` 是持久数据。
     */
    @Mod.EventHandler
    public void serverStopping(FMLServerStoppingEvent event) {
        ServerState.reset();
    }

    /** 单独抽出来标 SideOnly，服务端调用时方法体已被剥离，不会加载客户端类。 */
    @SideOnly(Side.CLIENT)
    private void clientInit() {
        ClientSetup.init(configDir);
    }
}
