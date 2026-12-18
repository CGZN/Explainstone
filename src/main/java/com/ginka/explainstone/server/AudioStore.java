package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ChunkPlan;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketFileChunk;
import com.ginka.explainstone.util.Log;

import net.minecraft.entity.player.EntityPlayerMP;

/**
 * 服务端音频文件目录：把 {@code config/explainstone/music/} 里的曲目按需切片发给客户端。
 *
 * <p><b>为什么需要它</b>（多人实测）：「A 的方块播一首歌，B 没有这个文件 → B 一直没声音，
 * `/es reload` 也没用」——reload 只重扫本地目录，文件不在本地，扫一万次也扫不出来。
 * 曲目在服务端有一份，最直接的修法就是让客户端能按名字要过来。
 *
 * <p><b>这一步只到"按名字取整文件"</b>：没有 sha1、没有断点续传清单、没有上传，
 * 那些是上传的内容。这里刻意沿用上传的分片规则（{@link ChunkPlan}），
 * 到时候换的是"寻址方式"，传输这一段不用重写。
 *
 * <p>安全边界：文件名必须过 {@link TrackNames#sanitize}（挡路径穿越），大小上限
 * {@link #MAX_BYTES}，只发 {@code .ogg}。不按"附近有没有方块在播这首"做鉴权——
 * 音频文件目录本来就是服务端给玩家听的东西，多一道检查只会让"走近才要得到"变成新的一类怪问题。
 *
 * <p><b>分片读的线程与复用</b>：{@link #send} 全在主线程；同一 tick 内按 id 缓存解析结果
 * （文件 / 大小 / 缺失），并复用打开的 {@code RandomAccessFile}（LRU 上限
 * {@link #MAX_OPEN_HANDLES}）；每 tick 末由 {@link #endTick()} 统一关闭句柄并清缓存，
 * 不再每片都 open/seek/close 与多次 stat。
 */
public final class AudioStore {

    /**
     * 单个文件上限。**值只有一处**（{@link TransferLimits#MAX_TRACK_BYTES}）：
     * 它是两端约定，客户端上传前要拿同一个数做本地预检，不能各写一份。
     */
    public static final long MAX_BYTES = TransferLimits.MAX_TRACK_BYTES;

    private AudioStore() {
    }

    /**
     * 同一个 id 两次"重建实体"尝试之间的最小间隔（毫秒）。
     *
     * <p>为什么需要：{@link #resolveById} 会在实体缺失时顺手把补拷贝排进后台队列，而它挂在
     * **每一个分片请求**上。一份 5MB 的歌有 180 片；如果原件不可用（被占用、盘满、权限），
     * 没有这道闸就是 180 次补拷贝排队 / 重试日志，下一次播放再来 180 次——一次没声的歌能把盘磨穿。
     * 隔一分钟试一次足够了：真的修好了（解占用、腾空间），最多晚一分钟恢复。
     */
    private static final long RESTORE_COOLDOWN_MS = 60000L;

