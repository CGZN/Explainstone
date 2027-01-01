package com.ginka.explainstone.net;

import java.util.List;
import java.util.Locale;

import com.ginka.explainstone.block.SpeakerBlock;
import com.ginka.explainstone.logic.SubmitAndPlay;
import com.ginka.explainstone.logic.TrackListPayload;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.server.CatalogStore;
import com.ginka.explainstone.server.ChunkBudget;
import com.ginka.explainstone.server.Permissions;
import com.ginka.explainstone.speaker.PlayMode;
import com.ginka.explainstone.tile.SpeakerTileEntity;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.MessageKey;

import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.world.World;

/**
 * {@link PacketSpeakerAction#handle} 的落点：整包限速、畸形拒收、无方块动作分流、距离 / 方块 /
 * 方块实体校验、整包校验、归属、14 个动作分支的分发与收尾重取实体（D.21）。
 *
 * <p><b>纯结构拆分（U65）</b>：本类的全部判定、日志、回包顺序与写入顺序与拆分前的
 * {@code PacketSpeakerAction.handle} 逐行一致；线格式、字段、公开静态工厂、{@code isKnownAction}、
 * {@code resetHeavyActionThrottle}、{@code isHostName} 与状态仍留在 {@link PacketSpeakerAction}。
 *
 * <p>14 个动作按语义分组到私有方法，由 {@link #dispatch} 里的 switch 分发：
 * 列表写入（{@code SET_TRACKS} / {@code SET_TRACKS_AND_PLAY}）、播放控制（{@code PLAY} /
 * {@code PAUSE} / {@code STOP}）、参数设置（{@code SET_VOLUME} / {@code SET_RANGE} /
 * {@code SET_MODE}）、只读查询（{@code REQUEST_STATE} / {@code REQUEST_LIST} /
 * {@code QUERY} / {@code REPORT_DURATION}）与无方块的整目录动作（{@code RESCAN} /
 * {@code ADOPT_CACHE}，在 switch 之前分流）。
 */
final class SpeakerActionDispatch {

    private SpeakerActionDispatch() {
    }

    /** 动作的语义分组：只用于把 14 个动作分派到私有处理方法，不是协议值。 */
    enum ActionGroup {
        TRACKS,
        TRACKS_AND_PLAY,
        PLAY,
        TRANSPORT,
        SETTING,
        QUERY,
        REQUEST_STATE,
        REQUEST_LIST,
        REPORT_DURATION,
        RESCAN,
        ADOPT_CACHE
    }

    /**
     * 动作号 → 语义分组。与 {@link PacketSpeakerAction#isKnownAction(byte)} 同集合：
     * 0/1/2/3/5/6/7/8/9/10/14/15/16/17 有组；4 已退役、11/12/13 留给 U18/U19，其余返回 null
     * （未知动作在 {@link #handle} 的整包校验里先以 {@link PacketRejected#UNKNOWN_ACTION} 拒收）。
     */
    static ActionGroup groupOf(byte action) {
        switch (action) {
            case PacketSpeakerAction.SET_TRACKS:
                return ActionGroup.TRACKS;
            case PacketSpeakerAction.SET_VOLUME:
            case PacketSpeakerAction.SET_RANGE:
            case PacketSpeakerAction.SET_MODE:
                return ActionGroup.SETTING;
            case PacketSpeakerAction.PLAY:
                return ActionGroup.PLAY;
            case PacketSpeakerAction.PAUSE:
            case PacketSpeakerAction.STOP:
                return ActionGroup.TRANSPORT;
            case PacketSpeakerAction.REPORT_DURATION:
                return ActionGroup.REPORT_DURATION;
            case PacketSpeakerAction.QUERY:
                return ActionGroup.QUERY;
            case PacketSpeakerAction.REQUEST_STATE:
                return ActionGroup.REQUEST_STATE;
            case PacketSpeakerAction.REQUEST_LIST:
                return ActionGroup.REQUEST_LIST;
            case PacketSpeakerAction.SET_TRACKS_AND_PLAY:
                return ActionGroup.TRACKS_AND_PLAY;
            case PacketSpeakerAction.RESCAN:
                return ActionGroup.RESCAN;
            case PacketSpeakerAction.ADOPT_CACHE:
                return ActionGroup.ADOPT_CACHE;
            default:
                return null;
        }
    }

