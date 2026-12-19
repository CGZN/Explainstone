package com.ginka.explainstone.server;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

import com.ginka.explainstone.logic.TickAllowance;

/**
 * 每个玩家每 tick 的操作额度：**分片收发一次最多换一次磁盘 IO，任何一种 C→S 包也不能无限刷**。
 *
 * <p>为什么要有这一层：分片协议在两端都是"收到一片再要下一片"，正常客户端一台设备永远只有
 * 一个在途请求（见 {@code FileFetcher} / {@code Uploader}）——但那只是客户端的自觉。服务端
 * 收到包就 {@code RandomAccessFile} 读/写一次，没有上界；一个改过的客户端按网络速度刷包，
 * 磁盘 IO 就跟着网络速度走。放到 20–40 人的服上，这是最容易做出"莫名卡顿"的一条路。
 * {@code PacketSpeakerAction} 同理：它能改方块状态、写全局索引、触发整目录扫描并广播，
 * 不限速时同样能刷满主线程。
 *
 * <p><b>为什么是"丢弃"而不是"排队"</b>：排队意味着要把包缓存下来，缓存本身就是攻击面
 * （内存涨、延迟涨，而且正常客户端根本不会触发）。超额就丢，正常客户端永远看不到区别。
 *
 * <p>额度的取法：正常客户端每 tick 最多发 4 片（{@code Uploader.CHUNKS_PER_TICK}），下载端
 * 一片一回。这里给下载 128、上传 64——远高于正常行为（局域网里不会误伤），又足够把
 * "按网络速度刷盘"压成每 tick 约 3.5 MB / 1.8 MB 的固定上限。讲解石操作包是界面点击 / 命令，
 * 人类一次点击至多一两条，给每 tick 8 条（160 条/秒）的余量，仍能把任意刷包压成常数。
 *
 * <p>讲解石之外还有三类入口，各自有自己的窗口：
 * <ul>
 *   <li>目录 / 账本 / 对账请求与客户端握手（{@link #allowMeta}）：一次请求换来一份回包，
 *       单独按"条"限，每玩家每 tick 8 条；</li>
 *   <li>管理动作（{@link #allowAdmin}）：命令级别的动作，每 tick 2 条；</li>
 *   <li>带名单的响应（{@link #allowListResponse}）：一条 {@code REQUEST_LIST} 最多换回约
 *       98 KB 的名单（{@code PacketSpeakerList} 分批），回执 {@code PacketPlaylistCommitted}
 *       同样带整份名单——按"条数 + 字节"双额度限，不能和 8 字节的小包共用一个按条算的额度。</li>
 * </ul>
 * 另有入口总闸 {@link #allowInbound}：在 Netty 线程上把"还没排进主线程的任务数"钉死，
 * 每玩家每 tick 最多 256 个 C→S 包。
 *
 * <p>线程：主线程（包处理器都切回 ServerWorld 调度队列）调用，但 {@link #allowInbound} 是在
 * Netty 线程上、排进主线程之前调用的——所以所有方法都是 {@code synchronized}。
 */
public final class ChunkBudget {

