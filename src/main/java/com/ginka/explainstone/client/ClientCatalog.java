package com.ginka.explainstone.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.ginka.explainstone.client.SpeakerPlayback;
import com.ginka.explainstone.media.CatalogAssembler;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketCatalogDigest;
import com.ginka.explainstone.net.PacketCatalogRequest;
import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;

/**
 * 客户端保存的**服务端音频文件列表**。
 *
 * <p>它回答一个问题：**服务端现在有什么歌可以给我**。之前的答案是"我本地目录里有什么"，
 * 于是在多人下"别人能点的歌我这里根本没有"，管理员补歌要等玩家重进世界。
 *
 * <p><b>它不取代 `TrackLibrary`</b>：{@code TrackLibrary} 仍然只负责"本地磁盘上有什么"
 * （能不能播、文件在不在、下到哪了），这份列表负责"能点什么"（`/es list`、`/es add all`
 * 的数据源）。两者混在一起，就会再次出现"列表里有、点下去没文件"和它的反面。
 *
 * <p><b>什么时候要</b>：进服后没人主动推全量——服务端只在目录变化时广播一个版本号，
 * 落后的客户端自己带着 {@code knownVersion} 去问（`PacketCatalogRequest`）。
 * 所以这里有一个 40 tick 的重试：老服务端不回包、或登录瞬间的包丢了，都不会永久卡在"未知"。
 *
 * <p>线程：全部在客户端主线程（包的 Handler 会切回来）。
 */
public final class ClientCatalog {

    /** 未知版本：还没收到过任何一份列表。 */
    public static final int UNKNOWN = -1;
    /** 没收到答案时重问的间隔（tick）。 */
    private static final int RETRY_TICKS = 40;
    /** 打开界面时，答案超过这么久就补问一次（纯兜底，不指望它发现变化）。 */
    private static final long STALE_REFRESH_MS = 30000L;

    /** 一份服务端目录与重试 / 答复记账：换世界 / 断线时整份作废。 */
    private static final class State {
        /** volatile：后台线程（{@code TrackLibrary} 的文件检查）会读这张索引。 */
        volatile int version = UNKNOWN;
        volatile List<TrackEntry> entries = Collections.emptyList();
        /**
         * 名字 → 条目。为什么要一张表：{@code TrackLibrary.fileOf} 每个方块每 tick 都会问一次名字对应的 id，
         * 线性扫 73 条再乘上方块数就是 O(n²)。列表本身很小，但这条路径在 tick 里。
         */
        volatile Map<String, TrackEntry> byName = Collections.emptyMap();
        /** 正在拼的这一份（分批到达）；拼装规则本身在 {@link CatalogAssembler}，那边有单测。 */
        final CatalogAssembler assembler = new CatalogAssembler();
        boolean wantRefresh;
        long lastRequestTick = Long.MIN_VALUE;
        /**
         * 收到过几次"答复"（{@code UNCHANGED} 或整份列表都算一次）。
         *
         * <p>为什么要一个计数器而不是看 {@link ClientCatalog#version()}：服务端回"你手上就是最新的"时版本不变，
         * 「应用更改」若只盯着版本号就会一直等下去，直到超时。计数一变就说明"问过、答了"。
         */
        long answers;
        /** 已经被丢弃的"版本倒退"值（日志按它去重，见 {@link ClientCatalog#apply(int, List)}）。 */
        int ignoredRewind = Integer.MIN_VALUE;
        /** 最后一次收到答复的墙上时间：界面打开时据此判断"要不要问"。 */
        volatile long lastAnswerMs;
        /**
         * 服务端**明确表示"现在给不了目录"**。
         *
         * <p>判据只有一处：我们连一份列表都没有（{@link ClientCatalog#UNKNOWN}），而服务端回的是
         * {@link PacketCatalogDigest#UNCHANGED}——正常情况下"你手上就是最新的"要求我们手上有东西，
         * 所以这个组合只可能是服务端自己的基线不可信（它拒绝发空表，见 {@code sendCatalog}）。
         *
         * <p>用途只有一个：界面据此把"服务端还没有音频文件"换成"服务端目录暂不可用"。
         * 两者对玩家的下一步完全不同——前者是"往里放歌"，后者是"找管理员处理索引"。
         */
        volatile boolean unavailable;

