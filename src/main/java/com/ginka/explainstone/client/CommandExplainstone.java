package com.ginka.explainstone.client;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.client.gui.GuiText;
import com.ginka.explainstone.block.SpeakerBlock;
import com.ginka.explainstone.client.ClientCatalog;
import com.ginka.explainstone.client.TrackAnalysisCache;
import com.ginka.explainstone.audio.TrackAnalysis;
import com.ginka.explainstone.client.SpeakerPlayback;
import com.ginka.explainstone.logic.AdminAction;
import com.ginka.explainstone.logic.LocalFile;
import com.ginka.explainstone.logic.LocalPlayability;
import com.ginka.explainstone.logic.RejectGate;
import com.ginka.explainstone.logic.ClientSubcommand;
import com.ginka.explainstone.logic.InteractionRadius;
import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.logic.TrackRef;
import com.ginka.explainstone.media.CatalogFilter;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketAdminAction;
import com.ginka.explainstone.net.PacketSpeakerAction;
import com.ginka.explainstone.playback.PlaybackClock;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;
import com.ginka.explainstone.tile.SpeakerTileEntity;
import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommand;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 客户端控制台：**方块的全部操作都能用命令完成，完全不依赖界面**。
 *
 * <p>为什么要有它：界面（{@code SpeakerScreen} / {@code UploadScreen}）里的操作很难验收——
 * 玩家连"暂停再播放"都点不利索。所以把**能力**从界面里剥出来：命令直接调
 * {@link PacketSpeakerAction}，与界面走**完全相同的服务端路径**。
 * 于是"功能能不能用"与"界面好不好看"彻底解耦。
 *
 * <p>它也是界面的地基：新 GUI 只允许做两件事——调同一组动作（发包）、读只读快照（显示）。
 * 逻辑一行都不许写在界面里，这样**界面写废了，模组仍然完整可用**。
 *
 * <pre>
 *   /es target            选中正对的讲解石（8 格内），或最近的
 *   /es target x y z      直接指定坐标
 *   /es list [页码]       音频文件列表（带编号）
 *   /es add 1 3           把编号 1、3 加进目标方块
 *   /es add all           把全部音频文件加进目标方块
 *   /es del 2             从列表里去掉编号 2
 *   /es none              清空目标方块的列表
 *   /es show              目标方块的列表（* = 当前）
 *   /es play | pause | stop
 *   /es vol 80 | range 32 | mode repeat
 *   /es status            目标状态 + 本设备是否出声 + 本设备播到第几秒
 *   /es query             让服务端把这块此刻的实况回到聊天栏（排障用）
 *   /es near              附近所有讲解石一览
 *   /es upload C418.ogg   把本设备 music/ 里的文件上传到服务端
 *   /es upload C418.ogg confirm  服务端删过这首时，确认后重传
 *   /es fetch <编号|曲名> 手动取回一首本设备还没有的曲目（不打断当前下载）
 *   /es server del <名字|sha1>   下架一首（仅管理员；sha1 可以是完整串或前 8 位）
 *   /es server rescan          立刻重扫服务端投放口，并审计 store/（仅管理员 / 控制台）
 *   /es server adopt           索引丢了时认领 store/ 里的实体（仅管理员 / 控制台）
 *   /es reload            全局同步：清缓存记忆、重扫本地与投放口、重问目录与删除账本、在播立即对账（同界面「全局同步」）
 * </pre>
 *
 * <p><b>下架只有 {@code /es server del} 一条路</b>：它删的是服务端的两处文件 + 条目（谁那儿都
 * 播不了），与 {@code /es del}（只改这块方块的列表）是两件事。顶级不再有 {@code /es delete}——
 * 那条只差三个字母的别名会让人以为"下架"与"移出方块"是同一件事。
 */
public class CommandExplainstone implements ICommand {

    private static final int LIST_PAGE_SIZE = 10;
    private static final double TARGET_RANGE = InteractionRadius.INTERACT_BLOCKS;

    private final File musicDir;
    /** 最多等多少 tick（120 tick = 6 秒，与原先 60 × 100ms 同一口径）。 */
    private static final int DEFERRED_DURATION_TICKS = 120;

    /**
     * 命令行的会话状态：当前操作目标与等时长补报等待表；断线 / 换世界由 {@link #reset()} 清空。
     */
    private static final class State {
        /** 当前操作目标；null 表示还没选。跨命令保留，免得每次都要重选。断线 / 换世界时清空。 */
        BlockPos target;
        /** 等解码结果出来再补报一次时长的等待表（见 {@link #scheduleDeferredDuration}）。 */
        final List<DeferredDuration> DEFERRED_DURATION = new ArrayList<DeferredDuration>();
    }

    private static final State STATE = new State();

    public CommandExplainstone(File musicDir) {
        this.musicDir = musicDir;
    }

    @Override
    public String getName() {
        return "explainstone";
    }

    @Override
    public String getUsage(ICommandSender sender) {
        // 面向玩家的用法串走语言文件：命令名可以硬编码（它就是命令），后面的说明不写死在代码里
        return GuiText.format("msg.explainstone.usage");
    }