    /**
     * 下载：每玩家每 tick 最多 128 片（≈3.5MB/tick，约 70MB/s）。
     *
     * <p>**这不是精确限速，只是把上界钉死**。给得这么宽有两个原因：
     * <ol>
     *   <li>到达是成簇的：服务端一 tick 回了几片，客户端就在同一 tick 里把它们要完；</li>
     *   <li>卡顿之后会集中补：一次 2 秒的冻结攒下 8 拍、每拍 4 片的请求，下一拍会一起到。</li>
     * </ol>
     * 卡太紧的代价是"正常下载被判超时、白等 5 秒"，那比省下的那点 IO 严重得多。
     * 正常客户端的真实速率（一片一回）远低于这个数，所以它实际只拦"按网络速度无限刷包"。
     */
    private static final int DOWNLOAD_CHUNKS_PER_TICK = 128;
    /** 上传：每玩家每 tick 最多 64 片（≈1.8MB/tick，约 35MB/s）。客户端自己按 4 片/tick 发。 */
    private static final int UPLOAD_CHUNKS_PER_TICK = 64;
    /**
     * 上传询问：每玩家每 tick 最多 2 次。
     *
     * <p>一次询问不是"读一片"，而是**创建/清空一个 `.part` 文件**（外加一行 INFO 日志）。
     * 正常客户端一次点击问一次，重试也算得上；但这条路上没有任何限速，一个改过的客户端
     * 按包速率刷询问，就是每秒上百次小文件创建/删除 + 上百行日志——小操作组成的 IO 风暴。
     */
    private static final int QUERIES_PER_TICK = 2;
    /**
     * 讲解石操作包（`PacketSpeakerAction`）：每玩家每 tick 最多 8 条。
     *
     * <p>正常客户端一次点击/命令只发一两条，人类操作不会超过几条每秒；8/tick 留足连点、
     * 输入框同时提交音量+范围+列表之类的突发余量，同时把所有动作（改状态、写索引、
     * 重扫、上报时长）的总速率钉在常数上——**包括畸形包**，不靠各分支自己记得限速。
     */
    private static final int SPEAKER_ACTIONS_PER_TICK = 8;
    /**
     * 元数据 / 控制类请求：每玩家每 tick 最多 8 条。
     *
     * <p>覆盖 {@code ClientHello}、目录请求、删除账本请求、对账请求，以及各类畸形分支
     * （它们虽然什么都不做，但会写一行 WARN；不扣额度等于留了一条刷日志的路）。正常客户端
     * 登录时握手一次、对账 5 秒一次、账本 10 秒一次、目录请求只在版本变化时发，远低于 8。
     */
    private static final int META_REQUESTS_PER_TICK = 8;
    /**
     * 管理动作（{@code PacketAdminAction}）：每玩家每 tick 最多 2 条。
     *
     * <p>管理命令是低频操作（一次输入/点击一条）；不设额度时，未知或越权动作还会每次写审计、
     * usage 类动作会列目录统计。2/tick 足够人类使用，又把刷包压成常数。
     */
    private static final int ADMIN_ACTIONS_PER_TICK = 2;
    /** 带名单的响应：每玩家每 tick 最多 2 条（例如"状态里的名单 + 另一次请求"），字节额度另算。 */
    private static final int LIST_RESPONSES_PER_TICK = 2;
    /** 带名单的响应：每玩家每 tick 最多 128 KB（满编 256 首 × 128 字符的中文名单约 98 KB）。 */
    private static final int LIST_RESPONSE_BYTES_PER_TICK = 128 * 1024;
    /**
     * 入口总闸：每玩家每 tick 最多 256 个 C→S 包。
     *
     * <p>主线程调度队列（{@code ServerWorld.addScheduledTask}）原先没有上界：改过的客户端
     * 按网络速率把包源源不断排进去，主线程就要多处理同样多的任务。256/tick 高于正常客户端
     * 最坏突发（卡顿后补发的几十片分片 + 操作/对账），只拦"按网络速度刷任务"。
     */
    private static final int INBOUND_PACKETS_PER_TICK = 256;
    /**
     * 同一版本的整份目录列表最短重发间隔（毫秒）。
     *
     * <p>目录版本没变时重复要全量（伪造 {@code knownVersion}）没有意义：第一次已把这一版
     * 全部分批发给这个玩家了。1 秒内同版本不再重发；正常客户端 2 秒一轮的兜底轮询不受影响，
     * 目录真的变了（版本不同）则立即放行。
     */
    private static final long CATALOG_FULL_COOLDOWN_MS = 1000L;
    /**
     * 删除账本响应：每玩家每 tick 最多 2 份（满编 512 条约 21 KB，与名单响应同一量级）。
     * 一次账本请求最多换回整份账本，不按实际线字节扣额度时重复请求就是稳定的响应放大（G9-I3）。
     */
    private static final int DELETED_RESPONSES_PER_TICK = 2;
    /** 删除账本响应：每玩家每 tick 最多 64 KB（两份满编账本约 42 KB，留出余量）。 */
    private static final int DELETED_RESPONSE_BYTES_PER_TICK = 64 * 1024;
    /**
     * 同一版本删除账本的最短重发间隔（毫秒）：这一版客户端已经拿到了，同版本重问不再重发整份。
     */
    private static final long DELETED_SAME_VERSION_COOLDOWN_MS = 1000L;
    /** 记住的玩家数上限：只为兜住"下线事件漏了"的情况，超出后从头开始丢最旧的。 */
    private static final int MAX_PLAYERS = 256;

    private static final Map<UUID, TickAllowance> DOWNLOAD = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> UPLOAD = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> QUERY = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> SPEAKER_ACTION = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> META = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> ADMIN = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> LIST_COUNT = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> LIST_BYTES = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> INBOUND = new HashMap<UUID, TickAllowance>();
    /** 玩家最近一次收到整份目录的（版本、时刻），用于同版本退避（见 {@link #allowCatalogFull}）。 */
    private static final Map<UUID, CatalogPush> CATALOG_FULL = new HashMap<UUID, CatalogPush>();
    private static final Map<UUID, TickAllowance> DELETED_COUNT = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> DELETED_BYTES = new HashMap<UUID, TickAllowance>();
    /** 玩家最近一次收到删除账本的（版本、时刻），用于同版本退避（见 {@link #allowDeletedResponse}）。 */
    private static final Map<UUID, CatalogPush> DELETED_PUSH = new HashMap<UUID, CatalogPush>();
    private static long tick;

