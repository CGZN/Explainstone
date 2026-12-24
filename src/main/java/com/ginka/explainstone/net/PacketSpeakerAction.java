package com.ginka.explainstone.net;

import java.util.List;
import java.util.Locale;

import com.ginka.explainstone.block.SpeakerBlock;
import com.ginka.explainstone.logic.SubmitAndPlay;
import com.ginka.explainstone.logic.TrackListPayload;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.playback.PlaybackTimeline;
import com.ginka.explainstone.server.CatalogStore;
import com.ginka.explainstone.server.ChunkBudget;
import com.ginka.explainstone.server.Permissions;
import com.ginka.explainstone.speaker.PlayMode;
import com.ginka.explainstone.tile.SpeakerTileEntity;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.MessageKey;

import io.netty.buffer.ByteBuf;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 客户端 → 服务端：讲解石界面上的一次操作。
 *
 * <p>四个字段装下所有动作，新增动作只需要加常量与 {@link #handle} 里的分支，不需要新包。
 *
 * <p><b>选曲传整份列表而不是下标</b>：勾选集合由客户端算（全选、反选、单点切换都在客户端
 * 完成），服务端只负责存。原因有二——服务端不知道客户端目录里有什么；下标会随目录变化错位。
 *
 * <p><b>服务端一律不信任客户端</b>：距离、方块类型、方块实体类型、曲目名合法性、列表长度
 * 全部在这里复核；数值越界由 {@code SpeakerTileEntity} 的 setter 再 clamp 一次。
 *
 * <p><b>不合格就整包拒收</b>：包畸形、动作号不认识、名单超长 / 超量 / 含非法名字、目录不可信时还想改列表，
 * 一律**在改动任何状态之前**拒收——服务端一个字段都不改，日志一行 WARN，回一条
 * {@link PacketRejected} 让玩家当场知道"这次没生效、为什么"。
 * 把不合格的包"能救就救"（超长当空列表、超量截断、非法名只丢那一条）只会得到
 * "点了没用 / 勾了不播 / 列表自己变空"，日志里也没有一句对得上的话。
 * 只有**数值**越界（音量、范围、模式号）仍然 clamp：那是可以在服务端定义域里安全表达的输入。
 */
public class PacketSpeakerAction implements IMessage {

    /** text = 勾选的曲目名，换行分隔。 */
    public static final byte SET_TRACKS = 0;
    public static final byte SET_VOLUME = 1;
    public static final byte SET_RANGE = 2;
    /** value = {@link PlayMode} 的 ordinal。 */
    public static final byte SET_MODE = 3;
    /**
     * id 4 是旧界面的"切下一个模式"，**已退役、不复用**。
     */
    public static final byte PLAY = 5;
    /** 暂停：保留列表位置，不保留播放进度（A1 不能 seek，见 PLAN 决策 M）。 */
    public static final byte PAUSE = 6;
    /** 停止：位置归零。 */
    public static final byte STOP = 7;
    /**
     * 客户端上报当前曲目的总 tick 数（**只兜底，且只作用于这个方块**）。
     *
     * <p>时长优先由服务端从 `store/&lt;id&gt;.ogg` 的 Ogg 页头/granule 算（{@code OggDuration}）：
     * 服务端读文件就能知道，客户端报什么都不作数（索引里的旧值也会按文件值改正）。
     *
     * <p><b>服务端读不出文件时，这个上报不写全局索引</b>：只交给当前方块自己的时间轴
     * （{@code tile.reportDuration}，同一方块只认第一个有效值）。48 格内任何玩家都能伪造
     * 这个数，不能让它变成全服的持久事实（写进 {@code index.ndjson} 会让所有引用这首曲目的
     * 方块一起用上伪造时长）。
     */
    public static final byte REPORT_DURATION = 8;
    /**
     * 查询：服务端把**自己**看到的状态直接回一句到聊天栏。
     *
     * <p>为什么需要（2026-11-26）：客户端 `status` 读的是本设备方块实体副本，同步一旦没到齐，
     * "列表=0 / 状态=STOPPED"到底是服务端真的这样、还是本设备没收到，从外面完全看不出来。
     * 这条查询让两边各说各话，一句话就能定位是谁的问题。
     */
    public static final byte QUERY = 9;
    /**
     * 请求一份状态快照（S→C，走 {@link PacketSpeakerState}）。
     *
     * <p>为什么需要：快照只在状态变化时推。**中途走进来 / 刚进服的玩家**手上没有快照，
     * 只能靠方块实体的 NBT——而那条路正是会被"实体重建"打断的。这条请求让客户端
     * 在发现自己没有快照时主动要一次，快照因此成为**唯一**可信来源（D.28）。
     */
    public static final byte REQUEST_STATE = 10;
    /**
     * 「提交并播放」：一个动作完成"用草稿**整份替换**列表" + "从**第一首开头**播"（U21）。
     *
     * <p><b>为什么不复用 {@link #PLAY}</b>：PLAY 只在服务端**还没有列表**时才采纳包里那份
     * （见 {@code handle} 里 PLAY 分支的注释）。那是刻意的保护——玩家一点播放，
     * 别人刚配好的列表不该被他手里的旧副本盖掉。本条是**显式覆盖**：玩家主动点了
     * 「提交并播放」，意思就是"用我勾的这份替换掉现在的"。
     *
     * <p><b>起播位置也不同</b>：PLAY 在暂停态从暂停点续播；本条一律从列表第一首的开头，
     * 因为"列表刚被换掉，却接着上一首的进度"没有意义。
     *
     * <p><b>编号 14</b>：0–10 已用；11/12 留给 U18 的会话、13 留给 U19 的本地声明
     * （它们更晚做，但动作号是身份不是顺序，先占住）。
     */
    public static final byte SET_TRACKS_AND_PLAY = 14;
    /**
     * 客户端手里没有这个方块的曲目名单（或版本对不上）时，要一次 {@link PacketSpeakerList}。
     *
     * <p>名单不跟着 {@link PacketSpeakerState} 走：快照只带版本号，客户端发现
     * 版本比自己手上的新，就发这一条。只读动作——不改状态、不刷"最后一个操作者"。
     */
    public static final byte REQUEST_LIST = 15;
    /**
     * 「全局同步」顺带做的重扫 + 实体审计（U29）。
     *
     * <p><b>为什么由客户端发</b>：单人存档里投放口 {@code music/} 与实体区 {@code store/} 就在这台机器上，
     * 玩家改完文件点一下同步（或敲 {@code /es reload}），期望的是"现在看到的与磁盘一致"。多人服上则不然——
     * 重扫要读目录、审计会把失效条目下架，那是**管理动作**，不该由一个界面按钮替别的玩家决定。
     *
     * <p><b>所以只在集成服务端、且只让房主做</b>：客户端按 {@code Minecraft.isSingleplayer()} 决定发不发，
     * 服务端再按 {@code MinecraftServer.isDedicatedServer()} 判一次——包是客户端造的，不能只信他那侧；
     * 局域网访客一律拒（回一句 {@code admin.denied}，与 {@link #ADOPT_CACHE} 同口径）。
     * 专用服上收到就静默丢弃（只留一行 debug），那不是异常。

     * <p><b>还有 10 秒节流</b>：入口只是界面上一个按钮加一条命令，没有节流的话，改过的客户端能把
     * "每 tick 一次全盘扫描"挂到主线程上。被节流时静默丢弃（回话会让它立刻重试）。
     *
     * <p><b>与方块无关</b>：两个入口（界面按钮、{@code /es reload}）都可能离方块很远，
     * 所以它不参与"8 格内"与"归属"那套校验，见 {@link #handle} 开头那段分流。
     *
     * <p><b>编号 16</b>：0–10 与 14、15 已用；4 退役不复用；11–13 留给 U18 / U19。
     */
    public static final byte RESCAN = 16;
    /**
     * 把本机 {@code cache/} 里曲库没有的内容收进 {@code store/}（{@code /es adoptcache}，U34）。
     *
     * <p><b>客户端发起、服务端执行</b>：{@code cache/} 在玩家这台机器上（只有客户端知道里面有什么），
     * 而"收进曲库"要写服务端索引——与 {@link #RESCAN} 同一条分工。该不该在这一侧做，三道闸在
     * {@link #adoptCacheServer} 里判。
     *
     * <p><b>与方块无关</b>：{@link #handle} 开头与 {@link #RESCAN} 一并分流，不参与"8 格内"与归属校验。
     * <p><b>与 {@link #RESCAN} 共用同一个 10 秒节流</b>：两者都是整目录扫描，连着点只有第一次生效。
     */
    public static final byte ADOPT_CACHE = 17;

    /** 8 格，与容器交互的常规距离一致。 */
    private static final double MAX_DISTANCE_SQ = 64.0D;
    /**
     * 名单文本的字节上限（UTF-8）。
     *
     * <p>满编 256 首 × 128 个中文字符 ≈ 98 KB，这里留到 128 KB。**不用
     * {@code ByteBufUtils.writeUTF8String}**：它的长度前缀是 ≤2 字节的 varint，**16383 字节**封顶，
     * 超了直接抛 {@code IllegalArgumentException}（"too long for this encoding"）——收包侧表现为
     * 整包读失败，玩家只看到"提交没反应"。两侧都用 int 前缀，并在这里做一次显式边界校验。
     */
    private static final int MAX_TEXT_BYTES = 128 * 1024;
    /**
     * 上报时长单独放宽到 48 格（= 客户端扫描半径）。
     *
     * <p>它不是"改配置"，而是"补一条服务端拿不到的事实"：玩家点了播放就走开 20 格是常态，
     * 那时按 8 格拒收会让这一首永远拿不到时长，顺序模式就卡在这首不换。
     * 放宽后最坏的滥用也被拦住了：服务端能读文件页头时以文件为准，读不出也**只认第一个上报者**
     * （不再只增不减），且整包有每玩家每 tick 的限速（{@link ChunkBudget}）。
     */
    private static final double MAX_DATA_DISTANCE_SQ = 48.0D * 48.0D;
    /**
     * 重扫 / 认领这类"全盘扫描"动作的最小间隔（毫秒）。
     *
     * <p>两者都会读整个目录、跑实体审计（可能挪文件），而入口只是玩家界面上的一个按钮加一条命令。
     * 没有节流的话，改过的客户端（或者只是手抖连点）能把"每 tick 一次全盘扫描"挂到主线程上。
     * 被节流时**静默丢弃**并留一行 debug：回一句话会让客户端以为失败了立刻重试。
     */
    private static final long HEAVY_ACTION_COOLDOWN_MS = 10_000L;
    private static long heavyActionNextAtMs;

    private BlockPos pos;
    private byte action;
    private int value;
    private String text;
    /**
     * 解析阶段就判定这份包不完整（字节数不够 / 字符串长度越界）。
     *
     * <p>为什么不在 {@link #fromBytes} 里直接抛：那会抛在 Netty 线程上，玩家看到的是断线，
     * 而不是"这次操作被拒收"。记下来交给 {@link #handle} 回一句明确的话，服务端什么都不改。
     */
    private String malformed;

    public PacketSpeakerAction() {
    }

    public PacketSpeakerAction(BlockPos pos, byte action, int value, String text) {
        this.pos = pos;
        this.action = action;
        this.value = value;
        this.text = text == null ? "" : text;
    }

    /** 曲目名列表 → 线上用的一份换行分隔文本。三个带列表的动作共用（少一份复制就少一处漏改）。 */
    private static String join(List<String> names) {
        StringBuilder builder = new StringBuilder();
        if (names == null) {
            return "";
        }
        for (String name : names) {
            if (builder.length() > 0) {
                builder.append('\n');
            }
            builder.append(name);
        }
        return builder.toString();
    }

    public static PacketSpeakerAction tracks(BlockPos pos, List<String> names) {
        return new PacketSpeakerAction(pos, SET_TRACKS, 0, join(names));
    }

    public static PacketSpeakerAction volume(BlockPos pos, int volume) {
        return new PacketSpeakerAction(pos, SET_VOLUME, volume, "");
    }

    public static PacketSpeakerAction range(BlockPos pos, int range) {
        return new PacketSpeakerAction(pos, SET_RANGE, range, "");
    }

    public static PacketSpeakerAction mode(BlockPos pos, PlayMode mode) {
        return new PacketSpeakerAction(pos, SET_MODE, mode.ordinal(), "");
    }

    public static PacketSpeakerAction play(BlockPos pos) {
        return new PacketSpeakerAction(pos, PLAY, 0, "");
    }

    /**
     * 播放并把当前的勾选列表一起带上（幂等：与 {@link #tracks} 用的是同一份数据）。
     *
     * <p>为什么要带：见 {@code handle()} 里 PLAY 分支的注释——播放不能依赖"另一条包已经先到了"。
     */
    public static PacketSpeakerAction play(BlockPos pos, List<String> names) {
        return new PacketSpeakerAction(pos, PLAY, 0, join(names));
    }

    /**
     * 「提交并播放」：整份列表 + 从第一首开头（U21）。
     *
     * <p>带上列表是因为它与 {@link #play(BlockPos, List)} 同理——不能让"写列表"和"起播"
     * 拆成两条包：中间隔一 tick，别人就可能插一脚，或者其中一条丢了。
     */
    public static PacketSpeakerAction tracksAndPlay(BlockPos pos, List<String> names) {
        return new PacketSpeakerAction(pos, SET_TRACKS_AND_PLAY, 0, join(names));
    }

    public static PacketSpeakerAction pause(BlockPos pos) {
        return new PacketSpeakerAction(pos, PAUSE, 0, "");
    }

    public static PacketSpeakerAction stop(BlockPos pos) {
        return new PacketSpeakerAction(pos, STOP, 0, "");
    }

    public static PacketSpeakerAction query(BlockPos pos) {
        return new PacketSpeakerAction(pos, QUERY, 0, "");
    }

    public static PacketSpeakerAction requestState(BlockPos pos) {
        return new PacketSpeakerAction(pos, REQUEST_STATE, 0, "");
    }

    public static PacketSpeakerAction requestList(BlockPos pos) {
        return new PacketSpeakerAction(pos, REQUEST_LIST, 0, "");
    }

    /**
     * 「全局同步」的附带动作：重扫投放口 + 审计 `store/`（单人存档才生效，见 {@link #RESCAN}）。
     *
     * <p>**不带方块**：{@code /es reload} 的时候玩家可能站在空地上、一个讲解石都没有。它做的
     * 不是"对某块方块的操作"，所以 {@link #handle} 里在方块校验之前就把它分流走了；线上仍占着
     * {@code pos} 那 8 个字节，填 {@link BlockPos#ORIGIN}。
     */
    public static PacketSpeakerAction rescan() {
        return new PacketSpeakerAction(BlockPos.ORIGIN, RESCAN, 0, "");
    }

    /**
     * {@code /es adoptcache}：请服务端把本机 {@code cache/} 收进曲库。**不带方块**
     * （与 {@link #rescan()} 同理，见 {@link #ADOPT_CACHE}）。
     */
    public static PacketSpeakerAction adoptCache() {
        return new PacketSpeakerAction(BlockPos.ORIGIN, ADOPT_CACHE, 0, "");
    }

    public static PacketSpeakerAction duration(BlockPos pos, int ticks) {
        return new PacketSpeakerAction(pos, REPORT_DURATION, ticks, "");
    }

    // ------------------------------------------------------------------ 序列化

    @Override
    public void fromBytes(ByteBuf buffer) {
        // 13 = pos(8) + action(1) + value(4)。读不满就别往下读了——少一个字节就抛在 Netty 线程上，
        // 玩家看到的是断线；这里记成"畸形"，由 handle() 回一句明确的话
        if (buffer.readableBytes() < 13) {
            malformed = "字段不足（" + buffer.readableBytes() + " 字节）";
            text = "";
            return;
        }
        pos = BlockPos.fromLong(buffer.readLong());
        action = buffer.readByte();
        value = buffer.readInt();
        // 名单用 **int** 长度前缀：writeUTF8String 的 short 前缀撑不住满编中文名单（98 KB），
        // 满编中文名单能到 98 KB，short 一截断，长度就成了负数或别的东西
        if (!buffer.isReadable(4)) {
            malformed = "名单没有长度前缀";
            text = "";
            return;
        }
        int length = buffer.readInt();
        if (length < 0 || length > MAX_TEXT_BYTES || !buffer.isReadable(length)) {
            malformed = "名单长度 " + length;
            text = "";
            return;
        }
        byte[] bytes = new byte[length];
        buffer.readBytes(bytes);
        text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeLong(pos.toLong());
        buffer.writeByte(action);
        buffer.writeInt(value);
        byte[] bytes = (text == null ? "" : text).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        buffer.writeInt(bytes.length);
        buffer.writeBytes(bytes);
    }

    // ------------------------------------------------------------------ 处理
    private void handle(EntityPlayerMP player) {
        // 整包限速（所有动作、含畸形包）：每玩家每 tick 最多 8 个（见 ChunkBudget）。
        // 这条包能改方块状态、改/写全局索引、触发整目录扫描并广播给附近玩家；不限速时改过的
        // 客户端按网络速度刷包就能把主线程 IO/广播占满。正常客户端一次点击只有一两条，
        // 人类操作远低于这个额度；超额静默丢弃（回话只会让它立刻重试）。
        if (player == null || !ChunkBudget.allowSpeakerAction(player.getUniqueID())) {
            return;
        }
        // 包本身就畸形（字段不足 / 字符串越界）：一个字都没读过，也就谈不上改什么
        if (malformed != null) {
            reject(player, PacketRejected.MALFORMED, malformed);
            return;
        }
        // RESCAN 与哪块方块无关（{@code /es reload} 时玩家常在空地上）：放在方块校验之前分流，
        // 因此也不参与"8 格内"与"归属"那两条——它做的不是对某个方块的操作。
        if (action == RESCAN) {
            rescanServer(player);
            return;
        }
        // ADOPT_CACHE 同理：它动的是本机的 cache/ 与曲库，与站在哪块方块旁边无关
        if (action == ADOPT_CACHE) {
            adoptCacheServer(player);
            return;
        }
        World world = player.world;
        if (world == null || pos == null || !world.isBlockLoaded(pos)) {
            return;
        }
        // 操作类动作要求 8 格内；**取数据**（上报时长、要快照）按可听范围算——
        // 站在 10 格外听得见却拿不到快照，就会出现"进了范围但进度不对/干脆没声"（多人实测）。
        double limitSq = (action == REPORT_DURATION || action == REQUEST_STATE || action == REQUEST_LIST)
            ? MAX_DATA_DISTANCE_SQ : MAX_DISTANCE_SQ;
        if (player.getDistanceSq(pos) > limitSq) {
            // **不许静默丢弃**（0.7.x 的老毛病）：命令/界面在远处操作时，玩家只会看到"点了没反应"。
            // 这里明确回一句，说清距离与上限。文案走 lang 的可翻译组件，由**客户端**翻译
            // （服务端没有 locale 概念，直接拼中文等于把语言写死在协议里）。
            player.sendMessage(new TextComponentTranslation("msg.explainstone.too_far",
                String.format(Locale.ROOT, "%.1f", Double.valueOf(Math.sqrt(player.getDistanceSq(pos)))),
                String.valueOf((int) Math.sqrt(limitSq))));
            // 聊天栏是给玩家的（他没看到界面，得知道自己被拒了）；日志是给服主/排查的
            Log.warn("action rejected too-far player=" + player.getName()
                + " pos=" + pos + " dist=" + String.format(Locale.ROOT, "%.1f",
                    Double.valueOf(Math.sqrt(player.getDistanceSq(pos))))
                + " limit=" + (int) Math.sqrt(limitSq));
            return;
        }
        IBlockState state = world.getBlockState(pos);
        if (!(state.getBlock() instanceof SpeakerBlock)) {
            return;
        }
        TileEntity raw = world.getTileEntity(pos);
        if (!(raw instanceof SpeakerTileEntity)) {
            return;
        }
        SpeakerTileEntity tile = (SpeakerTileEntity) raw;

        // ------------------------------------------------------------------ 整包校验
        // **在动任何状态之前**：一处不合格就整包拒收——服务端一个字段都不改，日志一行 WARN，
        // 回一条 PacketRejected 让玩家当场知道"这次没生效、为什么"。
        // "能救就救"（超长当空列表 = 清空勾选、超量悄悄截断、非法名字只丢那一条）都会变成
        // 三种都会变成"点了没用 / 勾了不播 / 列表自己变空"，且日志里没有一句对得上的话。
        if (!isKnownAction(action)) {
            reject(player, PacketRejected.UNKNOWN_ACTION, String.valueOf(action));
            return;
        }
        List<String> incoming = null;
        if (action == SET_TRACKS || action == PLAY || action == SET_TRACKS_AND_PLAY) {
            TrackListPayload.Result parsed =
                TrackListPayload.parse(text, SpeakerTileEntity.MAX_TRACKS);
            if (!parsed.ok()) {
                reject(player, codeOf(parsed.problem()), parsed.detail());
                return;
            }
            incoming = parsed.names();
        }

        // **目录不可用时拒收"写列表"的两个动作**。方块那份列表存在方块实体的 NBT 里，
        // **不经过索引**：闸拦得住索引落盘，拦不住它。目录不可信的时候收下客户端手里那份旧列表，
        // 等于把一批服务端解析不出来的名字写进存档——等 `/es server adopt` 重建完目录，它们全是
        // "已不在目录"的死行。客户端此时看到的也正是"目录暂不可用"，两边口径一致。
        // （PLAY 不在这里拦：它只在服务端还没有列表时才采纳客户端那份，而且目录不可用时
        // 一首也解析不出来，起播本来就无从谈起）
        if ((action == SET_TRACKS || action == SET_TRACKS_AND_PLAY) && !CatalogStore.isTrusted()) {
            reject(player, PacketRejected.CATALOG_UNAVAILABLE,
                CatalogStore.indexMissing() ? "index-missing" : "unreadable");
            return;
        }

        // 归属：只有"动过它"才算——要快照、查状态、报时长都不算，
        // 否则站在旁边听歌的人每 5 秒一次对账，会把「谁暂停的」刷成他自己
        if (action != REQUEST_STATE && action != QUERY && action != REPORT_DURATION
            && action != REQUEST_LIST) {
            tile.setLastOperator(player.getName());
        }

        switch (action) {
            case SET_TRACKS: {
                // 记一行：谁在什么时候把列表改成了多少首。0 首的包是"静默清空"的唯一嫌疑，
                // 必须能在日志里认出来（/es play 之后列表莫名变 0 就是这一类）
                Log.debug("SET_TRACKS pos=" + pos + " by=" + player.getName() + " 收到 " + incoming.size()
                    + " 首" + (incoming.isEmpty() ? "（空包！会清空列表）"
                        : "，首=" + incoming.get(0)));
                tile.setTracks(incoming);
                // 当前那首被删掉 / 列表被清空 → setTracks 已把进度作废，
                // 这里把 playing 一起落下，别让它在 Ticker 之前多响半秒
                if (tile.state() != PlaybackState.PLAYING) {
                    setPlaying(world, pos, state, false, player.getName());
                }
                // 界面不做乐观更新（PLAN 4.7）：只认这条回执才把草稿转正。
                // 回**清洗过**的结果（去重、限长、非法名已丢），客户端直接采信。
                sendPlaylistCommitted(player, pos, tile.tracks());
                break;
            }
            case SET_VOLUME:
                tile.setVolume(value);
                break;
            case SET_RANGE:
                tile.setAudibleRange(value);
                break;
            case SET_MODE:
                tile.setMode(PlayMode.byOrdinal(value));
                break;
            case PLAY:
                if (!startPlayback(player, world, pos, state, tile, incoming)) {
                    return;
                }
                break;
            case SET_TRACKS_AND_PLAY: {
                // 三条分支由纯逻辑决定（{@code logic/SubmitAndPlay}，有单测）：覆盖 / 只播 / 拒收。
                // 判断放服务端而不是客户端：客户端手里的列表是快照、可能滞后（D.21），
                // 拿它比"和现有列表一致吗"会出现"该覆盖时没覆盖"。
                SubmitAndPlay.Decision decision = SubmitAndPlay.decide(incoming, tile.tracks());
                if (decision == SubmitAndPlay.Decision.EMPTY) {
                    // 「提交并播放」的空列表等于"清空并播放"。界面上按钮是灰的，但服务端不指望
                    // 客户端守规矩（伪造包 / 老客户端）：放过它只会留下一个空列表。
                    reject(player, PacketRejected.EMPTY_TRACKS, String.valueOf(incoming.size()));
                    return;
                }
                if (decision == SubmitAndPlay.Decision.PLAY_ONLY) {
                    // 勾的就是列表里已有的、顺序也一样：**不写列表**，退化成一次普通播放。
                    // 防的是"什么都没改、手滑点了一下，正在播的那首被打断重来"。
                    // 保住的是 configured（只有 setTracksAndPlay 会刷它）；
                    // 「最后一个操作者」**会**变成这个人——归属在 switch 之前就写了（本方法上半段），
                    // 只排除三个只读动作，动作 14 不在其中。与点「播放」同性质，别当副作用。
                    Log.debug("提交并播放：勾选与列表一致，按普通播放处理 pos="
                        + pos + " by=" + player.getName() + " n=" + incoming.size());
                    startPlayback(player, world, pos, state, tile, incoming);
                    // 仍然回执：界面在等它把"提交中…"结束掉（单点 PLAY 不发回执，因为它不等）
                    sendPlaylistCommitted(player, pos, tile.tracks());
                    break;
                }
                long now = world.getTotalWorldTime();
                // 覆盖前后各留一条。判据要能分开"换了列表"与"只是让它播"；
                // 而一旦出现"列表怎么变成这样"的疑问，before 那行是唯一的现场。
                Log.debug("set_tracks_and_play before pos=" + pos
                    + " by=" + player.getName() + " 原 " + tile.tracks().size() + " 首"
                    + (tile.hasTracks()
                        ? "（当前「" + tile.currentTrack() + "」/" + tile.state() + "）" : "（空）"));
                // 一次写完"换列表 + 归零 + 起播"：不留"列表已换、播放没开始"的中间态
                tile.setTracksAndPlay(incoming, now);
                Log.debug("set_tracks_and_play after pos=" + pos
                    + " by=" + player.getName() + " 现 " + tile.tracks().size() + " 首，从第一首「"
                    + tile.currentTrack() + "」开头");
                setPlaying(world, pos, state, true, player.getName());
                sendPlaylistCommitted(player, pos, tile.tracks());
                break;
            }
            case PAUSE:
                // 暂停**保留进度**：冻住已播基准，只停声源（决策 Q）
                if (tile.state() != PlaybackState.PLAYING) {
                    return;
                }
                tile.pause(world.getTotalWorldTime());
                setPlaying(world, pos, state, false, player.getName());
                break;
            case STOP:
                // 停止才归零并回到第一首
                tile.stop(world.getTotalWorldTime());
                setPlaying(world, pos, state, false, player.getName());
                break;
            case REQUEST_STATE:
                // 只发给请求者：他自己看不到的方块没必要推送。
                // 附带一次名单：请求状态的都是"刚打开界面 / 刚进服 / 刚发现自己没快照"，
                // 这时客户端手上大概率也没有名单；一次给齐，省掉"先拿状态、再发现版本不对、再要列表"。
                // 先名单后状态：客户端处理状态时版本已经对得上，不会再多发一次"要名单"
                PacketSpeakerList.sendTo(player, tile);
                ModNetwork.sendTo(player, tile.statePacket());
                return;
            case REQUEST_LIST:
                // 名单按需拉：只发给他，同样按 24 KB 分批（见 PacketSpeakerList）
                PacketSpeakerList.sendTo(player, tile);
                return;
            // RESCAN 不在这里：它在 handle 开头就分流走了（不需要方块）
            case QUERY: {
                long queryNow = world.getTotalWorldTime();
                player.sendMessage(new TextComponentTranslation(
                    MessageKey.of(player, "msg.explainstone.server_status"),
                    pos.toString(),
                    tile.state().toString(),
                    String.valueOf(state.getValue(SpeakerBlock.PLAYING)),
                    String.valueOf(tile.tracks().size()),
                    tile.currentTrack() == null ? "-" : tile.currentTrack(),
                    String.valueOf(tile.elapsedMs(queryNow) / 1000L),
                    String.valueOf(tile.durationMs() / 1000L),
                    String.valueOf(tile.anchorTick())));
                return;
            }
            case REPORT_DURATION: {
                // 停止态也接受——时长是曲目属性、不是播放状态，早报晚报都不影响推进逻辑
                // （Ticker 只在 PLAYING 时用）。
                String reporting = tile.currentTrack();
                if (reporting == null) {
                    return;
                }
                // value 是客户端给的任意 int：`value * 50` 用 int 会溢出，溢出后的"看起来合法"的
                // 数会被写进 index.ndjson（重启不丢、还会广播给所有人）。先按 TE 的同一区间夹，再乘。
                if (value < SpeakerTileEntity.DURATION_MIN_TICKS
                    || value > SpeakerTileEntity.DURATION_MAX_TICKS) {
                    Log.warn("时长被拒 pos=" + pos + " ticks=" + value
                        + " name=" + reporting);
                    break;
                }
                // 先让索引决定权威值：服务端能从 store/<id>.ogg 页头算出时长时，客户端报的数
                // 一概不作数（索引里旧值被写坏也会被改正）；服务端读不出文件时 syncDurationFromFile
                // 不写全局索引，这里只把上报值交给当前方块的时间轴（每方块只认首个有效值）。
                CatalogStore.syncDurationFromFile(reporting);
                int authoritativeTicks = CatalogStore.durationTicksOf(reporting);
                if (authoritativeTicks > 0) {
                    // 本方块以索引里的权威值为准（含向下修正旧版本只增不减写坏的值）
                    tile.applyKnownDuration(authoritativeTicks);
                } else {
                    // 列表外的名字，或文件读不出时长：只在当前方块时间轴上兜底（不落索引）
                    tile.reportDuration(value);
                }
                break;
            }
            default:
                // 走不到：不认识的号在 switch 之前就整包拒收了。留着只为"以后加了常量却忘了
                // 在 isKnownAction 里登记"时不至于执行到这里的空分支之外的行为
                break;
        }

        // **关键收尾**：改 blockstate 的那一步有可能把方块实体换掉（D.21 的"整份状态重置"）。
        // 一旦换了，上面所有写入都落在旧实例上，玩家看到的就是"操作没生效 / 列表变 0"。
        // 这里重取一次，需要时把状态搬过去——不是兼容，是防丢。
        TileEntity after = world.getTileEntity(pos);
        if (after instanceof SpeakerTileEntity && after != tile) {
            ((SpeakerTileEntity) after).adoptFrom(tile);
        }
    }

    /**
     * 起播：{@link #PLAY} 与「提交并播放」的一致分支共用。
     *
     * <p><b>PLAY 为什么自带曲目列表</b>：若"点播放"依赖另一条 {@code SET_TRACKS} 先落地，
     * 两条包之间只要有一条丢了或晚了，服务端就会因为"列表为空"拒绝播放，而客户端看到
     * {@code playing=false} 就永远不建声源（症状：勾选后点播放没声，取消再勾一下就响了）。
     * 把列表塞进 PLAY，一次原子生效。
     *
     * <p><b>但只在服务端还没有列表时采纳</b>：列表是服务端的状态，客户端手里的副本可能滞后
     * （TE 的 NBT 同步会整份重置，D.21）。无条件覆盖会出现"玩家一点播放，别人刚配好的列表
     * 被他那份旧副本盖掉"。要**显式覆盖**请走 {@link #SET_TRACKS_AND_PLAY}。
     *
     * <p>语义：停止态 → 从这一首开头；暂停态 → **从暂停点续播**（决策 Q）；
     * 已经在播 → 幂等（界面没有"从头播放"按钮）。
     *
     * @return false 表示没起播（方块没有可播的曲目）
     */
    private boolean startPlayback(EntityPlayerMP player, World world, BlockPos pos, IBlockState state,
                                  SpeakerTileEntity tile, List<String> incoming) {
        if (incoming != null && !incoming.isEmpty() && !tile.hasTracks()) {
            tile.setTracks(incoming);
        }
        if (!tile.hasTracks()) {
            // 勾选列表为空时点播放什么都不会发生。这条日志用来区分"包没到"与"到了但没曲目"：
            // 静默 return 的话，玩家只能看到"点了没反应"。
            Log.warn("播放被拒：方块 " + pos + " 的曲目列表为空"
                + "（勾选可能没提交成功，或曲目名被校验丢弃）");
            return false;
        }
        long now = world.getTotalWorldTime();
        if (tile.state() == PlaybackState.STOPPED) {
            tile.startTrack(now);
        } else {
            tile.play(now);
        }
        setPlaying(world, pos, state, true, player.getName());
        Log.info("播放 pos=" + pos + " by=" + player.getName() + " 曲目「"
            + tile.currentTrack() + "」列表 " + tile.tracks().size() + " 首 音量 " + tile.getVolume());
        return true;
    }

    /**
     * 集成服务端里重扫投放口 + 审计 `store/`（U29）。两个入口共用：界面「全局同步」与 `/es reload`。
     *
     * <p>**专用服一律不做**：那是别人的机器，重扫会读目录、审计会挪文件 / 下架条目，属于管理动作
     * （客户端也不发，见 {@code ClientRefresh}）。收到就静默丢弃，不算异常。
     */
    private static void rescanServer(final EntityPlayerMP player) {
        MinecraftServer server = player.getServer();
        if (server == null || server.isDedicatedServer()) {
            Log.debug("rescan ignored on dedicated server player=" + player.getName());
            return;
        }
        // 局域网访客不做：{@code store/} 与索引是房主的，重扫还会下架条目（与 adoptCache 同口径）
        if (!isHost(player, server)) {
            player.sendMessage(new TextComponentTranslation("msg.explainstone.admin.denied",
                String.valueOf(Permissions.level(player)), String.valueOf(2)));
            return;
        }
        if (!allowHeavyAction()) {
            Log.debug("rescan throttled player=" + player.getName());
            return;
        }
        // 重 IO 交给后台扫描，回话在主线程回调里发（B5）
        CatalogStore.rescanAsync(new java.util.function.Consumer<CatalogStore.RescanResult>() {
            @Override
            public void accept(CatalogStore.RescanResult result) {
                if (!result.ok) {
                    // 目录不可信时重扫一个字节都不动，照实说一句
                    player.sendMessage(new TextComponentTranslation(
                        "msg.explainstone.rescan.blocked"));
                    return;
                }
                if (result.missing == 0 && result.restored == 0 && result.dropped == 0) {
                    player.sendMessage(new TextComponentTranslation(
                        "msg.explainstone.rescan.done", String.valueOf(result.files)));
                    return;
                }
                player.sendMessage(new TextComponentTranslation(
                    "msg.explainstone.rescan.fixed",
                    String.valueOf(result.files),
                    String.valueOf(result.missing),
                    String.valueOf(result.restored),
                    String.valueOf(result.dropped),
                    String.valueOf(result.deferred)));
            }
        });
    }

    /**
     * `/es adoptcache` 的服务端侧：判完"这件事该不该在这一侧做"，再回结果（U34）。
     *
     * <p>三道闸，缺一不可：
     * <ol>
     *   <li>**专用服不做**：玩家的 {@code cache/} 在他自己机器上，服务端碰不到；那边的
     *       {@code store/} 也不该由某个玩家的本地缓存来扩充；</li>
     *   <li>**局域网访客不做**：集成服务端可能开在局域网上，那时 {@code store/} 是房主的曲库——
     *       访客按一下就往里塞几十首，这不该由他决定；</li>
     *   <li>**索引不可信不做**：{@code adoptCache} 自己也会拒（它开头那段），这里只是把话说清楚。</li>
     * </ol>
     *
     * <p>回话带计数：这条命令改的是"列表里有什么"，只说"完成"等于让人自己去数。哈希名单独成句
     * ——从别人服取回来的内容本地多半没有名字，不解释会被当成故障。
     */
    private static void adoptCacheServer(EntityPlayerMP player) {
        MinecraftServer server = player.getServer();
        if (server == null) {
            return;
        }
        if (server.isDedicatedServer()) {
            player.sendMessage(new TextComponentTranslation(
                "msg.explainstone.adoptcache.singleplayer_only"));
            return;
        }
        if (!isHost(player, server)) {
            player.sendMessage(new TextComponentTranslation(
                "msg.explainstone.adoptcache.host_only"));
            return;
        }
        if (!allowHeavyAction()) {
            Log.debug("adoptcache throttled player=" + player.getName());
            return;
        }
        // 扫描 / 页头解析 / 复制都交给服务端后台线程（运行 / 游戏不跟着卡），回调在主线程按结果回话
        CatalogStore.adoptCacheAsync(new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult result) {
                if (!result.ok) {
                    player.sendMessage(new TextComponentTranslation(result.busy
                        ? "msg.explainstone.adoptcache.busy"
                        : "msg.explainstone.adoptcache.blocked"));
                    return;
                }
                if (result.scanned == 0) {
                    player.sendMessage(new TextComponentTranslation(
                        "msg.explainstone.adoptcache.empty", String.valueOf(result.skipped)));
                    return;
                }
                if (result.hashNamed > 0) {
                    player.sendMessage(new TextComponentTranslation(
                        "msg.explainstone.adoptcache.done_unnamed",
                        String.valueOf(result.adopted),
                        String.valueOf(result.moved),
                        String.valueOf(result.already),
                        String.valueOf(result.skipped),
                        String.valueOf(result.failed),
                        String.valueOf(result.hashNamed)));
                    return;
                }
                player.sendMessage(new TextComponentTranslation(
                    "msg.explainstone.adoptcache.done",
                    String.valueOf(result.adopted),
                    String.valueOf(result.moved),
                    String.valueOf(result.already),
                    String.valueOf(result.skipped),
                    String.valueOf(result.failed)));
            }
        });
    }

    /** 集成服务端上"能不能动这一侧的曲库"：房主（单人世界里就是他自己）。 */
    private static boolean isHost(EntityPlayerMP player, MinecraftServer server) {
        return server != null && player != null
            && isHostName(server.getServerOwner(), player.getName());
    }

    /** 房主判定（纯逻辑）：owner 必须非空且等于玩家名（不分大小写）；空 owner 不放行（G9-I8）。 */
    static boolean isHostName(String owner, String playerName) {
        return owner != null && !owner.isEmpty()
            && playerName != null && owner.equalsIgnoreCase(playerName);
    }

    /** 重活（重扫 / 认领）的节流闸：放过一次就把窗口推到 {@code HEAVY_ACTION_COOLDOWN_MS} 之后。 */
    private static boolean allowHeavyAction() {
        long now = System.currentTimeMillis();
        if (now < heavyActionNextAtMs) {
            return false;
        }
        heavyActionNextAtMs = now + HEAVY_ACTION_COOLDOWN_MS;
        return true;
    }

    /**
     * 服务端关停 / 换存档：清掉重活节流的时间戳。
     *
     * <p>它是 {@code static}，不清的话上一个世界刚点过重扫，新存档 10 秒内的重扫 / 认领会被
     * 当成"冷却中"静默丢掉（与其它跨世界不带状态的规矩一致，见 {@code ServerState}）。
     */
    public static void resetHeavyActionThrottle() {
        heavyActionNextAtMs = 0L;
    }

    /**
     * 动作号是不是我们认识的。
     *
     * <p>0/1/2/3/5/6/7/8/9/10/14/15/16/17 有效；4（`CYCLE_MODE`）已退役，11/12/13 留给 U18/U19。
     * 发来不认识的号说明对面不是这个版本的客户端，或者是伪造包——**明确拒收**比静默忽略好：
     * 旧客户端至少知道自己没生效。
     */
    private static boolean isKnownAction(byte action) {
        switch (action) {
            case SET_TRACKS:
            case SET_VOLUME:
            case SET_RANGE:
            case SET_MODE:
            case PLAY:
            case PAUSE:
            case STOP:
            case REPORT_DURATION:
            case QUERY:
            case REQUEST_STATE:
            case REQUEST_LIST:
            case SET_TRACKS_AND_PLAY:
            case RESCAN:
            case ADOPT_CACHE:
                return true;
            default:
                return false;
        }
    }

    /** 名单问题 → 回话里的原因码。 */
    private static byte codeOf(TrackListPayload.Problem problem) {
        switch (problem) {
            case TOO_LONG:
                return PacketRejected.TRACKS_TOO_LONG;
            case TOO_MANY:
                return PacketRejected.TRACKS_TOO_MANY;
            case BAD_NAME:
                return PacketRejected.TRACK_NAME_INVALID;
            default:
                return PacketRejected.MALFORMED;
        }
    }

    /**
     * 整包拒收：**不改任何状态**，日志一行 WARN，回一条 {@link PacketRejected}。
     *
     * <p>日志是给服主/排查的，聊天是给玩家的——两处都要有，否则"为什么这次没生效"永远说不清。
     */
    private void reject(EntityPlayerMP player, byte code, String detail) {
        Log.warn("拒收动作包 player=" + player.getName() + " pos=" + pos
            + " action=" + action + " code=" + code + " detail=" + detail);
        ModNetwork.sendTo(player, new PacketRejected(code, detail));
    }

    /**
     * 发回执（{@code PacketPlaylistCommitted}）。回执带整份清洗后的列表，满编时约 98 KB；
     * 与名单推送共用每玩家每 tick 的响应额度（{@link ChunkBudget#allowListResponse}），
     * 超额时静默丢弃——正常一次提交远在额度内，只有刷包才会被挡（客户端按 5 秒超时收场）。
     */
    private static void sendPlaylistCommitted(EntityPlayerMP player, BlockPos pos,
                                              List<String> tracks) {
        int bytes = PacketPlaylistCommitted.wireBytes(tracks);
        if (!ChunkBudget.allowListResponse(player.getUniqueID(), bytes)) {
            Log.debug("playlist committed throttled player=" + player.getName()
                + " pos=" + pos + " bytes=" + bytes);
            return;
        }
        ModNetwork.sendTo(player, new PacketPlaylistCommitted(pos, tracks));
    }

    /** {@code playing} 只由服务端写（决策 B），客户端通过包请求，不能直接改 blockstate。 */
    private static void setPlaying(World world, BlockPos pos, IBlockState state, boolean playing,
                                   String who) {
        if (state.getValue(SpeakerBlock.PLAYING).booleanValue() == playing) {
            return;
        }
        // 记一行：playing 的每次翻转都要能在日志里对上，否则"客户端没声音"永远说不清是谁没发。
        // 带上操作者——S3 要验"谁按的暂停"，只记时间点没法判定归属。
        Log.debug("playing " + pos + " → " + playing + " by=" + who);
        world.setBlockState(pos, state.withProperty(SpeakerBlock.PLAYING, Boolean.valueOf(playing)), 3);
    }

    /**
     * 入口（{@code server.ServerPackets} 已切到服务端主线程后调用）。
     *
     * <p>业务逻辑（校验、拒收、落盘）暂时都还留在本类里：这一步只把"谁在什么时候调它"从网包的
     * Handler 里搬出来，不含行为改动。真正要把它拆走的是"交互层"那一批。
     */
    public static void apply(EntityPlayerMP player, PacketSpeakerAction message) {
        message.handle(player);
    }
}