    @Override
    public List<String> getAliases() {
        return Collections.singletonList("es");
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) throws CommandException {
        EntityPlayer player = Minecraft.getMinecraft().player;
        if (player == null || player.world == null) {
            return;
        }
        if (args.length == 0) {
            replyRaw(player, getUsage(sender));
            return;
        }

        ClientSubcommand sub = ClientSubcommand.of(args[0]);
        if (sub == null) {
            replyRaw(player, getUsage(sender));
            return;
        }
        switch (sub) {
            case TARGET:
                cmdTarget(player, args);
                return;
            case LIST:
                cmdList(player, args);
                return;
            case ADD:
                // 「全部加入」是 add 的一种实参：/es add all，不再有顶级的 /es all
                if (isAllArg(args)) {
                    cmdSelectAll(player, true);
                } else {
                    cmdEdit(player, args, true);
                }
                return;
            case DEL:
                cmdEdit(player, args, false);
                return;
            case NONE:
                cmdSelectAll(player, false);
                return;
            case SHOW:
                cmdShow(player);
                return;
            case PLAY: {
                BlockPos pos = target(player);
                if (pos != null) {
                    resume(player, pos);
                }
                return;
            }
            case PAUSE: {
                BlockPos pos = target(player);
                if (pos != null) {
                    pause(player, pos);
                }
                return;
            }
            case STOP: {
                BlockPos pos = target(player);
                if (pos != null) {
                    send(player, "stop", PacketSpeakerAction.stop(pos));
                }
                return;
            }
            case VOL:
                cmdNumber(player, args, true);
                return;
            case RANGE:
                cmdNumber(player, args, false);
                return;
            case MODE:
                cmdMode(player, args);
                return;
            case STATUS:
                cmdStatus(player);
                return;
            case QUERY:
                cmdQuery(player);
                return;
            case NEAR:
                cmdNear(player);
                return;
            case UPLOAD:
                cmdUpload(player, args);
                return;
            case FETCH:
                cmdFetch(player, args);
                return;
            case SERVER:
                cmdServer(args);
                return;
            case RELOAD:
                // 与界面的「全局同步」同一个动作：命令与按钮都只调动作层，
                // 免得两个入口给出不同的"刷新"含义（见 ClientRefresh）
                ClientRefresh.forceAll();
                reply(player, "msg.explainstone.reload.done",
                    String.valueOf(availableTracks().size()));
                return;
            case ADOPTCACHE:
                cmdAdoptCache(player);
                return;
            default:
                replyRaw(player, getUsage(sender));
        }
    }

    // ------------------------------------------------------------------ 子命令

    /**
     * {@code /es adoptcache}：把本机 {@code cache/} 里"曲库没有"的内容收进 {@code store/}（U34）。
     *
     * <p>客户端只发一个包，**不判断改不改**：哪些算"曲库没有"、叫什么名字、实体放哪儿，全是
     * 服务端 {@code CatalogStore#adoptCache} 的账。多人下在本地就回绝（服务端还会再拦一次：
     * 它不替别人的曲库做决定）。
     */
    private void cmdAdoptCache(EntityPlayer player) {
        if (!GuiText.isSingleplayer()) {
            reply(player, "msg.explainstone.adoptcache.singleplayer_only");
            return;
        }
        ModNetwork.sendToServer(PacketSpeakerAction.adoptCache());
    }

    /**
     * {@code /es server <动作> [短码]}：管理动作的玩家侧入口。
     *
     * <p>客户端**不判权限、不判动作做不做得了**，只把"想做什么"发出去：等级、二次确认、审计都在
     * 服务端 {@code AdminService}。客户端能做的那点预检（动作名认不出来）只是省一个来回，不构成裁决。
     */
    private void cmdServer(String[] args) {
        EntityPlayer player = Minecraft.getMinecraft().player;
        if (args.length < 2) {
            if (player != null) {
                reply(player, "msg.explainstone.admin.usage_hint");
            }
            return;
        }
        AdminAction action = AdminAction.byId(args[1]);
        if (action == null) {
            if (player != null) {
                // 带上认不出的那个词：只说"没有这个动作"而不说是什么，等于让玩家自己猜
                reply(player, "msg.explainstone.admin.unknown_action", args[1]);
            }
            return;
        }
        // 动作名之后的词拼成一个参数：曲目名里可以有空格，按空格拆开会把 `my song.ogg` 截断
        String target = args.length > 2
            ? String.join(" ", Arrays.copyOfRange(args, 2, args.length))
            : "";
        // 缺参数的 delete 在本地就回用法：省一个来回，也不会让服务端把它当成"删空名字"
        if (action == AdminAction.DELETE_TRACK && target.isEmpty()) {
            if (player != null) {
                reply(player, "msg.explainstone.admin.delete_usage");
            }
            return;
        }
        ModNetwork.sendToServer(new PacketAdminAction(action.id(), target));
    }

    private void cmdTarget(EntityPlayer player, String[] args) {
        int kind = targetArgKind(args.length);
        if (kind == TARGET_ARGS_MISSING) {
            // 给了坐标却只给 1–2 个整数（AUD-C1-5）：回用法，不静默改选最近的方块
            reply(player, "msg.explainstone.target.need_three_ints");
            return;
        }
        if (kind == TARGET_ARGS_COORDS) {
            int[] xyz = parseTargetCoords(args);
            if (xyz == null) {
                reply(player, "msg.explainstone.target.need_three_ints");
                return;
            }
            BlockPos pos = new BlockPos(xyz[0], xyz[1], xyz[2]);
            if (!(player.world.getBlockState(pos).getBlock() instanceof SpeakerBlock)) {
                reply(player, "msg.explainstone.target.not_speaker", fmt(pos));
                return;
            }
            STATE.target = pos;
            reply(player, "msg.explainstone.target.set", fmt(pos));
            printStatus(player);
            return;
        }
        BlockPos found = resolveTarget(player);
        if (found == null) {
            reply(player, "msg.explainstone.target.none_near");
            return;
        }
        STATE.target = found;
        reply(player, "msg.explainstone.target.set", fmt(found));
        printStatus(player);
    }

    /** {@code /es target} 的参数形态：只有子命令 → 选最近；2–3 个 token → 缺坐标；4 个及以上 → 按坐标解析。 */
    static final int TARGET_ARGS_NEAREST = 0;
    static final int TARGET_ARGS_MISSING = 1;
    static final int TARGET_ARGS_COORDS = 2;

    static int targetArgKind(int argCount) {
        if (argCount <= 1) {
            return TARGET_ARGS_NEAREST;
        }
        if (argCount < 4) {
            return TARGET_ARGS_MISSING;
        }
        return TARGET_ARGS_COORDS;
    }