        void reset() {
            version = UNKNOWN;
            entries = Collections.emptyList();
            byName = Collections.emptyMap();
            assembler.reset();
            wantRefresh = false;
            lastRequestTick = Long.MIN_VALUE;
            lastAnswerMs = 0L;
            unavailable = false;
            ignoredRewind = Integer.MIN_VALUE;
        }
    }

    private static final State STATE = new State();

    private ClientCatalog() {
    }

    /** 当前版本；{@link #UNKNOWN} 表示还没收到过。 */
    public static int version() {
        return STATE.version;
    }

    public static boolean isKnown() {
        return STATE.version != UNKNOWN;
    }

    /** 服务端是否明确说过"目录现在给不了"（见 {@link State#unavailable}）。 */
    public static boolean isUnavailable() {
        return STATE.unavailable;
    }

    /** 整份列表（不含名字映射）；不知道列表时返回空。只读快照，调用方别改。 */
    public static List<TrackEntry> entries() {
        return STATE.entries;
    }

    /** 可点的曲目名（按服务端给的顺序）。不知道列表时返回空。 */
    public static List<String> names() {
        List<String> names = new ArrayList<String>(STATE.entries.size());
        for (TrackEntry entry : STATE.entries) {
            names.add(entry.name());
        }
        return Collections.unmodifiableList(names);
    }

    public static boolean contains(String name) {
        return entry(name) != null;
    }

    /** 名字 → 条目（含 id）；列表里没有返回 null。 */
    public static TrackEntry entry(String name) {
        return name == null ? null : STATE.byName.get(name);
    }

    /**
     * 名字 → id；列表里没有、或列表还没到，都返回 null。
     *
     * <p>这是**名字与身份之间唯一的桥**（决策 V：NBT 存名字，运行期解析成 id）。
     * 调用方拿到 null 时的正确反应是"先别动，等下一轮"——而不是当成"服务端没有这首"
     * （列表没到的那一瞬间两者长得一样，但含义完全不同）。
     */
    public static TrackId idOf(String name) {
        TrackEntry entry = entry(name);
        return entry == null ? null : entry.id();
    }

    /** 收一份列表/通告（客户端线程）。 */
    public static void accept(PacketCatalogDigest message) {
        if (message.total() == PacketCatalogDigest.UNCHANGED) {
            // 服务端说"你手上的就是最新的"：什么都不用做，但要停止重试
            STATE.wantRefresh = false;
            STATE.answers++;
            STATE.lastAnswerMs = System.currentTimeMillis();
            // 手上根本没有列表却被告知"就是最新的"：服务端自己也没有可信目录。
            // 它拒绝发空表，正是为了不让客户端把方块的列表整片标成"已不在目录"
            STATE.unavailable = STATE.version == UNKNOWN;
            if (!STATE.unavailable) {
                // UNCHANGED 也是一次完整目录答复：用已知列表对账本地音频索引，
                // 让 pending 在答复后仍不存在时回落 unsent（目录不可用时不回落）
                LocalMusicIndex.onCatalog(catalogIds(), true);
            }
            return;
        }
        if (message.total() == PacketCatalogDigest.ANNOUNCE) {
            // 服务端有新版本：版本不同才去要，避免"它一变，所有客户端立刻排队问"
            if (message.version() != STATE.version) {
                STATE.wantRefresh = true;
                requestNow(nowTick(Minecraft.getMinecraft()), false);
            }
            return;
        }
        if (message.total() >= 0) {
            // 拼装前先判断"要不要从头来"：换了版本、或中间丢了一批。
            // 真正拼的状态机在 CatalogAssembler（纯逻辑，单测覆盖丢批/换版本/空列表）。
            boolean restart = message.version() != STATE.assembler.version()
                || message.offset() != STATE.assembler.received();
            List<TrackEntry> complete = STATE.assembler.accept(message.version(),
                message.total(), message.offset(), message.entries());
            if (complete != null) {
                apply(message.version(), complete);
            } else if (restart && message.offset() != 0) {
                // 中间丢了一批：从 0 重新要（节流，避免畸形包把这里变成请求风暴）
                requestNow(nowTick(Minecraft.getMinecraft()), false);
            }
        }
    }