    /**
     * 原 {@code PacketSpeakerAction.handle} 的本体，逐行搬移（U65）。
     */
    static void handle(EntityPlayerMP player, PacketSpeakerAction message) {
        final BlockPos pos = message.pos();
        final byte action = message.action();
        final int value = message.value();
        final String text = message.text();
        final String malformed = message.malformed();
        // 整包限速（所有动作、含畸形包）：每玩家每 tick 最多 8 个（见 ChunkBudget）。
        // 这条包能改方块状态、改/写全局索引、触发整目录扫描并广播给附近玩家；不限速时改过的
        // 客户端按网络速度刷包就能把主线程 IO/广播占满。正常客户端一次点击只有一两条，
        // 人类操作远低于这个额度；超额静默丢弃（回话只会让它立刻重试）。
        if (player == null || !ChunkBudget.allowSpeakerAction(player.getUniqueID())) {
            return;
        }
        // 包本身就畸形（字段不足 / 字符串越界）：一个字都没读过，也就谈不上改什么
        if (malformed != null) {
            reject(player, pos, action, PacketRejected.MALFORMED, malformed);
            return;
        }
        // RESCAN 与哪块方块无关（{@code /es reload} 时玩家常在空地上）：放在方块校验之前分流，
        // 因此也不参与"8 格内"与"归属"那两条——它做的不是对某个方块的操作。
        if (action == PacketSpeakerAction.RESCAN) {
            rescanServer(player);
            return;
        }
        // ADOPT_CACHE 同理：它动的是本机的 cache/ 与曲库，与站在哪块方块旁边无关
        if (action == PacketSpeakerAction.ADOPT_CACHE) {
            adoptCacheServer(player);
            return;
        }
        World world = player.world;
        if (world == null || pos == null || !world.isBlockLoaded(pos)) {
            return;
        }
        // 操作类动作要求 8 格内；**取数据**（上报时长、要快照）按可听范围算——
        // 站在 10 格外听得见却拿不到快照，就会出现"进了范围但进度不对/干脆没声"（多人实测）。
        double limitSq = (action == PacketSpeakerAction.REPORT_DURATION
            || action == PacketSpeakerAction.REQUEST_STATE
            || action == PacketSpeakerAction.REQUEST_LIST)
            ? PacketSpeakerAction.MAX_DATA_DISTANCE_SQ : PacketSpeakerAction.MAX_DISTANCE_SQ;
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
        if (!PacketSpeakerAction.isKnownAction(action)) {
            reject(player, pos, action, PacketRejected.UNKNOWN_ACTION, String.valueOf(action));
            return;
        }
        List<String> incoming = null;
        if (action == PacketSpeakerAction.SET_TRACKS || action == PacketSpeakerAction.PLAY
            || action == PacketSpeakerAction.SET_TRACKS_AND_PLAY) {
            TrackListPayload.Result parsed =
                TrackListPayload.parse(text, SpeakerTileEntity.MAX_TRACKS);
            if (!parsed.ok()) {
                reject(player, pos, action, codeOf(parsed.problem()), parsed.detail());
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
        if ((action == PacketSpeakerAction.SET_TRACKS
            || action == PacketSpeakerAction.SET_TRACKS_AND_PLAY) && !CatalogStore.isTrusted()) {
            reject(player, pos, action, PacketRejected.CATALOG_UNAVAILABLE,
                CatalogStore.indexMissing() ? "index-missing" : "unreadable");
            return;
        }

        // 归属：只有"动过它"才算——要快照、查状态、报时长都不算，
        // 否则站在旁边听歌的人每 5 秒一次对账，会把「谁暂停的」刷成他自己
        if (action != PacketSpeakerAction.REQUEST_STATE && action != PacketSpeakerAction.QUERY
            && action != PacketSpeakerAction.REPORT_DURATION
            && action != PacketSpeakerAction.REQUEST_LIST) {
            tile.setLastOperator(player.getName());
        }

        if (!dispatch(player, world, pos, action, value, state, tile, incoming)) {
            return;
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
     * 按动作语义分组分发 14 个动作分支（原 {@code handle} 的 switch 原样搬移）。
     *
     * @return true 表示继续走收尾重取实体（原 switch 的 {@code break} 路径）；
     *         false 表示原分支 {@code return}（不重取实体）
     */
    private static boolean dispatch(EntityPlayerMP player, World world, BlockPos pos, byte action,
                                    int value, IBlockState state, SpeakerTileEntity tile,
                                    List<String> incoming) {
        ActionGroup group = groupOf(action);
        if (group == null) {
            // 走不到：不认识的号在 switch 之前就整包拒收了；留着与原 default 一致：不做事，仍走收尾
            return true;
        }
        switch (group) {
            case TRACKS:
                applyTracks(player, world, pos, state, tile, incoming);
                return true;
            case SETTING:
                applySetting(action, value, tile);
                return true;
            case PLAY:
                return applyPlay(player, world, pos, state, tile, incoming);
            case TRACKS_AND_PLAY:
                return applyTracksAndPlay(player, world, pos, state, tile, incoming);
            case TRANSPORT:
                return applyTransport(player, world, pos, action, state, tile);
            case REQUEST_STATE:
                sendStateWithList(player, tile);
                return false;
            case REQUEST_LIST:
                sendList(player, tile);
                return false;
            case QUERY:
                reportStatus(player, world, pos, state, tile);
                return false;
            case REPORT_DURATION:
                return applyReportDuration(pos, tile, value);
            case RESCAN:
            case ADOPT_CACHE:
                // RESCAN / ADOPT_CACHE 不在这里：在 handle 开头就分流走了（不需要方块）
                return false;
            default:
                // 走不到：不认识的号在 switch 之前就整包拒收了。留着只为"以后加了常量却忘了
                // 在 isKnownAction 里登记"时不至于执行到这里的空分支之外的行为
                return true;
        }
    }

    // ------------------------------------------------------------------ 列表写入

    /** {@code SET_TRACKS}：整份替换列表并回执（原样搬自 handle）。 */
    private static void applyTracks(EntityPlayerMP player, World world, BlockPos pos,
                                    IBlockState state, SpeakerTileEntity tile,
                                    List<String> incoming) {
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
    }

    /** {@code SET_TRACKS_AND_PLAY}：覆盖 / 只播 / 拒收（{@code logic/SubmitAndPlay}）。 */
    private static boolean applyTracksAndPlay(EntityPlayerMP player, World world, BlockPos pos,
                                              IBlockState state, SpeakerTileEntity tile,
                                              List<String> incoming) {
        // 三条分支由纯逻辑决定（{@code logic/SubmitAndPlay}，有单测）：覆盖 / 只播 / 拒收。
        // 判断放服务端而不是客户端：客户端手里的列表是快照、可能滞后（D.21），
        // 拿它比"和现有列表一致吗"会出现"该覆盖时没覆盖"。
        SubmitAndPlay.Decision decision = SubmitAndPlay.decide(incoming, tile.tracks());
        if (decision == SubmitAndPlay.Decision.EMPTY) {
            // 「提交并播放」的空列表等于"清空并播放"。界面上按钮是灰的，但服务端不指望
            // 客户端守规矩（伪造包 / 老客户端）：放过它只会留下一个空列表。
            reject(player, pos, PacketSpeakerAction.SET_TRACKS_AND_PLAY,
                PacketRejected.EMPTY_TRACKS, String.valueOf(incoming.size()));
            return false;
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
            return true;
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
        return true;
    }

    // ------------------------------------------------------------------ 播放控制

    /** {@code PLAY}：返回是否起播成功（失败时原分支直接 return，不走收尾）。 */
    private static boolean applyPlay(EntityPlayerMP player, World world, BlockPos pos,
                                     IBlockState state, SpeakerTileEntity tile,
                                     List<String> incoming) {
        return startPlayback(player, world, pos, state, tile, incoming);
    }

    /** {@code PAUSE} / {@code STOP}：返回是否继续走收尾重取实体。 */
    private static boolean applyTransport(EntityPlayerMP player, World world, BlockPos pos,
                                          byte action, IBlockState state, SpeakerTileEntity tile) {
        if (action == PacketSpeakerAction.PAUSE) {
            // 暂停**保留进度**：冻住已播基准，只停声源（决策 Q）
            if (tile.state() != PlaybackState.PLAYING) {
                return false;
            }
            tile.pause(world.getTotalWorldTime());
            setPlaying(world, pos, state, false, player.getName());
            return true;
        }
        // 停止才归零并回到第一首
        tile.stop(world.getTotalWorldTime());
        setPlaying(world, pos, state, false, player.getName());
        return true;
    }

    // ------------------------------------------------------------------ 参数设置

    /** {@code SET_VOLUME} / {@code SET_RANGE} / {@code SET_MODE}：数值越界由 TE 的 setter clamp。 */
    private static void applySetting(byte action, int value, SpeakerTileEntity tile) {
        switch (action) {
            case PacketSpeakerAction.SET_VOLUME:
                tile.setVolume(value);
                break;
            case PacketSpeakerAction.SET_RANGE:
                tile.setAudibleRange(value);
                break;
            case PacketSpeakerAction.SET_MODE:
                tile.setMode(PlayMode.byOrdinal(value));
                break;
            default:
                break;
        }
    }

    // ------------------------------------------------------------------ 只读查询

    /**
     * {@code REQUEST_STATE}：只发给请求者，先状态后名单，让客户端有快照后能直接收下名单。
     */
    private static void sendStateWithList(EntityPlayerMP player, SpeakerTileEntity tile) {
        // 只发给请求者：他自己看不到的方块没必要推送。
        // 附带一次名单：请求状态的都是"刚打开界面 / 刚进服 / 刚发现自己没快照"，
        // 这时客户端手上大概率也没有名单；一次给齐，省掉"先拿状态、再发现版本不对、再要列表"。
        // 先状态后名单（AUD-G-4）：客户端 acceptList 要求该坐标已有快照（G9-I2 防灌入），
        // 先发名单会被整份丢弃、状态到达后再多花一个 RTT 重拉；放在状态之后一次到位。
        ModNetwork.sendTo(player, tile.statePacket());
        PacketSpeakerList.sendTo(player, tile);
    }

    /** {@code REQUEST_LIST}：名单按需拉，只发给他，按 24 KB 分批（见 PacketSpeakerList）。 */
    private static void sendList(EntityPlayerMP player, SpeakerTileEntity tile) {
        // 名单按需拉：只发给他，同样按 24 KB 分批（见 PacketSpeakerList）
        PacketSpeakerList.sendTo(player, tile);
    }

    /** {@code QUERY}：服务端把自己看到的状态回一句到聊天栏。 */
    private static void reportStatus(EntityPlayerMP player, World world, BlockPos pos,
                                     IBlockState state, SpeakerTileEntity tile) {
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
    }

    /** {@code REPORT_DURATION}：返回是否继续走收尾重取实体（曲目为空时原分支直接 return）。 */
    private static boolean applyReportDuration(BlockPos pos, SpeakerTileEntity tile, int value) {
        // 停止态也接受——时长是曲目属性、不是播放状态，早报晚报都不影响推进逻辑
        // （Ticker 只在 PLAYING 时用）。
        String reporting = tile.currentTrack();
        if (reporting == null) {
            return false;
        }
        // value 是客户端给的任意 int：`value * 50` 用 int 会溢出，溢出后的"看起来合法"的
        // 数会被写进 index.ndjson（重启不丢、还会广播给所有人）。先按 TE 的同一区间夹，再乘。
        if (value < SpeakerTileEntity.DURATION_MIN_TICKS
            || value > SpeakerTileEntity.DURATION_MAX_TICKS) {
            Log.warn("时长被拒 pos=" + pos + " ticks=" + value
                + " name=" + reporting);
            return true;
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
        return true;
    }

    // ------------------------------------------------------------------ 起播与收尾辅助

    /**
     * 起播：{@code PLAY} 与「提交并播放」的一致分支共用。
     *
     * <p><b>PLAY 为什么自带曲目列表</b>：若"点播放"依赖另一条 {@code SET_TRACKS} 先落地，
     * 两条包之间只要有一条丢了或晚了，服务端就会因为"列表为空"拒绝播放，而客户端看到
     * {@code playing=false} 就永远不建声源（症状：勾选后点播放没声，取消再勾一下就响了）。
     * 把列表塞进 PLAY，一次原子生效。
     *
     * <p><b>但只在服务端还没有列表时采纳</b>：列表是服务端的状态，客户端手里的副本可能滞后
     * （TE 的 NBT 同步会整份重置，D.21）。无条件覆盖会出现"玩家一点播放，别人刚配好的列表
     * 被他那份旧副本盖掉"。要**显式覆盖**请走 {@code SET_TRACKS_AND_PLAY}。
     *
     * <p>语义：停止态 → 从这一首开头；暂停态 → **从暂停点续播**（决策 Q）；
     * 已经在播 → 幂等（界面没有"从头播放"按钮）。
     *
     * @return false 表示没起播（方块没有可播的曲目）
     */
    private static boolean startPlayback(EntityPlayerMP player, World world, BlockPos pos,
                                         IBlockState state, SpeakerTileEntity tile,
                                         List<String> incoming) {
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

    // ------------------------------------------------------------------ 无方块的整目录动作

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
        // 局域网访客不做：`store/` 与索引是房主的，重扫还会下架条目（与 adoptCache 同口径）
        if (!isHost(player, server)) {
            player.sendMessage(new TextComponentTranslation("msg.explainstone.admin.denied",
                String.valueOf(Permissions.level(player)), String.valueOf(2)));
            return;
        }
        if (!PacketSpeakerAction.allowHeavyAction()) {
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
        if (!PacketSpeakerAction.allowHeavyAction()) {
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
            && PacketSpeakerAction.isHostName(server.getServerOwner(), player.getName());
    }

    // ------------------------------------------------------------------ 回执与拒收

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
    private static void reject(EntityPlayerMP player, BlockPos pos, byte action, byte code,
                               String detail) {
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
}