    /** id → 上一次尝试重建的时刻；超过 {@link #RESTORE_COOLDOWN_MS} 才允许再试。 */
    private static final java.util.Map<String, Long> LAST_RESTORE =
        new java.util.LinkedHashMap<String, Long>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(java.util.Map.Entry<String, Long> eldest) {
                // 上界只为防止"被反复要的 id 越来越多"把这张表撑大；一分钟后反正会重试
                return size() > 256;
            }
        };

    /** 这个 id 现在允许尝试重建实体吗（顺带记下这次尝试的时刻）。 */
    private static boolean canRestoreNow(TrackId id) {
        String key = id.hex();
        long now = System.currentTimeMillis();
        synchronized (LAST_RESTORE) {
            Long last = LAST_RESTORE.get(key);
            if (last != null && now - last.longValue() < RESTORE_COOLDOWN_MS) {
                return false;
            }
            LAST_RESTORE.put(key, Long.valueOf(now));
            return true;
        }
    }

    /** 服务端音频文件目录（与客户端同名，方便管理员直接把歌丢进去）。 */
    public static File musicDir() {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), Explainstone.MUSIC_DIR);
    }

    /**
     * id → 服务端实体文件（{@code store/<sha1>.ogg}）；不在索引里或文件不可发返回 null。
     *
     * <p>不直接信任 id 拼路径：先查索引。索引里有的 id 才可能是"管理员放进来过"的东西，
     * 否则就等于开放了"按 40 位十六进制枚举磁盘"。
     */
    public static File resolveById(TrackId id) {
        if (id == null) {
            return null;
        }
        File canonical = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        if (isServable(canonical)) {
            return canonical;
        }
        // 实体缺失（拷贝失败 / 被人当垃圾清掉）：先从投放口原件补一份（后台线程拷贝，不在这里等；
        // 本次分片直接回落原件发，拷贝完成后的下一片自然改用实体）。
        // 只回落不重建的话，"管理员后来删掉投放口原件"就会让这首彻底消失。
        // 重建按 id 限速（见 RESTORE_COOLDOWN_MS）：这条路径挂在每个分片请求上，不限制
        // 就是"每片排一次整文件复制"。
        String name = CatalogStore.nameOf(id);
        if (canRestoreNow(id) && CatalogStore.ensureEntity(id, name) && isServable(canonical)) {
            return canonical;
        }
        File source = name == null ? null : new File(musicDir(), name);
        if (isServable(source)) {
            return source;
        }
        // 到这里：实体发不出去，而且没有可用的原件——上传来的内容坏在盘上（断电留下的 0 字节、
        // 或盘满写的半截）。交给下一轮实体审计：它会摘掉条目（记删除账本 + 历史），名字随之释放，
        // 玩家重传一次就回来了。不摘的话这首歌永远"在列表里、永远下载失败、重传又被判重复"。
        CatalogStore.suspectBrokenEntity(id);
        return null;
    }

    /**
     * 名字 → 服务端的文件；不合法或不存在返回 null。（仍给"名字"这条路留一个查法：
     * `AudioStore` 内部与排障用，协议已经不走它。）
     *
     * <p>{@code sanitize} 之后必须与原值完全相同：否则 {@code ../} 这类名字会被"清洗成"
     * 另一个合法名字，等于绕过了路径检查。
     */
    public static File resolve(String name) {
        String safe = TrackNames.sanitize(name);
        if (safe == null || !safe.equals(name) || !safe.toLowerCase(java.util.Locale.ROOT).endsWith(".ogg")) {
            return null;
        }
        // **内容寻址的实体优先**（决策 AF）：同一份内容只存一份，名字只是别名。
        // 投放口里的原件被删掉也不影响已登记的曲目——服务端只从 `store/` 发数据。
        TrackId id = CatalogStore.idOf(safe);
        if (id != null) {
            File canonical = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
            if (isServable(canonical)) {
                return canonical;
            }
        }
        File file = new File(musicDir(), safe);
        return isServable(file) ? file : null;
    }

    /** 能发的最小条件：存在、非空、不超配额。 */
    private static boolean isServable(File file) {
        return file.isFile() && file.length() > 0L && file.length() <= MAX_BYTES;
    }

    /** 同一 tick 内最多同时留着几个打开的读句柄（多人并发下每个活跃曲目一个）。 */
    private static final int MAX_OPEN_HANDLES = 8;

    /** 一个打开的分片读句柄（按路径缓存；一次 tick 结束时全部关掉）。 */
    private static final class Handle {
        final File file;
        final RandomAccessFile raf;

        Handle(File file, RandomAccessFile raf) {
            this.file = file;
            this.raf = raf;
        }

        void close() {
            try {
                raf.close();
            } catch (IOException ignored) {
                // 只读句柄，关不掉不影响下一次打开
            }
        }
    }

    /** 同一 tick 内的解析结果（文件 + 总长）；没有解析到就是 missing。 */
    private static final class Resolved {
        final File file;
        final long totalBytes;

        Resolved(File file, long totalBytes) {
            this.file = file;
            this.totalBytes = totalBytes;
        }
    }

    /** 本 tick 已打开的读句柄（访问顺序 LRU）。只在主线程上由 synchronized 入口访问。 */
    private static final LinkedHashMap<String, Handle> HANDLES =
        new LinkedHashMap<String, Handle>(16, 0.75f, true);

    /** 本 tick 已解析过的 id → 文件 / 大小（含缺失哨兵，免得同一首的 180 片反复 stat）。 */
    private static final Map<TrackId, Resolved> RESOLVED = new HashMap<TrackId, Resolved>();

    /** {@link #RESOLVED} 里的"本 tick 解析过、确认发不了"哨兵。 */
    private static final Resolved MISSING = new Resolved(null, 0L);

    /**
     * 一个 tick 收尾：关掉复用句柄并作废本 tick 的解析缓存（{@link CatalogTicker} 每 tick 调一次）。
     *
     * <p>把句柄生命周期限制在一个 tick 内：同一首的连续几十片不再每片 open/seek/read/close 一次，
     * 同时句柄不会跨 tick 长期占着文件（Windows 上不会挡住管理员下架 / 替换实体）。
     */
    public static synchronized void endTick() {
        closeHandles();
        RESOLVED.clear();
    }

    /** 关停 / 换世界：与 {@link #endTick()} 相同（由 {@link CatalogTicker#reset()} 调）。 */
    public static synchronized void reset() {
        closeHandles();
        RESOLVED.clear();
    }

    private static void closeHandles() {
        Iterator<Map.Entry<String, Handle>> it = HANDLES.entrySet().iterator();
        while (it.hasNext()) {
            it.next().getValue().close();
            it.remove();
        }
    }

    private static Handle openHandle(File file, String key) throws IOException {
        Handle existing = HANDLES.get(key);
        if (existing != null) {
            return existing;
        }
        if (HANDLES.size() >= MAX_OPEN_HANDLES) {
            Iterator<Map.Entry<String, Handle>> it = HANDLES.entrySet().iterator();
            if (it.hasNext()) {
                Handle eldest = it.next().getValue();
                it.remove();
                eldest.close();
            }
        }
        Handle created = new Handle(file, new RandomAccessFile(file, "r"));
        HANDLES.put(key, created);
        return created;
    }

    /** 按偏移读一片（同 tick 复用句柄）。 */
    private static void readChunk(File file, long offset, byte[] data) throws IOException {
        String key = file.getAbsolutePath();
        Handle handle = openHandle(file, key);
        try {
            handle.raf.seek(offset);
            handle.raf.readFully(data);
        } catch (IOException e) {
            // 句柄坏了（文件被换 / 截断）：立刻丢掉，下一次请求重新打开 / 重新解析
            HANDLES.remove(key);
            handle.close();
            throw e;
        }
    }

    /**
     * 本 tick 内解析 id → 文件；同一 tick 里同一首的多个分片只查一次索引 / 做一次 stat / 一次补拷贝决策。
     * 返回 {@code null} = 发不了（缺失）。
     */
    private static Resolved resolveForSend(TrackId id) {
        Resolved cached = RESOLVED.get(id);
        if (cached != null) {
            return cached == MISSING ? null : cached;
        }
        CatalogStore.ensureScanned();
        if (!CatalogStore.containsId(id)) {
            RESOLVED.put(id, MISSING);
            return null;
        }
        File file = resolveById(id);
        if (file == null) {
            RESOLVED.put(id, MISSING);
            return null;
        }
        long total = file.length();
        if (total <= 0L || total > MAX_BYTES) {
            RESOLVED.put(id, MISSING);
            return null;
        }
        Resolved resolved = new Resolved(file, total);
        RESOLVED.put(id, resolved);
        return resolved;
    }

    /**
     * 发 id 的第 {@code index} 片给这个玩家（按内容寻址）。
     *
     * <p>每片都会走到这里（一首 5MB 的歌 ≈ 180 片）；同一 tick 内的索引解析、实体 stat 与
     * 文件句柄都复用（{@link #resolveForSend} / {@link #readChunk}），不再每片重新 open/close 一次。
     * 文件不存在时发一个 {@code totalBytes = -1} 的空片，客户端据此收尾并给出原因
     * ——**不能静默不发**，否则客户端会一直等，表现又回到"没声音也没提示"。
     */
    public static synchronized void send(EntityPlayerMP player, TrackId id, int index) {
        // **只发列表里有的 id**：客户端不该能用猜出来的 id 探服务端磁盘。
        // 列表还没扫过时 resolveForSend 会先扫一遍，否则连第一片都发不出去（表现为"一首歌永远下载中"）。
        Resolved resolved = resolveForSend(id);
        if (resolved == null) {
            ModNetwork.sendTo(player, PacketFileChunk.missing(id.hex()));
            return;
        }
        File file = resolved.file;
        long total = resolved.totalBytes;
        // **先验索引再算偏移**：index 由客户端给，`chunkStart` 对负数会抛 IllegalArgumentException，
        // 而这段跑在服务端主线程的调度任务里——一个畸形包就能换一次异常栈，客户端那边则白等 5 秒。
        if (!ChunkPlan.isValidIndex(index, total, ChunkPlan.CHUNK_BYTES)) {
            ModNetwork.sendTo(player, PacketFileChunk.missing(id.hex()));
            return;
        }
        int offset = (int) ChunkPlan.chunkStart(index, ChunkPlan.CHUNK_BYTES);
        int length = ChunkPlan.chunkLength(index, total, ChunkPlan.CHUNK_BYTES);
        if (length <= 0) {
            ModNetwork.sendTo(player, PacketFileChunk.missing(id.hex()));
            return;
        }
        byte[] data = new byte[length];
        try {
            readChunk(file, offset, data);
        } catch (IOException e) {
            Log.error("读曲目失败 " + file.getName(), e);
            ModNetwork.sendTo(player, PacketFileChunk.missing(id.hex()));
            return;
        }
        // 每片一行会写成百上千行（30MB ≈ 1100 片），把真正的错误埋掉；只记首片与末片
        if (index == 0 || offset + length >= total) {
            Log.debug("下发曲目 id=" + id.shortHex()
                + (index == 0 ? " 开始" : " 完成") + " 第 " + index + "/"
                + ChunkPlan.chunkCount(total, ChunkPlan.CHUNK_BYTES) + " 片 " + length + "/" + total
                + " 字节 → " + player.getName());
        }
        ModNetwork.sendTo(player, new PacketFileChunk(id, total, index, data));
    }
}