    private ChunkBudget() {
    }

    /** 服务端每 tick 调一次（{@link CatalogTicker} 带着走）。 */
    public static synchronized void tick() {
        tick++;
    }

    /** 这个玩家这个 tick 还能要一片吗（不能就静默丢弃：回一句"没有"会让客户端把这首记成 60 秒不存在）。 */
    public static synchronized boolean allowDownload(UUID player) {
        return take(DOWNLOAD, player, DOWNLOAD_CHUNKS_PER_TICK);
    }

    /** 这个玩家这个 tick 还能推一片吗（不能就中止本次上传，见 {@code UploadStore#onChunk}）。 */
    public static synchronized boolean allowUpload(UUID player) {
        return take(UPLOAD, player, UPLOAD_CHUNKS_PER_TICK);
    }

    /** 这个玩家这个 tick 还能发起一次上传询问吗（不能就静默丢弃：客户端会按超时收场）。 */
    public static synchronized boolean allowQuery(UUID player) {
        return take(QUERY, player, QUERIES_PER_TICK);
    }

    /** 这个玩家这个 tick 还能发一条讲解石操作包吗（不能就静默丢弃：回包只会招来更多重试）。 */
    public static synchronized boolean allowSpeakerAction(UUID player) {
        return take(SPEAKER_ACTION, player, SPEAKER_ACTIONS_PER_TICK);
    }

    /** 这个玩家这个 tick 还能发一条目录 / 账本 / 对账请求或握手吗（含畸形分支）。 */
    public static synchronized boolean allowMeta(UUID player) {
        return take(META, player, META_REQUESTS_PER_TICK);
    }

    /** 这个玩家这个 tick 还能发一条管理动作吗。 */
    public static synchronized boolean allowAdmin(UUID player) {
        return take(ADMIN, player, ADMIN_ACTIONS_PER_TICK);
    }

    /**
     * 这个玩家这个 tick 还能收一份带名单的响应吗（{@code PacketSpeakerList} 与
     * {@code PacketPlaylistCommitted} 共用）：条数与字节两个窗口都要放得下。
     *
     * <p>先查两个窗口的剩余量、都够了才一起扣——避免字节不够时白扣掉一次条数额度。
     */
    public static synchronized boolean allowListResponse(UUID player, int bytes) {
        if (player == null) {
            return false;
        }
        int cost = Math.max(0, bytes);
        TickAllowance count = window(LIST_COUNT, player, LIST_RESPONSES_PER_TICK);
        TickAllowance size = window(LIST_BYTES, player, LIST_RESPONSE_BYTES_PER_TICK);
        if (count.remaining(tick) < 1 || size.remaining(tick) < cost) {
            return false;
        }
        count.take(1, tick);
        size.take(cost, tick);
        return true;
    }

    /**
     * 这个玩家现在能不能收一份完整的目录列表：同一版本在
     * {@link #CATALOG_FULL_COOLDOWN_MS} 内只发一次。
     *
     * @param version 服务端当前目录版本
     * @param nowMs   单调/墙上毫秒（测试可传假时钟）
     * @return true = 放行并记下（version, nowMs）；false = 同版本刚发过，本次丢弃
     */
    public static synchronized boolean allowCatalogFull(UUID player, int version, long nowMs) {
        if (player == null) {
            return false;
        }
        if (CATALOG_FULL.size() > MAX_PLAYERS) {
            Iterator<UUID> iterator = CATALOG_FULL.keySet().iterator();
            while (iterator.hasNext() && CATALOG_FULL.size() > MAX_PLAYERS / 2) {
                iterator.next();
                iterator.remove();
            }
        }
        CatalogPush last = CATALOG_FULL.get(player);
        if (last != null && last.version == version
            && last.atMs <= nowMs && nowMs - last.atMs < CATALOG_FULL_COOLDOWN_MS) {
            return false;
        }
        CATALOG_FULL.put(player, new CatalogPush(version, nowMs));
        return true;
    }