    /**
     * 这份整份列表是不是"版本倒退"：手上已经有一份，而它比手上那份还旧。
     *
     * <p>同一次连接内服务端版本只增不减，倒退只可能是它把内存表清空了（基线不可信、正在等
     * 重读）。这种包必须丢掉——收下它等于把玩家眼前的目录整片抹掉。{@code held} 为
     * {@link #UNKNOWN} 时永远不算倒退（那是"第一次拿到"，无论版本是多少都该收）。
     *
     * <p>抽成静态方法是为了让判据能单测（{@code ClientCatalogTest}），不掺客户端状态。
     */
    static boolean isRewind(int held, int incoming) {
        return held != UNKNOWN && incoming >= 0 && incoming < held;
    }

    private static void apply(int newVersion, List<TrackEntry> received) {
        if (isRewind(STATE.version, newVersion)) {
            // **版本倒退的整份列表不收**。同一次连接内服务端版本只增不减，倒退只可能是
            // 它把内存表清空了（基线不可信、正在等重读）。收下这份空或半份的表，等于把玩家已经
            // 看到的目录整片抹掉——界面上每一首都会变成"已不在目录"。
            //
            // 保留手上那份：等它回到 >= 版本时自然会换。日志按版本去重，免得每 40 tick 刷一行
            STATE.answers++;
            STATE.lastAnswerMs = System.currentTimeMillis();
            STATE.wantRefresh = false;
            if (STATE.ignoredRewind != newVersion) {
                STATE.ignoredRewind = newVersion;
                Log.warn("catalog rewind ignored from=" + STATE.version + " to=" + newVersion
                    + " tracks=" + received.size() + " (client keeps its list)");
            }
            return;
        }
        STATE.answers++;
        STATE.lastAnswerMs = System.currentTimeMillis();
        STATE.unavailable = false;
        // 同一版重复到达（进服时"登录补推"与"我自己去要"会各回一份）：
        // 内容一样就只更新指针，不重复打日志、不重复触发引擎重扫
        boolean unchanged = newVersion == STATE.version && received.size() == STATE.entries.size();
        STATE.version = newVersion;
        STATE.entries = Collections.unmodifiableList(new ArrayList<TrackEntry>(received));
        Map<String, TrackEntry> index = new LinkedHashMap<String, TrackEntry>();
        Map<String, TrackId> ids = new LinkedHashMap<String, TrackId>();
        for (TrackEntry entry : STATE.entries) {
            // 同名重复：后来者覆盖（服务端不会发这种列表，客户端也不该因此崩掉）
            index.put(entry.name(), entry);
            ids.put(entry.name(), entry.id());
        }
        STATE.byName = index;
        // 本地音频索引按当前服对账这份完整目录（决策 DO）：同名同 sha1 删关系、冲突记 need_rename、
        // pending 在完整答复里确认或回落
        LocalMusicIndex.onCatalog(ids, true);
        // 目录整份替换后同步取回门面的手动等待表（决策 DQ 第 4 批）：不在新目录里的曲目移出、
        // 仍在的更新别名；活动任务不打断
        FileFetcher.onCatalogReplaced();
        STATE.wantRefresh = false;
        if (unchanged) {
            return;
        }
        // 字段名用 ASCII：latest.log 是平台默认编码（中文 Windows = GBK），中文 grep 不到（见附录 C）
        Log.info("catalog version=" + STATE.version + " tracks=" + STATE.entries.size()
            + " (client)");
        // 列表变了可能带来新的可播文件，也可能让某些名字消失：让引擎立刻重扫一次
        SpeakerPlayback.requestScan();
    }

