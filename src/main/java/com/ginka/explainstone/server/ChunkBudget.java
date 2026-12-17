package com.ginka.explainstone.server;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

import com.ginka.explainstone.logic.TickAllowance;

/**
 * 每个玩家每 tick 的操作额度：**分片收发一次最多换一次磁盘 IO，讲解石操作包也不能无限刷**。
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
 * <p>线程：主线程（包处理器都切回 ServerWorld 调度队列），方法全部 synchronized。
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
    /** 记住的玩家数上限：只为兜住"下线事件漏了"的情况，超出后从头开始丢最旧的。 */
    private static final int MAX_PLAYERS = 256;

    private static final Map<UUID, TickAllowance> DOWNLOAD = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> UPLOAD = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> QUERY = new HashMap<UUID, TickAllowance>();
    private static final Map<UUID, TickAllowance> SPEAKER_ACTION = new HashMap<UUID, TickAllowance>();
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

    /** 下线：把四个窗口都摘掉，下次进服从满额度开始。 */
    public static synchronized void forget(UUID player) {
        if (player == null) {
            return;
        }
        DOWNLOAD.remove(player);
        UPLOAD.remove(player);
        QUERY.remove(player);
        SPEAKER_ACTION.remove(player);
    }

    /** 服务端关停：连 tick 号一起归零（换存档后从头算，行为不依赖上一个世界跑到第几拍）。 */
    public static synchronized void reset() {
        DOWNLOAD.clear();
        UPLOAD.clear();
        QUERY.clear();
        SPEAKER_ACTION.clear();
        tick = 0L;
    }

    private static boolean take(Map<UUID, TickAllowance> windows, UUID player, int limit) {
        if (player == null) {
            return false;
        }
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
        return allowance.take(1, tick);
    }
}