    /**
     * 这个玩家现在能不能收一份删除账本（G9-I3）：同版本在
     * {@link #DELETED_SAME_VERSION_COOLDOWN_MS} 内不重发，且条数与字节两个窗口都要放得下。
     *
     * <p>先查冷却与两个窗口的剩余量、都够了才一起扣——避免字节不够时白扣掉一次条数额度。
     *
     * @param version 服务端当前删除账本版本
     * @param bytes   这次要发的整份账本实际线字节（{@code PacketDeletedList.wireBytes}）
     * @param nowMs   单调毫秒（测试可传假时钟）
     * @return true = 放行并记下（version, nowMs）；false = 本次丢弃（客户端手上已有或超额）
     */
    public static synchronized boolean allowDeletedResponse(UUID player, int version, int bytes,
                                                           long nowMs) {
        if (player == null) {
            return false;
        }
        int cost = Math.max(0, bytes);
        CatalogPush last = DELETED_PUSH.get(player);
        if (last != null && last.version == version
            && last.atMs <= nowMs && nowMs - last.atMs < DELETED_SAME_VERSION_COOLDOWN_MS) {
            return false;
        }
        TickAllowance count = window(DELETED_COUNT, player, DELETED_RESPONSES_PER_TICK);
        TickAllowance size = window(DELETED_BYTES, player, DELETED_RESPONSE_BYTES_PER_TICK);
        if (count.remaining(tick) < 1 || size.remaining(tick) < cost) {
            return false;
        }
        count.take(1, tick);
        size.take(cost, tick);
        if (DELETED_PUSH.size() > MAX_PLAYERS) {
            Iterator<UUID> iterator = DELETED_PUSH.keySet().iterator();
            while (iterator.hasNext() && DELETED_PUSH.size() > MAX_PLAYERS / 2) {
                iterator.next();
                iterator.remove();
            }
        }
        DELETED_PUSH.put(player, new CatalogPush(version, nowMs));
        return true;
    }

    /** 这个玩家这个 tick 还能让一个 C→S 包进入主线程调度队列吗（入口总闸，Netty 线程调用）。 */
    public static synchronized boolean allowInbound(UUID player) {
        return take(INBOUND, player, INBOUND_PACKETS_PER_TICK);
    }

    /** 下线：把全部窗口都摘掉，下次进服从满额度开始。 */
    public static synchronized void forget(UUID player) {
        if (player == null) {
            return;
        }
        DOWNLOAD.remove(player);
        UPLOAD.remove(player);
        QUERY.remove(player);
        SPEAKER_ACTION.remove(player);
        META.remove(player);
        ADMIN.remove(player);
        LIST_COUNT.remove(player);
        LIST_BYTES.remove(player);
        INBOUND.remove(player);
        CATALOG_FULL.remove(player);
        DELETED_COUNT.remove(player);
        DELETED_BYTES.remove(player);
        DELETED_PUSH.remove(player);
    }

    /** 服务端关停：连 tick 号一起归零（换存档后从头算，行为不依赖上一个世界跑到第几拍）。 */
    public static synchronized void reset() {
        DOWNLOAD.clear();
        UPLOAD.clear();
        QUERY.clear();
        SPEAKER_ACTION.clear();
        META.clear();
        ADMIN.clear();
        LIST_COUNT.clear();
        LIST_BYTES.clear();
        INBOUND.clear();
        CATALOG_FULL.clear();
        DELETED_COUNT.clear();
        DELETED_BYTES.clear();
        DELETED_PUSH.clear();
        tick = 0L;
    }

    private static boolean take(Map<UUID, TickAllowance> windows, UUID player, int limit) {
        if (player == null) {
            return false;
        }
        return window(windows, player, limit).take(1, tick);
    }

    /** 取（或新建）这个玩家在这张窗口表里的额度对象。调用方持有类锁。 */
    private static TickAllowance window(Map<UUID, TickAllowance> windows, UUID player, int limit) {
        if (windows.size() > MAX_PLAYERS) {
            // 正常路径会在下线时摘掉；这里兜的是"摘漏了"：宁可让所有人重置一次额度，
            // 也不让这张表跟着玩家数无限长
            Iterator<UUID> iterator = windows.keySet().iterator();
            while (iterator.hasNext() && windows.size() > MAX_PLAYERS / 2) {
                iterator.next();
                iterator.remove();
            }
        }
        TickAllowance allowance = windows.get(player);
        if (allowance == null) {
            allowance = new TickAllowance(limit);
            windows.put(player, allowance);
        }
        return allowance;
    }

    /** 一份目录推送的记录（版本 + 时刻）。 */
    private static final class CatalogPush {
        final int version;
        final long atMs;

        CatalogPush(int version, long atMs) {
            this.version = version;
            this.atMs = atMs;
        }
    }
}