    /**
     * 引擎每 tick 调一次。
     *
     * <p>换世界/断线时整份作废：不同服务端的两份列表混在一起，比"没有列表"更糟。
     */
    public static void tick(Minecraft minecraft) {
        if (minecraft == null || minecraft.world == null) {
            reset();
            return;
        }
        if (!STATE.wantRefresh && STATE.version != UNKNOWN) {
            return;
        }
        requestNow(nowTick(minecraft), false);
    }

    /**
     * 打开界面时用：**只有手上没有、或者答案太旧才问**。
     *
     * <p>每开一次界面就强制重问的话，服务端得把整份目录重新拼一遍发下来——界面打开这一下
     * 变成一次没必要的往返。目录变化服务端本来就会 {@code ANNOUNCE}，这里只在"未知"或
     * {@link #STALE_REFRESH_MS} 内没答过时补问一次，纯兜底。
     */
    public static void requestRefreshIfStale() {
        long now = System.currentTimeMillis();
        if (STATE.version == UNKNOWN || STATE.answers == 0L || now - STATE.lastAnswerMs >= STALE_REFRESH_MS) {
            requestRefresh();
        }
    }

    /** `/es reload` 用：**绕过节流**强制重问一次。 */
    public static void requestRefresh() {
        STATE.wantRefresh = true;
        requestNow(nowTick(Minecraft.getMinecraft()), true);
    }

    /** 当前目录的"名字 → 内容 id"映射（列表未知时为空表）。 */
    private static Map<String, TrackId> catalogIds() {
        Map<String, TrackId> ids = new LinkedHashMap<String, TrackId>();
        for (TrackEntry entry : STATE.entries) {
            ids.put(entry.name(), entry.id());
        }
        return ids;
    }

    private static long nowTick(Minecraft minecraft) {
        return minecraft == null || minecraft.world == null
            ? Long.MIN_VALUE : minecraft.world.getTotalWorldTime();
    }

    /**
     * 发一次请求。
     *
     * <p>`force=false` 时按 {@link #RETRY_TICKS} 节流。<b>节流对"通告"也生效</b>——
     * 否则进服那一刻"我主动要"和"服务端登录补推"会各触发一次，服务端回两份整列表
     * （客户端日志里会出现两条同版本的 `catalog version=1`）。
     */
    private static void requestNow(long nowTick, boolean force) {
        if (!force && STATE.lastRequestTick != Long.MIN_VALUE && nowTick != Long.MIN_VALUE
            && nowTick >= STATE.lastRequestTick && nowTick - STATE.lastRequestTick < RETRY_TICKS) {
            return;
        }
        STATE.lastRequestTick = nowTick;
        // 未知时发哨兵值而不是 -1：服务端的版本从 1 开始，但哨兵能让"未知"这件事在协议里显式化
        ModNetwork.sendToServer(new PacketCatalogRequest(
            STATE.version == UNKNOWN ? PacketCatalogRequest.UNKNOWN : STATE.version));
    }

    private static void reset() {
        STATE.version = UNKNOWN;
        STATE.entries = Collections.emptyList();
        STATE.byName = Collections.emptyMap();
        STATE.assembler.reset();
        STATE.wantRefresh = false;
        STATE.lastRequestTick = Long.MIN_VALUE;
        STATE.lastAnswerMs = 0L;
        STATE.unavailable = false;
        STATE.ignoredRewind = Integer.MIN_VALUE;
    }
}
