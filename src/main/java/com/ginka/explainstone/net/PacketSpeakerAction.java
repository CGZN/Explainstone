package com.ginka.explainstone.net;

import java.util.List;

import com.ginka.explainstone.logic.InteractionRadius;
import com.ginka.explainstone.server.ChunkBudget;
import com.ginka.explainstone.speaker.PlayMode;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 客户端 → 服务端：讲解石界面上的一次操作。
 *
 * <p>四个字段装下所有动作，新增动作只需要加常量与 {@link SpeakerActionDispatch} 里的分支，不需要新包。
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
 *
 * <p><b>U65 结构拆分</b>：本类只留线格式（{@link #fromBytes} / {@link #toBytes}、字段、协议号 4、
 * {@link PacketIds} 注册）、公开静态工厂、{@link #isKnownAction}、{@link #resetHeavyActionThrottle}、
 * {@link #isHostName} 与 {@link #apply} 入口；{@link #handle} 一行委托给包级的
 * {@link SpeakerActionDispatch}（14 个动作分支、校验、日志与回包顺序原样搬过去）。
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
    /** 暂停：保留列表位置与已播进度，续播从暂停点继续（决策 M / Q）。 */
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
     * {@code SpeakerActionDispatch#adoptCacheServer} 里判。
     *
     * <p><b>与方块无关</b>：{@link #handle} 开头与 {@link #RESCAN} 一并分流，不参与"8 格内"与归属校验。
     * <p><b>与 {@link #RESCAN} 共用同一个 10 秒节流</b>：两者都是整目录扫描，连着点只有第一次生效。
     */
    public static final byte ADOPT_CACHE = 17;

    /** 8 格，与容器交互的常规距离一致。 */
    static final double MAX_DISTANCE_SQ = InteractionRadius.INTERACT_DISTANCE_SQ;
    /**
     * 名单文本的字节上限（UTF-8）。
     *
     * <p>满编 256 首 × 128 个中文字符 ≈ 98 KB，这里留到 128 KB。**不用
     * {@code ByteBufUtils.writeUTF8String}**：它的长度前缀是 ≤2 字节的 varint，**16383 字节**封顶，
     * 超了直接抛 {@code IllegalArgumentException}（"too long for this encoding"）——收包侧表现为
     * 整包读失败，玩家只看到"提交没反应"。两侧都用 int 前缀，并在这里做一次显式边界校验。
     *
     * <p><b>G15-1：128 KB 超过 1.12.2 Forge C→S 自定义载荷的 32 767 字节上限</b>。整包发送
     * （18 字节开销 + 文本）超过 {@link #MAX_WIRE_BYTES} 时，客户端 {@code ModNetwork.sendToServer}
     * 按 {@link SpeakerActionFragments#CHUNK_BYTES} 切成 {@link SpeakerActionFragment}（判别器 29，
     * 单片 ≤ 28 689 字节）发出；服务端按玩家/传输号重组后解码成 {@code PacketSpeakerAction}，
     * 再走同一条 {@link SpeakerActionDispatch#handle} 路径（整包校验、23 拒收、8 条/tick 额度不变）。
     * 未超限的包与旧客户端仍发单包，线格式与语义不变。
     */
    static final int MAX_TEXT_BYTES = 128 * 1024;
    /** 线上固定字段开销：pos(8) + action(1) + value(4) + 名单 int 长度前缀(4) = 17 字节。 */
    static final int FIXED_BYTES = 17;
    /** {@code SimpleNetworkWrapper} 写在消息正文最前面的判别器长度。 */
    static final int DISCRIMINATOR_BYTES = 1;
    /** 1.12.2 {@code CPacketCustomPayload}（C→S）的硬上限：超过直接发不出去。 */
    static final int MAX_WIRE_BYTES = 32_767;
    /**
     * 上报时长单独放宽到 48 格（= 客户端扫描半径）。
     *
     * <p>它不是"改配置"，而是"补一条服务端拿不到的事实"：玩家点了播放就走开 20 格是常态，
     * 那时按 8 格拒收会让这一首永远拿不到时长，顺序模式就卡在这首不换。
     * 放宽后最坏的滥用也被拦住了：服务端能读文件页头时以文件为准，读不出也**只认第一个上报者**
     * （不再只增不减），且整包有每玩家每 tick 的限速（{@link ChunkBudget}）。
     */
    static final double MAX_DATA_DISTANCE_SQ = InteractionRadius.DATA_DISTANCE_SQ;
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

    /** 线上字段的包级只读访问器：{@link SpeakerActionDispatch} 用，状态仍住在本类。 */
    BlockPos pos() {
        return pos;
    }

    byte action() {
        return action;
    }

    int value() {
        return value;
    }

    String text() {
        return text;
    }

    String malformed() {
        return malformed;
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
        byte[] bytes = textBytes();
        buffer.writeInt(bytes.length);
        buffer.writeBytes(bytes);
    }

    private byte[] textBytes() {
        return (text == null ? "" : text).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 本包正文按 {@link #toBytes} 编码后的字节数（不含判别器）。 */
    int payloadBytes() {
        return FIXED_BYTES + textBytes().length;
    }

    /** Forge C→S 自定义载荷字节数：判别器 1 + 正文（18 字节固定开销 + 文本）。 */
    int wireBytes() {
        return DISCRIMINATOR_BYTES + payloadBytes();
    }

    /** 把本包编码成一份完整正文（{@code toBytes} 的字节），供分片与重组使用。 */
    byte[] encodePayload() {
        io.netty.buffer.ByteBuf buffer = io.netty.buffer.Unpooled.buffer();
        try {
            toBytes(buffer);
            byte[] bytes = new byte[buffer.readableBytes()];
            buffer.readBytes(bytes);
            return bytes;
        } finally {
            buffer.release();
        }
    }

    /** 从重组后的完整正文解码（与网络读端同一条 {@link #fromBytes}，畸形照旧记在 {@code malformed}）。 */
    static PacketSpeakerAction decodePayload(byte[] payload) {
        PacketSpeakerAction decoded = new PacketSpeakerAction();
        io.netty.buffer.ByteBuf buffer = io.netty.buffer.Unpooled.wrappedBuffer(payload);
        try {
            decoded.fromBytes(buffer);
        } finally {
            buffer.release();
        }
        return decoded;
    }

    // ------------------------------------------------------------------ 处理

    /** 一行委托：整包流程与 14 个动作分支全在包级的 {@link SpeakerActionDispatch}（U65）。 */
    private void handle(EntityPlayerMP player) {
        SpeakerActionDispatch.handle(player, this);
    }

    /**
     * 重活（重扫 / 认领）的节流闸：放过一次就把窗口推到 {@code HEAVY_ACTION_COOLDOWN_MS} 之后。
     * 包级可见，由 {@link SpeakerActionDispatch} 的 RESCAN / ADOPT_CACHE 分支调用。
     */
    static boolean allowHeavyAction() {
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

    /** 房主判定（纯逻辑）：owner 必须非空且等于玩家名（不分大小写）；空 owner 不放行（G9-I8）。 */
    static boolean isHostName(String owner, String playerName) {
        return owner != null && !owner.isEmpty()
            && playerName != null && owner.equalsIgnoreCase(playerName);
    }

    /**
     * 动作号是不是我们认识的。
     *
     * <p>0/1/2/3/5/6/7/8/9/10/14/15/16/17 有效；4（`CYCLE_MODE`）已退役，11/12/13 留给 U18/U19。
     * 发来不认识的号说明对面不是这个版本的客户端，或者是伪造包——**明确拒收**比静默忽略好：
     * 旧客户端至少知道自己没生效。
     */
    static boolean isKnownAction(byte action) {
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

    /**
     * 入口（{@code server.ServerPackets} 已切到服务端主线程后调用）。
     *
     * <p>业务逻辑（校验、拒收、落盘）在 {@link SpeakerActionDispatch}：这里只保留入口。
     */
    public static void apply(EntityPlayerMP player, PacketSpeakerAction message) {
        message.handle(player);
    }
}