    /** 解析 {@code args[1..3]} 为三个整数；token 不足或不是整数返回 null。 */
    static int[] parseTargetCoords(String[] args) {
        if (args == null || args.length < 4) {
            return null;
        }
        try {
            return new int[] {
                Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3])
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void cmdList(EntityPlayer player, String[] args) {
        List<String> tracks = availableTracks();
        if (tracks.isEmpty()) {
            // 两种"空"要说清是哪一种：服务端列表空 -> 让管理员放歌；本地目录空 -> 那是回落模式
            if (ClientCatalog.isKnown()) {
                reply(player, "msg.explainstone.list.empty_server");
            } else {
                reply(player, "msg.explainstone.list.empty", musicDir.getAbsolutePath());
            }
            return;
        }
        int pages = (tracks.size() + LIST_PAGE_SIZE - 1) / LIST_PAGE_SIZE;
        int page = 1;
        if (args.length >= 2) {
            int requested = 1;
            try {
                requested = Integer.parseInt(args[1]);
            } catch (NumberFormatException ignored) {
                requested = 1;
            }
            if (requested > pages) {
                // 越界不静默夹住：这是"必须知道一共几页"最要命的场合——敲大了既看不到内容，
                // 又不知道为什么。先说清楚总页数，再显示最后一页
                reply(player, "msg.explainstone.list.page_out_of_range",
                    String.valueOf(pages), String.valueOf(requested));
            }
            page = Math.max(1, Math.min(pages, requested));
        }
        StringBuilder builder = new StringBuilder(ClientCatalog.isKnown()
            // 收到过服务端列表就把版本号亮出来：**这是判断"热重扫有没有生效"最快的一眼**
            // （补歌后敲一次 /es list，版本没变就是服务端那边没扫到）
            ? GuiText.format("msg.explainstone.list.header_server", String.valueOf(page),
                String.valueOf(pages), String.valueOf(tracks.size()),
                String.valueOf(ClientCatalog.version()))
            : GuiText.format("msg.explainstone.list.header", String.valueOf(page), String.valueOf(pages),
                String.valueOf(tracks.size())));
        int from = (page - 1) * LIST_PAGE_SIZE;
        for (int i = from; i < Math.min(tracks.size(), from + LIST_PAGE_SIZE); i++) {
            String name = tracks.get(i);
            builder.append('\n').append(i + 1).append(". ");
            // 带上 id 前 8 位：怀疑"列表里的名字和实际播的不是同一份内容"时，这是唯一能对的锚
            TrackId id = ClientCatalog.idOf(name);
            if (id != null) {
                builder.append(id.shortHex()).append("  ");
            }
            builder.append(name);
        }
        if (pages > 1) {
            // 页脚再报一次总页数：头一行会随聊天栏往上滚，翻页的人看到的常常只有末尾
            builder.append('\n').append(GuiText.format("msg.explainstone.list.footer",
                String.valueOf(pages)));
        }
        replyRaw(player, builder.toString());
    }

    private void cmdEdit(EntityPlayer player, String[] args, boolean add) {
        BlockPos pos = target(player);
        if (pos == null) {
            return;
        }
        if (args.length < 2) {
            reply(player, add ? "msg.explainstone.edit.usage_add" : "msg.explainstone.edit.usage_del");
            return;
        }
        List<String> library = availableTracks();
        List<String> current = new ArrayList<String>(tracksOf(player, pos));
        boolean changed = false;
        // 空列表 + 要删：**先说清"为什么删不掉"**，别回一句"没有变化"。
        // 玩家刚在界面里勾过，很容易把"勾选（草稿）"当成"已经提交到方块"——
        // 这两件事是分开的（决策 X：编辑不发服务端，界面点「提交」才写方块）。
        if (!add && current.isEmpty()) {
            // 顺手要一份最新状态：快照滞后时这里读出来是空表，而服务端其实有列表
            ModNetwork.sendToServer(PacketSpeakerAction.requestState(pos));
            reply(player, "msg.explainstone.edit.list_empty");
            Log.debug("cmd del empty pos=" + fmt(pos));
            return;
        }
        for (int i = 1; i < args.length; i++) {
            String name = resolveName(library, args[i]);
            if (name == null) {
                // 一串 sha1 / `xxx.ogg` 走到这里，几乎一定是把 `del` 当成了"下架"：
                // 回话要点明 del 只改方块，别让人以为服务端列表里真的没有这首
                TrackRef ref = TrackRef.parse(args[i]);
                reply(player, !add && ref != null && ref.isId()
                    ? "msg.explainstone.edit.not_found_id"
                    : "msg.explainstone.edit.not_found", args[i]);
                continue;
            }
            if (add) {
                if (!current.contains(name)) {
                    current.add(name);
                    changed = true;
                }
            } else {
                changed |= current.remove(name);
            }
        }
        if (!changed) {
            // 带当前首数：只有"列表里有东西，但都不是你要删的那首"会走到这里
            reply(player, "msg.explainstone.edit.unchanged", String.valueOf(current.size()));
            Log.debug("cmd edit unchanged pos=" + fmt(pos) + " add=" + add
                + " held=" + current.size());
            return;
        }
        // 按音频文件列表顺序重排：列表顺序 = 播放顺序（与旧界面一致）
        List<String> ordered = new ArrayList<String>();
        for (String name : library) {
            if (current.contains(name)) {
                ordered.add(name);
            }
        }
        // **列表外的名字要留着**：服务端删掉一首歌之后，方块列表里引用它的条目
        // 属于"缺失"（决策 V / D5 / AE），不能因为一次 `/es add` 就把它顺手删掉。
        for (String name : current) {
            if (!ordered.contains(name)) {
                ordered.add(name);
            }
        }
        // 只回 send() 那句"已发送 tracks；两秒后 /es status 复核"，**不在这里打列表**：
        // 此刻手上只有发送**前**的快照，打出来就是"列表现在 0 首"紧跟"列表 1 首（当前 = …）"——
        // 两条单独看都是真的，一条是本地算的、一条是旧快照，合在一起就是前后矛盾。
        // 要看列表就 /es show（或两秒后 /es status），那时回执已经回来了。
        send(player, "tracks", PacketSpeakerAction.tracks(pos, ordered));
    }

    /** `/es add all` 的第二种实参：只有 add 认它，`/es del all` 照旧当名字查。 */
    private static boolean isAllArg(String[] args) {
        return args.length >= 2 && "all".equalsIgnoreCase(args[1]);
    }

    private void cmdSelectAll(EntityPlayer player, boolean selectAll) {
        BlockPos pos = target(player);
        if (pos == null) {
            return;
        }
        List<String> list = selectAll ? new ArrayList<String>(availableTracks())
            : new ArrayList<String>();
        send(player, "tracks", PacketSpeakerAction.tracks(pos, list));
        if (selectAll) {
            reply(player, "msg.explainstone.select.all", String.valueOf(list.size()));
        } else {
            reply(player, "msg.explainstone.select.cleared");
        }
    }

    private void cmdShow(EntityPlayer player) {
        BlockPos pos = target(player);
        if (pos != null) {
            printShow(player, pos);
        }
    }

    private void cmdNumber(EntityPlayer player, String[] args, boolean volume) {
        BlockPos pos = target(player);
        if (pos == null) {
            return;
        }
        if (args.length < 2) {
            reply(player, volume ? "msg.explainstone.number.usage_volume"
                : "msg.explainstone.number.usage_range");
            return;
        }
        try {
            int value = Integer.parseInt(args[1]);
            if (volume) {
                if (value < SpeakerTileEntity.VOLUME_MIN || value > SpeakerTileEntity.VOLUME_MAX) {
                    reply(player, "msg.explainstone.number.usage_volume");
                    return;
                }
                send(player, "vol", PacketSpeakerAction.volume(pos, value));
            } else {
                if (value < SpeakerTileEntity.RANGE_MIN || value > SpeakerTileEntity.RANGE_MAX) {
                    reply(player, "msg.explainstone.number.usage_range");
                    return;
                }
                send(player, "range", PacketSpeakerAction.range(pos, value));
            }
        } catch (NumberFormatException e) {
            reply(player, "msg.explainstone.number.not_int");
        }
    }

    private void cmdMode(EntityPlayer player, String[] args) {
        BlockPos pos = target(player);
        if (pos == null) {
            return;
        }
        if (args.length < 2) {
            reply(player, "msg.explainstone.mode.usage");
            return;
        }
        PlayMode mode = parseMode(args[1]);
        if (mode == null) {
            // 拼错不再静默回落顺序播放（AUD-C1-4）：回用法，让玩家知道没生效
            reply(player, "msg.explainstone.mode.usage");
            return;
        }
        send(player, "mode", PacketSpeakerAction.mode(pos, mode));
    }

    /**
     * {@code /es mode} 的 token 解析：seq / repeat / one（忽略大小写），认不出返回 null。
     *
     * <p>与 lang 的 {@code msg.explainstone.mode.usage} 同一份 token 表（AUD-C1-4）。
     */
    static PlayMode parseMode(String token) {
        if (token == null) {
            return null;
        }
        String lower = token.toLowerCase(Locale.ROOT);
        if ("seq".equals(lower)) {
            return PlayMode.SEQUENCE;
        }
        if ("repeat".equals(lower) || "one".equals(lower)) {
            return PlayMode.REPEAT_ONE;
        }
        return null;
    }

    private void cmdStatus(EntityPlayer player) {
        if (target(player) != null) {
            printStatus(player);
        }
    }

    /**
     * 让**服务端**把这块方块此刻的状态回到聊天栏（动作 9 的 `QUERY`）。
     *
     * <p>和 `/es status` 的区别：status 读的是本设备快照（可能落后几百毫秒），query 是服务端现场算的。
     * 排查"快照说在播、实际没播"这类问题时，两条一起看就能定位是哪一段错了。
     */
    private void cmdQuery(EntityPlayer player) {
        BlockPos pos = target(player);
        if (pos == null) {
            return;
        }
        ModNetwork.sendToServer(PacketSpeakerAction.query(pos));
        reply(player, "msg.explainstone.query.sent", fmt(pos));
    }

    private void cmdNear(EntityPlayer player) {
        List<TileEntity> list = loadedSpeakers(player.world);
        if (list.isEmpty()) {
            reply(player, "msg.explainstone.near.none");
            return;
        }
        StringBuilder builder = new StringBuilder(
            GuiText.format("msg.explainstone.near.header", String.valueOf(list.size())));
        for (TileEntity raw : list) {
            SpeakerTileEntity tile = (SpeakerTileEntity) raw;
            // 客户端方块实体的时间轴在 readFromNBT 里被强制成 STOPPED（它只认服务端快照），
            // 直接读 tile.state() 会让这一列永远显示"已停止"。快照没到时才回落到 TE。
            ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(tile.getPos());
            PlaybackState state = snapshot == null ? tile.state() : snapshot.state;
            String track = snapshot == null ? tile.currentTrack() : snapshot.currentTrack();
            builder.append('\n').append(GuiText.format("msg.explainstone.near.line", fmt(tile.getPos()),
                state, track == null ? "-" : track,
                String.valueOf(snapshot == null ? tile.getVolume() : snapshot.volume),
                LocalStatusText.summary(SpeakerPlayback.localState(tile.getPos(), tile))));
        }
        replyRaw(player, builder.toString());
    }

    /**
     * 上传本设备 `music/` 里的一个文件到服务端。
     *
     * <p>为什么入口是命令而不是"选方块"：上传与某一块方块无关——它改变的是**服务端音频文件列表**，
     * 上传完谁都能点。传完由服务端涨版本、广播，其他客户端 2 秒内就能看见。
     */
    private void cmdUpload(EntityPlayer player, String[] args) {
        UploadArgs parsed = parseUploadArgs(args);
        if (parsed == null) {
            reply(player, "msg.explainstone.upload.usage");
            return;
        }
        String name = parsed.name;
        // **先用同一套名字规则过一遍再拼路径**：`..` 与路径分隔符在这里就必须挡住，
        // 否则 `new File(musicDir, "../x.ogg")` 会读到音频文件目录之外的东西。
        String safe = TrackNames.sanitize(name);
        if (safe == null || !safe.equals(name)) {
            reply(player, "msg.explainstone.upload.bad_name", name);
            return;
        }
        // 命令通道也用同一份账本镜像：起手先让它在后台更新一次，免得用的是十分钟前那份
        DeletedMirror.request(false);
        File file = new File(musicDir, name);
        if (parsed.confirmed) {
            Uploader.startConfirmed(file, name);
        } else {
            Uploader.start(file, name);
        }
    }

    /** {@code /es upload} 的参数解析结果：完整文件名（自动补 .ogg）与是否带 confirm。 */
    static final class UploadArgs {
        final String name;
        final boolean confirmed;

        UploadArgs(String name, boolean confirmed) {
            this.name = name;
            this.confirmed = confirmed;
        }
    }

    /**
     * 解析 {@code /es upload <文件名> [confirm]}（AUD-C1-3）：文件名可以带空格，
     * 按空格把子命令之后的 token 拼回去；只有**末尾独立的** {@code confirm} 当确认标记。
     * 这样 `/es upload my song.ogg` 与 `/es upload my song.ogg confirm` 都得到完整名字
     * {@code my song.ogg}，不会截成 {@code my.ogg}。
     *
     * @return args 不足（只有子命令）返回 null
     */
    static UploadArgs parseUploadArgs(String[] args) {
        if (args == null || args.length < 2) {
            return null;
        }
        boolean confirmed = args.length >= 3 && "confirm".equalsIgnoreCase(args[args.length - 1]);
        int end = confirmed ? args.length - 1 : args.length;
        StringBuilder raw = new StringBuilder();
        for (int i = 1; i < end; i++) {
            if (raw.length() > 0) {
                raw.append(' ');
            }
            raw.append(args[i]);
        }
        String token = raw.toString();
        // 允许 `/es upload 歌名`（自动补 .ogg）与 `/es upload 歌名.ogg` 两种写法
        String name = token.toLowerCase(Locale.ROOT).endsWith(".ogg") ? token : token + ".ogg";
        return new UploadArgs(name, confirmed);
    }

    /**
     * 手动取回：只调 {@link FileFetcher#requestManual(String)} 并按返回值反馈，不自行决定排队 / 下载。
     *
     * <p>参数是编号或曲名（可带空格）；曲名里没写 `.ogg` 时按现有 `resolveName` 补全。
     */
    private void cmdFetch(EntityPlayer player, String[] args) {
        if (args.length < 2) {
            reply(player, "msg.explainstone.fetch.usage");
            return;
        }
        String token = args.length == 2 ? args[1]
            : String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        String resolved = resolveName(availableTracks(), token);
        String name = resolved == null ? token : resolved;
        FileFetcher.ManualResult result = FileFetcher.requestManual(name);
        switch (result) {
            case UNKNOWN:
                reply(player, "msg.explainstone.fetch.unknown", name);
                break;
            case ALREADY_PRESENT:
                reply(player, "msg.explainstone.fetch.present", name);
                break;
            case ACTIVE:
                reply(player, "msg.explainstone.fetch.active", name);
                break;
            case QUEUED:
            default:
                reply(player, "msg.explainstone.fetch.queued", name);
                break;
        }
    }

    /**
     * 暂停：发 `PAUSE` 给服务端，方块进入 `PAUSED`、进度冻结，**范围内所有人一起停**（决策 M）。
     *
     * <p>单人多人同一条路径：暂停是玩法行为，谁都能用，不做"只让本设备静音"。
     * 只想让自己安静就按 Esc（决策 AC，客户端挂起、不发包）。
     */
    private void pause(EntityPlayer player, BlockPos pos) {
        send(player, "pause", PacketSpeakerAction.pause(pos));
    }

    /** 恢复：`PLAY` 自带列表，暂停态从暂停点续播、停止态从头（服务端裁决）。 */
    private void resume(EntityPlayer player, BlockPos pos) {
        send(player, "play", PacketSpeakerAction.play(pos, tracksOf(player, pos)));
    }

    // ------------------------------------------------------------------ 显示

    private void printShow(EntityPlayer player, BlockPos pos) {
        SpeakerTileEntity tile = tileAt(player.world, pos);
        if (tile == null) {
            reply(player, "msg.explainstone.target.gone");
            return;
        }
        // 列表与当前曲目都以服务端快照为准（多人下 TE 副本可能滞后）
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (snapshot == null || snapshot.tracks.isEmpty()) {
            // 名单不随快照走，单独拉。这一轮先要一次，别直接报"列表为空"
            ModNetwork.sendToServer(snapshot == null
                ? PacketSpeakerAction.requestState(pos) : PacketSpeakerAction.requestList(pos));
            if (snapshot != null && snapshot.tracks.isEmpty()) {
                reply(player, "msg.explainstone.waiting_catalog");
                return;
            }
        }
        List<String> tracks = snapshot != null && !snapshot.tracks.isEmpty()
            ? snapshot.tracks : tile.tracks();
        if (tracks.isEmpty()) {
            reply(player, "msg.explainstone.show.empty");
            return;
        }
        String current = snapshot != null && snapshot.currentTrack() != null
            ? snapshot.currentTrack() : tile.currentTrack();
        StringBuilder builder = new StringBuilder(GuiText.format("msg.explainstone.show.header",
            String.valueOf(tracks.size()), current == null ? "-" : current));
        for (int i = 0; i < tracks.size(); i++) {
            String name = tracks.get(i);
            builder.append('\n').append(i + 1).append('.').append(name.equals(current) ? "*" : " ").append(name);
        }
        replyRaw(player, builder.toString());
    }

    private void printStatus(EntityPlayer player) {
        BlockPos pos = STATE.target;
        SpeakerTileEntity tile = tileAt(player.world, pos);
        if (tile == null) {
            reply(player, "msg.explainstone.target.gone_at", fmt(pos));
            return;
        }
        long now = PlaybackClock.nowMs();
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (snapshot == null) {
            // 没有快照就问一次，这一轮先按方块实体的配置打印
            ModNetwork.sendToServer(PacketSpeakerAction.requestState(pos));
        }

        // 状态 / 进度 / 时长：**只认快照**（客户端不再自己算时钟，D.28）
        PlaybackState state = snapshot != null ? snapshot.state : PlaybackState.STOPPED;
        long elapsed = snapshot != null ? snapshot.elapsedMs(now) : 0L;
        long duration = snapshot != null && snapshot.durationMs > 0L ? snapshot.durationMs : tile.durationMs();
        int trackCount = snapshot != null ? snapshot.tracks.size() : tile.tracks().size();
        int volume = snapshot != null ? snapshot.volume : tile.getVolume();
        int range = snapshot != null ? snapshot.audibleRange : tile.getAudibleRange();
        PlayMode mode = snapshot != null ? snapshot.mode : tile.getMode();
        String currentTrack = snapshot != null && snapshot.currentTrack() != null
            ? snapshot.currentTrack() : tile.currentTrack();

        // 服务端还不知道时长时，先本设备补扫（扫到就直接补报，见 D.26/D.27）
        if (duration <= 0L) {
            long measured = measureNow(player, tile, pos);
            if (measured > 0L) {
                duration = measured;
            } else {
                scheduleDeferredDuration(pos, currentTrack);
            }
        }

        boolean blockPlaying = player.world.getBlockState(pos)
            .getValue(SpeakerBlock.PLAYING).booleanValue();
        double distance = Math.sqrt(player.getDistanceSq(pos));
        // 数字先落成字符串再交给 I18n：格式化交给 lang 的 %s，避免各 locale 的十进制符号差异
        reply(player, "msg.explainstone.status.line",
            fmt(pos),
            state,
            blockPlaying ? "playing" : "stopped",
            String.valueOf(trackCount),
            currentTrack == null ? "-" : currentTrack,
            mmss(elapsed),
            duration > 0 ? mmss(duration) : "?",
            String.valueOf(volume),
            String.valueOf(range),
            mode,
            String.format(Locale.ROOT, "%.1f", Double.valueOf(distance)));
        // 目录里有没有 Opus（不会解码 Opus 的客户端看不到这类曲目）。没有就**不打印**——
        // 一条"Opus 0 首"只会让每一份 status 都多噪声，排障时要看的是"哪些歌是 Opus"
        List<TrackEntry> catalog = ClientCatalog.entries();
        int opusCount = CatalogFilter.opusCount(catalog);
        if (opusCount > 0) {
            reply(player, "msg.explainstone.status.codec",
                String.valueOf(catalog.size()), String.valueOf(opusCount));
        }
        // 本机轴独立呈现：先可播性（文件在不在 / 打开中 / 失败枚举），再静音原因
        LocalPlayability.State local = SpeakerPlayback.localState(pos, tile);
        String active = String.valueOf(SpeakerPlayback.activeCount());
        reply(player, "msg.explainstone.status.local_playability",
            LocalStatusText.playability(local), active);
        reply(player, "msg.explainstone.status.local_silence", LocalStatusText.silence(local));
        long localMs = SpeakerPlayback.positionMsOf(pos);
        if (localMs >= 0) {
            reply(player, "msg.explainstone.status.device_position", mmss(localMs));
        }

        if (snapshot == null) {
            reply(player, "msg.explainstone.status.snapshot_pending");
        }
        if (trackCount == 0) {
            reply(player, "msg.explainstone.status.list_empty");
        }
        if (distance > TARGET_RANGE) {
            reply(player, "msg.explainstone.status.too_far", String.valueOf((int) TARGET_RANGE));
        }
    }

    /**
     * 立刻拿一次时长：本设备缓存里有就**顺手补报**并返回；没有就发起扫描并返回 0。
     *
     * <p>时机很关键：必须在打印之前调用，否则玩家看到的就是 `0:00/?`，
     * 得再查一次才变成 `0:00/1:49`（两段式，见 D.27）。
     */
    private long measureNow(EntityPlayer player, SpeakerTileEntity tile, BlockPos pos) {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        String track = snapshot != null && snapshot.currentTrack() != null
            ? snapshot.currentTrack() : tile.currentTrack();
        if (track == null) {
            return 0L;
        }
        File file = TrackFiles.fileOf(track);
        TrackAnalysis analysis = TrackAnalysisCache.get(track, file);
        if (analysis == null) {
            if (file != null && file.isFile() && !TrackAnalysisCache.hasFailed(track, file)) {
                TrackAnalysisCache.request(track, file);
            }
            return 0L;
        }
        return reportDuration(track, analysis, pos);
    }

    /**
     * 补报前判据（AUD-C1-2，纯函数）：等待表里记的曲目必须还是方块当前曲目才补报。
     */
    static boolean durationStillApplies(String pendingTrack, String currentTrack) {
        return pendingTrack != null && pendingTrack.equals(currentTrack);
    }

    /** 目标方块当前曲目：优先服务端快照，没有快照才回落当前世界的方块实体。 */
    private static String currentTrackOf(BlockPos pos) {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (snapshot != null) {
            return snapshot.currentTrack();
        }
        Minecraft minecraft = Minecraft.getMinecraft();
        EntityPlayer player = minecraft == null ? null : minecraft.player;
        SpeakerTileEntity tile = player == null ? null : tileAt(player.world, pos);
        return tile == null ? null : tile.currentTrack();
    }

    /** 把本设备测到的时长补报给服务端，返回毫秒。 */
    private long reportDuration(String track, TrackAnalysis analysis, BlockPos pos) {
        long ms = Math.round(analysis.seconds() * 1000f);
        if (ms <= 0L) {
            return 0L;
        }
        ModNetwork.sendToServer(PacketSpeakerAction.duration(pos, (int) Math.max(1L, ms / 50L)));
        return ms;
    }

    /**
     * 时长还没测出来时，记一条等待：扫描完成后由 {@link #tickDeferred()} 补报一次，
     * 让玩家**不用再查第二次**。
     *
     * <p>扫描本身必须留在后台（一首 4 分钟的歌约 0.5–0.8 秒，阻塞客户端会掉帧）；
     * 这里只登记"哪一块、哪一首、等了多久"，每 tick 在客户端主线程查一次结果——
     * 不再每次命令另起一条线程睡 6 秒（既不感知断线 / 换服，连敲命令还会叠出一串线程）。
     */
    private void scheduleDeferredDuration(final BlockPos pos, final String track) {
        if (track == null || pos == null) {
            return;
        }
        for (DeferredDuration pending : STATE.DEFERRED_DURATION) {
            if (pending.pos.equals(pos) && pending.track.equals(track)) {
                return; // 同一块同一首已经在等：不重复排
            }
        }
        STATE.DEFERRED_DURATION.add(new DeferredDuration(pos, track));
    }

    /**
     * 由 {@code ClientSetup} 每 tick 调一次：等到的解码结果就补报并重打一遍状态，
     * 等满 {@link #DEFERRED_DURATION_TICKS} 还没结果就作废。断线 / 换世界由 {@link #reset()} 清空。
     */
    void tickDeferred() {
        if (STATE.DEFERRED_DURATION.isEmpty()) {
            return;
        }
        for (int i = STATE.DEFERRED_DURATION.size() - 1; i >= 0; i--) {
            DeferredDuration pending = STATE.DEFERRED_DURATION.get(i);
            pending.waitedTicks++;
            File pendingFile = TrackFiles.fileOf(pending.track);
            TrackAnalysis analysis = TrackAnalysisCache.get(pending.track, pendingFile);
            if (analysis != null) {
                STATE.DEFERRED_DURATION.remove(i);
                String currentTrack = currentTrackOf(pending.pos);
                if (!durationStillApplies(pending.track, currentTrack)) {
                    // 等结果的这段时间方块换了曲（AUD-C1-2）：把旧曲的时长报给新曲会污染进度/同步
                    Log.debug("deferred duration dropped: pos=" + fmt(pending.pos)
                        + " expected=" + pending.track + " current="
                        + (currentTrack == null ? "-" : currentTrack));
                    continue;
                }
                EntityPlayer current = Minecraft.getMinecraft().player;
                long ms = reportDuration(pending.track, analysis, pending.pos);
                if (current != null && ms > 0L && pending.pos.equals(STATE.target)) {
                    // 直接把完整状态再打一遍：玩家敲一次命令，等一秒就能看到总时长
                    reply(current, "msg.explainstone.status.duration_measured", mmss(ms));
                    printStatus(current);
                }
                continue;
            }
            if (pending.waitedTicks >= DEFERRED_DURATION_TICKS) {
                STATE.DEFERRED_DURATION.remove(i);
            }
        }
    }

    /** 断线 / 换世界：清掉选中的目标与还在等的时长查询（它们都属于上一个世界 / 连接）。 */
    static void reset() {
        STATE.target = null;
        STATE.DEFERRED_DURATION.clear();
    }

    /** 一条"等时长"的等待：哪一块、哪一首、已等了多少 tick。 */
    private static final class DeferredDuration {
        final BlockPos pos;
        final String track;
        int waitedTicks;

        DeferredDuration(BlockPos pos, String track) {
            this.pos = pos;
            this.track = track;
        }
    }

    // ------------------------------------------------------------------ 工具

    private void send(EntityPlayer player, String label, IMessage message) {
        // 命令行的操作目标就是当前 target：拒收回包靠它判断该不该影响界面状态行
        if (STATE.target != null) {
            RejectGate.noteActionSent(STATE.target.toLong());
        }
        ModNetwork.sendToServer(message);
        // 立刻重扫：命令点完播放，本设备应在下一 tick 建源，而不是等扫描周期
        SpeakerPlayback.requestScan();
        reply(player, "msg.explainstone.send.sent", label);
    }

    private BlockPos target(EntityPlayer player) {
        if (STATE.target == null) {
            BlockPos found = resolveTarget(player);
            if (found == null) {
                reply(player, "msg.explainstone.target.missing");
                return null;
            }
            STATE.target = found;
        }
        if (tileAt(player.world, STATE.target) == null) {
            reply(player, "msg.explainstone.target.gone");
            STATE.target = null;
            return null;
        }
        return STATE.target;
    }

    private BlockPos resolveTarget(EntityPlayer player) {
        RayTraceResult hit = player.rayTrace(TARGET_RANGE, 1.0F);
        if (hit != null && hit.typeOfHit == RayTraceResult.Type.BLOCK
            && player.world.getBlockState(hit.getBlockPos()).getBlock() instanceof SpeakerBlock) {
            return hit.getBlockPos();
        }
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (TileEntity raw : loadedSpeakers(player.world)) {
            double dist = player.getDistanceSq(raw.getPos());
            // 服务端的动作上限就是 8 格（MAX_DISTANCE_SQ），选更远的方块只会换来"发了没反应"
            if (dist <= TARGET_RANGE * TARGET_RANGE && dist < bestDist) {
                bestDist = dist;
                best = raw.getPos();
            }
        }
        return best;
    }

    private static List<TileEntity> loadedSpeakers(World world) {
        List<TileEntity> result = new ArrayList<TileEntity>();
        @SuppressWarnings("unchecked")
        List<TileEntity> snapshot = new ArrayList<TileEntity>(world.loadedTileEntityList);
        for (TileEntity raw : snapshot) {
            if (raw instanceof SpeakerTileEntity && world.isBlockLoaded(raw.getPos())) {
                result.add(raw);
            }
        }
        return result;
    }

    private static SpeakerTileEntity tileAt(World world, BlockPos pos) {
        if (world == null || pos == null) {
            return null;
        }
        TileEntity raw = world.getTileEntity(pos);
        return raw instanceof SpeakerTileEntity ? (SpeakerTileEntity) raw : null;
    }

    /**
     * **可点曲目的来源**：服务端音频文件列表优先，还没收到就回落投放口目录。
     *
     * <p>为什么要分两份：`ClientCatalog` 是"服务端有什么"（能点什么），`TrackLibrary` 是"本机
     * 曲库上有什么"（能不能播）。两份本来就不一样——回落只发生在"刚进服、列表还没到"那一小段，
     * 此时给出的名字只是"投放口里躺着的文件"，**不保证已经登记、也不保证本机有内容**；
     * "能不能播"只按内容 id 判（{@code TrackLibrary.fileOf}），与名字无关。
     */
    private static List<String> availableTracks() {
        return ClientCatalog.isKnown() ? ClientCatalog.names() : TrackLibrary.tracks();
    }

    /**
     * 这块方块的列表，**优先用服务端快照**。
     *
     * <p>多人下 TE 的副本可能滞后（NBT 同步会整份重置，D.21）；用它当基准去算 `/es add|del`
     * 的"新列表"，会把服务端已有的曲目删掉。快照是服务端自己推来的，才是可信的那一份。
     * 没有快照（刚进服）才退回 TE。
     */
    private static List<String> tracksOf(EntityPlayer player, BlockPos pos) {
        ClientSpeakerCache.Snapshot snapshot = ClientSpeakerCache.get(pos);
        if (snapshot != null && !snapshot.tracks.isEmpty()) {
            return new ArrayList<String>(snapshot.tracks);
        }
        SpeakerTileEntity tile = tileAt(player.world, pos);
        return tile == null ? Collections.<String>emptyList() : new ArrayList<String>(tile.tracks());
    }

    private static String resolveName(List<String> library, String token) {
        try {
            int index = Integer.parseInt(token);
            return index >= 1 && index <= library.size() ? library.get(index - 1) : null;
        } catch (NumberFormatException ignored) {
            String name = token.toLowerCase(Locale.ROOT).endsWith(".ogg") ? token : token + ".ogg";
            return library.contains(name) ? name : null;
        }
    }

    private static String mmss(long ms) {
        long seconds = Math.max(0L, ms) / 1000L;
        return (seconds / 60) + ":" + String.format(Locale.ROOT, "%02d", seconds % 60);
    }

    private static String fmt(BlockPos pos) {
        return "(" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + ")";
    }

    /**
     * 发一行聊天：`key` 一律是 {@code msg.explainstone.*}，参数按 lang 里的 `%1$s` 顺序给。
     *
     * <p>参数请先转成字符串再传（数字用 `String.valueOf`）：格式化交给 lang 的 `%s`，
     * 免得不同 locale 的十进制符号把 `%.1f` 变成"1,5"。
     */
    private void reply(EntityPlayer player, String key, Object... args) {
        chat(player, GuiText.format(key, args));
    }

    /** 已经拼好的整段文本（分页列表、多行清单）：第一行由 lang 出，后面各行是中性格式。 */
    private void replyRaw(EntityPlayer player, String text) {
        chat(player, text);
    }

    private void chat(EntityPlayer player, String text) {
        player.sendMessage(new TextComponentString(Explainstone.CHAT_PREFIX + text));
    }

    @Override
    public boolean checkPermission(MinecraftServer server, ICommandSender sender) {
        return true;
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender,
                                          String[] args, BlockPos pos) {
        if (args.length == 1) {
            // 由子命令表生成：加一条命令不用再来改这一行
            return ClientSubcommand.names();
        }
        if (args.length == 2 && "upload".equalsIgnoreCase(args[0])) {
            // 补全本设备 music/ 里的 .ogg：文件名是上传时唯一要填的东西。
            // **读扫描结果，不在这里 listFiles()**：补全跑在客户端主线程，而"磁盘 I/O 全在后台"
            // 是这个包的既定分工（见 {@link LocalMusicIndex}）。代价是最多晚一个扫描节拍。
            List<String> out = new ArrayList<String>();
            for (LocalFile file : LocalMusicIndex.entries()) {
                out.add(file.name());
            }
            return out;
        }
        if (args.length == 2 && ("server".equalsIgnoreCase(args[0])
            || "admin".equalsIgnoreCase(args[0]))) {
            // 由动作表生成：加一个动作不必再来改这一行（原来在这里手写一份，与枚举各维护）
            return AdminAction.completions();
        }
        if (args.length == 3 && ("server".equalsIgnoreCase(args[0])
            || "admin".equalsIgnoreCase(args[0]))
            && ("delete".equalsIgnoreCase(args[1]) || "del".equalsIgnoreCase(args[1]))) {
            List<String> out = new ArrayList<String>(ClientCatalog.names());
            Collections.sort(out, String.CASE_INSENSITIVE_ORDER);
            return out;
        }
        if (args.length == 2 && "fetch".equalsIgnoreCase(args[0])) {
            List<String> out = new ArrayList<String>();
            for (int i = 1; i <= availableTracks().size(); i++) {
                out.add(String.valueOf(i));
            }
            return out;
        }
        if (args.length >= 2 && ("add".equalsIgnoreCase(args[0]) || "del".equalsIgnoreCase(args[0]))) {
            List<String> out = new ArrayList<String>();
            // 只有 add 认 "all"——del 的 "all" 是一个曲目名，不该被当成关键字补全
            if (args.length == 2 && "add".equalsIgnoreCase(args[0])) {
                out.add("all");
            }
            for (int i = 1; i <= availableTracks().size(); i++) {
                out.add(String.valueOf(i));
            }
            return out;
        }
        return Collections.emptyList();
    }

    @Override
    public boolean isUsernameIndex(String[] args, int index) {
        return false;
    }

    @Override
    public int compareTo(ICommand o) {
        return getName().compareTo(o.getName());
    }
}
