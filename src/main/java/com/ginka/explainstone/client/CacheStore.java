package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ChunkPlan;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

/**
 * 下载缓存落地的唯一文件操作层（决策 DQ 第 2 批）。
 *
 * <p>它独占 {@code cache/<sha1>.ogg.part} 的打开与按偏移写、摘要收尾、旧成品替换、改名
 * {@code cache/<sha1>.ogg} 与清理，路径统一由 {@link LibraryFiles} / {@link TrackLibrary#cachedFileOf}
 * 给出。需求计算、等待队列、活动任务与网络请求仍在客户端主线程；这里只接收不可变的任务参数
 * （{@link TrackId}、字节数组、片号、是否末片、任务令牌、缓存代次），磁盘操作全部排进单线程
 * {@code explainstone-fetch-io}。
 *
 * <p><b>令牌 / 代次 / 所有权</b>：主线程调用 {@link #begin(long, TrackId)} 把某曲目的文件所有权
 * 交给一个任务令牌并取得当前缓存代次；{@link #reset()} / {@link #clearState()} / {@link #refetch}
 * 递增缓存代次并撤销令牌，{@link #discard} 只撤销单个任务。每个 IO 副作用（首写打开 / 截断
 * {@code .part}、写片、摘要收尾、备份 / 删除旧成品、改名、清理 {@code .part}）执行前都复核代次、
 * 令牌与按 {@link TrackId} 的所有权；失去所有权的任务不做写入，清理也只删自己的 {@code .part}，
 * 不碰已有新持有者的文件。后台结果经 {@code ClientThreads.postToMain} 投回主线程，主线程再按
 * {@code (token, epoch)} 复核，迟到结果直接丢弃。
 *
 * <p><b>落盘安全</b>：片号必须严格连续（0、1、2、…），非末片必须是完整 28 KiB，末片不超过
 * 28 KiB；摘要只在严格连续片序上 {@code update}，收齐后不重读整文件。摘要与 id 一致才替换旧成品：
 * 旧目标先改名为 {@code <sha1>.ogg.old} 备份，新文件改名成功后再删备份；任何一步失败都删掉
 * {@code .part} 并恢复旧目标，不留下内容不符的成品，也不删除原本有效的缓存。启动清理处理
 * {@code *.ogg.part}（删除遗留半成品）与 {@code *.ogg.old}（成品存在则删备份，成品缺失则把备份
 * 恢复为成品；AUD-C2-6），已完成文件不动。
 */
public final class CacheStore {

    /** 未完成分片文件后缀。 */
    private static final String PART_SUFFIX = ".ogg.part";
    /** 替换旧成品时的临时备份后缀（仅在收尾瞬间存在）。 */
    private static final String BACKUP_SUFFIX = ".ogg.old";

    /** 下载落地唯一磁盘线程（线程名由决策 DQ 固定）。 */
    private static final ExecutorService IO = Threads.single("explainstone-fetch-io");

    /** 保护缓存代次、所有权与撤销表；锁内只做内存操作，不做磁盘 IO。 */
    private static final Object LOCK = new Object();
    private static long epoch;
    private static final Map<TrackId, Long> OWNERS = new HashMap<TrackId, Long>();
    private static final Set<Long> REVOKED = new HashSet<Long>();

    /** 会话表（令牌 → 打开中的写入状态），只由 IO 线程访问；测试清理入口在无并发时使用。 */
    private static final Map<Long, Session> SESSIONS = new HashMap<Long, Session>();

    /** 后台结果类型。 */
    public enum ResultType {
        /** 非末片写入 / 校验失败。 */
        WRITE_FAILED,
        /** 末片写入、摘要校验或替换旧成品失败。 */
        FINALIZE_FAILED,
        /** 收齐、摘要校验通过并改名落地。 */
        COMPLETED
    }

    /** 一次写片或收尾的结论；回到主线程时仍带 token / epoch 供外层复核。 */
    public static final class Result {

        private final ResultType type;
        private final long token;
        private final long epoch;
        private final TrackId id;
        private final int index;
        private final boolean last;
        private final String reason;

        private Result(ResultType type, long token, long epoch, TrackId id, int index,
                       boolean last, String reason) {
            this.type = type;
            this.token = token;
            this.epoch = epoch;
            this.id = id;
            this.index = index;
            this.last = last;
            this.reason = reason == null ? "" : reason;
        }

        public ResultType type() {
            return type;
        }

        public boolean success() {
            return type == ResultType.COMPLETED;
        }

        public long token() {
            return token;
        }

        public long epoch() {
            return epoch;
        }

        public TrackId id() {
            return id;
        }

        public int index() {
            return index;
        }

        public boolean last() {
            return last;
        }

        public String reason() {
            return reason;
        }

        @Override
        public String toString() {
            return "Result{" + type + ", token=" + token + ", epoch=" + epoch
                + ", id=" + (id == null ? "?" : id.shortHex()) + ", index=" + index
                + ", last=" + last + ", reason=" + reason + "}";
        }
    }

    /** 结果接收者：只会在客户端主线程、且 token / epoch 仍有效时被调用。 */
    public interface Listener {
        void onResult(Result result);
    }

    /** 一个令牌正在写的现场；句柄与摘要器只由 IO 线程使用。 */
    private static final class Session {

        final long token;
        final TrackId id;
        final long epoch;
        final File target;
        final File part;
        final MessageDigest digest;
        RandomAccessFile out;
        int nextIndex;
        long bytes;

        Session(long token, TrackId id, long epoch, File target, File part,
                RandomAccessFile out, MessageDigest digest) {
            this.token = token;
            this.id = id;
            this.epoch = epoch;
            this.target = target;
            this.part = part;
            this.out = out;
            this.digest = digest;
        }
    }

    private CacheStore() {
    }

    /**
     * 主线程：开始一个任务，把曲目 {@code id} 的文件所有权交给 {@code token}。
     *
     * @return 当前缓存代次；令牌已被撤销或不能使用时返回 -1（不取得所有权）
     */
    public static long begin(long token, TrackId id) {
        if (id == null) {
            throw new IllegalArgumentException("id 不能为空");
        }
        synchronized (LOCK) {
            if (REVOKED.contains(Long.valueOf(token))) {
                return -1L;
            }
            Long previous = OWNERS.get(id);
            if (previous != null && previous.longValue() != token) {
                // 同一曲目换任务：旧令牌作废，旧任务的迟到结果与清理不再生效
                REVOKED.add(previous);
            }
            OWNERS.put(id, Long.valueOf(token));
            return epoch;
        }
    }

    /** 主线程：当前缓存代次。 */
    public static long epoch() {
        synchronized (LOCK) {
            return epoch;
        }
    }

    /** 主线程：这个令牌是否仍持有该曲目的文件所有权。 */
    public static boolean owns(long token, TrackId id) {
        if (id == null) {
            return false;
        }
        synchronized (LOCK) {
            Long owner = OWNERS.get(id);
            return owner != null && owner.longValue() == token
                && !REVOKED.contains(Long.valueOf(token));
        }
    }

    /**
     * 主线程：提交一片写入任务。只有当前所有权持有者会被接受；非持有者 / 已撤销令牌静默忽略
     * （迟到写入不得触碰新任务的文件，也不产生回调）。成功非末片不回调；写入失败或末片收尾
     * 结果经 {@link Listener} 回到主线程。
     */
    public static void writeChunk(final long token, final TrackId id, final int index,
                                  final byte[] data, final boolean last,
                                  final Listener listener) {
        if (id == null || data == null) {
            return;
        }
        final long taskEpoch;
        synchronized (LOCK) {
            Long owner = OWNERS.get(id);
            if (owner == null || owner.longValue() != token
                || REVOKED.contains(Long.valueOf(token))) {
                return;
            }
            taskEpoch = epoch;
        }
        try {
            ClientThreads.execute(IO, new Runnable() {
                @Override
                public void run() {
                    writeChunkIo(taskEpoch, token, id, index, data, last, listener);
                }
            });
        } catch (RejectedExecutionException e) {
            postResult(failure(taskEpoch, token, id, index, last,
                "写入失败：" + e.getMessage()), listener);
        }
    }

    /**
     * 主线程：任务失败 / 取消后的现场清理。撤销该令牌的所有权（仍归它时）、关闭该任务的句柄并
     * 删除它自己的 {@code .part}；若该曲目已有新持有者则只关旧句柄，不删文件。
     */
    public static void discard(final long token, final TrackId id) {
        if (id == null) {
            return;
        }
        synchronized (LOCK) {
            Long owner = OWNERS.get(id);
            if (owner != null && owner.longValue() == token) {
                OWNERS.remove(id);
            }
            REVOKED.add(Long.valueOf(token));
        }
        submitCleanup(new Runnable() {
            @Override
            public void run() {
                cleanupForToken(token, id);
            }
        });
    }

    /** 主线程：会话重置（断线 / 换服）。递增缓存代次、撤销全部令牌，旧任务迟到结果作废。 */
    public static void reset() {
        invalidateAll();
    }

    /** 主线程：{@code /es reload} 清空取回状态，与 {@link #reset()} 一样作废全部缓存令牌。 */
    public static void clearState() {
        invalidateAll();
    }

    /**
     * 主线程：缓存判坏重新取回（只动这一首，AUD-C2-1）。只撤销该 id 的所有权与持有令牌、
     * 排一次该 id 的现场清理（关闭旧句柄并删除未被新任务接管的 {@code .part}）；其它曲目的任务与
     * 全局缓存代次不受影响，正在下载的别的曲目照常继续。已存在的坏成品由 {@code CacheVerifier}
     * 负责删除后再调用这里。
     */
    public static void refetch(final TrackId id) {
        if (id == null) {
            return;
        }
        synchronized (LOCK) {
            Long owner = OWNERS.remove(id);
            if (owner != null) {
                REVOKED.add(owner);
            }
        }
        submitCleanup(new Runnable() {
            @Override
            public void run() {
                cleanupForId(id);
            }
        });
    }

    /**
     * 把启动时遗留的 {@code *.ogg.part} 清理任务排入 {@code explainstone-fetch-io}。
     * 只删没有当前所有权持有者的 {@code .part}，已完成 {@code <sha1>.ogg} 不动；若旧清理被延迟到
     * 新任务写好 {@code .part} 之后执行，这里会跳过已有持有者的文件。
     */
    public static void cleanupPartials() {
        submitCleanup(new Runnable() {
            @Override
            public void run() {
                File dir = TrackLibrary.cacheDir();
                if (dir == null || !dir.isDirectory()) {
                    return;
                }
                File[] files = dir.listFiles();
                if (files == null) {
                    return;
                }
                for (File file : files) {
                    if (!file.isFile()) {
                        continue;
                    }
                    String name = file.getName();
                    if (name.endsWith(BACKUP_SUFFIX)) {
                        // AUD-C2-6：替换旧成品的瞬间被杀留下的 .ogg.old——成品在就删备份，
                        // 成品不在就把备份恢复回成品，避免永久残留要重下。
                        String base = name.substring(0, name.length() - BACKUP_SUFFIX.length());
                        if (TrackId.parseOrNull(base) == null) {
                            continue;
                        }
                        File target = new File(file.getParentFile(), base + ".ogg");
                        if (target.exists()) {
                            file.delete();
                        } else if (!file.renameTo(target)) {
                            Log.warn("恢复缓存旧成品失败： " + name);
                        }
                        continue;
                    }
                    if (!name.endsWith(PART_SUFFIX)) {
                        continue;
                    }
                    String base = name.substring(0, name.length() - PART_SUFFIX.length());
                    TrackId id = TrackId.parseOrNull(base);
                    if (id != null && hasOwner(id)) {
                        continue;
                    }
                    file.delete();
                }
            }
        });
    }

    /** 测试清理：关闭全部未收尾句柄并清空代次 / 所有权 / 撤销表（不执行任何磁盘删除）。 */
    static void clearForTest() {
        synchronized (LOCK) {
            for (Session session : SESSIONS.values()) {
                closeOut(session);
            }
            SESSIONS.clear();
            OWNERS.clear();
            REVOKED.clear();
            epoch = 0L;
        }
    }

    private static void invalidateAll() {
        synchronized (LOCK) {
            for (Long token : OWNERS.values()) {
                REVOKED.add(token);
            }
            OWNERS.clear();
            epoch++;
        }
        submitCleanup(new Runnable() {
            @Override
            public void run() {
                cleanupStaleSessions();
            }
        });
    }

    private static void writeChunkIo(long taskEpoch, long token, TrackId id, int index,
                                     byte[] data, boolean last, Listener listener) {
        if (!isTaskCurrent(taskEpoch, token, id)) {
            cleanupStaleTask(token, id);
            return;
        }
        Long key = Long.valueOf(token);
        Session session = SESSIONS.get(key);
        if (session != null && (!session.id.equals(id) || session.epoch != taskEpoch)) {
            // 同一令牌被其他任务 / 旧代次复用：旧现场按失效处理，绝不写进新文件
            closeAndRemove(key, session);
            cleanupStaleTask(token, id);
            return;
        }
        if (session == null) {
            session = openSession(taskEpoch, token, id, index, last, listener);
            if (session == null) {
                return;
            }
            SESSIONS.put(key, session);
        }
        String error = validateChunk(session, index, data, last);
        if (error != null) {
            failSession(session, index, last, error, listener);
            return;
        }
        if (!isTaskCurrent(taskEpoch, token, id)) {
            cleanupStaleTask(token, id);
            return;
        }
        try {
            session.out.seek(ChunkPlan.chunkStart(index, ChunkPlan.CHUNK_BYTES));
            session.out.write(data);
            session.digest.update(data, 0, data.length);
            session.nextIndex = index + 1;
            session.bytes += data.length;
        } catch (IOException e) {
            Log.error("无法写入缓存文件 " + session.part, e);
            failSession(session, index, last, "写入失败：" + e.getMessage(), listener);
            return;
        }
        if (!isTaskCurrent(taskEpoch, token, id)) {
            cleanupStaleTask(token, id);
            return;
        }
        if (last) {
            finalizeSession(session, index, listener);
        }
    }

    private static Session openSession(long taskEpoch, long token, TrackId id, int index,
                                       boolean last, Listener listener) {
        if (!isTaskCurrent(taskEpoch, token, id)) {
            cleanupStaleTask(token, id);
            return null;
        }
        File target = TrackLibrary.cachedFileOf(id);
        if (target == null || target.getParentFile() == null) {
            postResult(failure(taskEpoch, token, id, index, last, "无法写入音频文件目录"), listener);
            return null;
        }
        // 同一曲目的旧现场（旧令牌或旧代次）先关掉句柄，新任务才能安全截断 .part
        closeSessionsForIdExcept(id, token);
        if (!isTaskCurrent(taskEpoch, token, id)) {
            cleanupStaleTask(token, id);
            return null;
        }
        File parent = target.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) {
            postResult(failure(taskEpoch, token, id, index, last, "无法写入音频文件目录"), listener);
            return null;
        }
        File part = new File(parent, id.hex() + PART_SUFFIX);
        RandomAccessFile out = null;
        try {
            out = new RandomAccessFile(part, "rw");
            if (!isTaskCurrent(taskEpoch, token, id)) {
                closeQuietly(out);
                cleanupStaleTask(token, id);
                return null;
            }
            out.setLength(0L);
        } catch (IOException e) {
            closeQuietly(out);
            Log.error("无法写入缓存文件 " + part, e);
            deletePartIfSafe(token, id, part);
            postResult(failure(taskEpoch, token, id, index, last,
                "写入失败：" + e.getMessage()), listener);
            return null;
        }
        return new Session(token, id, taskEpoch, target, part, out, Hasher.newDigest());
    }

    private static String validateChunk(Session session, int index, byte[] data, boolean last) {
        if (data == null) {
            return "分片为空";
        }
        int length = data.length;
        if (index != session.nextIndex) {
            return "分片乱序：期望 " + session.nextIndex + "，收到 " + index;
        }
        if (length <= 0 || length > ChunkPlan.CHUNK_BYTES) {
            return "分片长度不符：" + length;
        }
        if (!last && length != ChunkPlan.CHUNK_BYTES) {
            return "非末片长度不符：" + length;
        }
        if (session.bytes + length > TransferLimits.MAX_TRACK_BYTES) {
            return "曲目超过最大大小";
        }
        return null;
    }

    private static void finalizeSession(Session session, int index, Listener listener) {
        closeOut(session);
        if (!isTaskCurrent(session.epoch, session.token, session.id)) {
            cleanupStaleTask(session.token, session.id);
            return;
        }
        TrackId actual = Hasher.finish(session.digest);
        if (!isTaskCurrent(session.epoch, session.token, session.id)) {
            cleanupStaleTask(session.token, session.id);
            return;
        }
        if (!actual.equals(session.id)) {
            failSession(session, index, true,
                "内容校验失败（要的是 " + session.id.shortHex() + "，收到 "
                    + actual.shortHex() + "）", listener);
            return;
        }
        File target = session.target;
        File part = session.part;
        File backup = new File(target.getParentFile(), session.id.hex() + BACKUP_SUFFIX);
        boolean hadTarget = false;
        if (!isTaskCurrent(session.epoch, session.token, session.id)) {
            cleanupStaleTask(session.token, session.id);
            return;
        }
        if (target.exists()) {
            if (backup.exists() && !backup.delete()) {
                failSession(session, index, true, "旧文件删不掉", listener);
                return;
            }
            if (!target.renameTo(backup)) {
                failSession(session, index, true, "旧文件删不掉", listener);
                return;
            }
            hadTarget = true;
        }
        if (!isTaskCurrent(session.epoch, session.token, session.id)) {
            restoreBackup(target, backup, hadTarget);
            cleanupStaleTask(session.token, session.id);
            return;
        }
        if (!part.renameTo(target)) {
            restoreBackup(target, backup, hadTarget);
            failSession(session, index, true, "改名失败（可能被杀软占用）", listener);
            return;
        }
        if (!isTaskCurrent(session.epoch, session.token, session.id)) {
            // 改名完成后才发现任务已作废：新成品不能留下，有旧成品则恢复
            target.delete();
            restoreBackup(target, backup, hadTarget);
            cleanupStaleTask(session.token, session.id);
            return;
        }
        if (hadTarget) {
            backup.delete();
        }
        SESSIONS.remove(Long.valueOf(session.token));
        postResult(new Result(ResultType.COMPLETED, session.token, session.epoch, session.id,
            index, true, ""), listener);
    }

    private static void failSession(Session session, int index, boolean last, String reason,
                                    Listener listener) {
        closeAndRemove(Long.valueOf(session.token), session);
        deletePartIfSafe(session.token, session.id, session.part);
        postResult(failure(session.epoch, session.token, session.id, index, last, reason), listener);
    }

    private static Result failure(long epoch, long token, TrackId id, int index, boolean last,
                                  String reason) {
        return new Result(last ? ResultType.FINALIZE_FAILED : ResultType.WRITE_FAILED,
            token, epoch, id, index, last, reason);
    }

    private static void postResult(final Result result, final Listener listener) {
        if (result == null || listener == null) {
            return;
        }
        ClientThreads.postToMain(new Runnable() {
            @Override
            public void run() {
                if (!isResultCurrent(result)) {
                    return;
                }
                listener.onResult(result);
            }
        });
    }

    private static boolean isTaskCurrent(long taskEpoch, long token, TrackId id) {
        synchronized (LOCK) {
            if (taskEpoch != epoch) {
                return false;
            }
            Long owner = OWNERS.get(id);
            return owner != null && owner.longValue() == token
                && !REVOKED.contains(Long.valueOf(token));
        }
    }

    private static boolean isResultCurrent(Result result) {
        synchronized (LOCK) {
            if (result.epoch != epoch) {
                return false;
            }
            Long owner = OWNERS.get(result.id);
            return owner != null && owner.longValue() == result.token;
        }
    }

    private static boolean hasOwner(TrackId id) {
        synchronized (LOCK) {
            return OWNERS.containsKey(id);
        }
    }

    /** 失效任务收尾：若自己开过句柄，关闭并只在无新持有者时删除自己的 .part；没有现场就什么都不碰。 */
    private static void cleanupStaleTask(long token, TrackId id) {
        Session session = SESSIONS.remove(Long.valueOf(token));
        if (session == null) {
            return;
        }
        closeOut(session);
        if (session.id.equals(id)) {
            deletePartIfSafe(token, id, session.part);
        }
    }

    /** 单曲 refetch 的现场清理：关掉该 id 的旧会话，并在没有新持有者时删掉它的 .part。 */
    private static void cleanupForId(TrackId id) {
        closeSessionsForIdExcept(id, Long.MIN_VALUE);
        File target = TrackLibrary.cachedFileOf(id);
        if (target == null || target.getParentFile() == null) {
            return;
        }
        File part = new File(target.getParentFile(), id.hex() + PART_SUFFIX);
        deletePartIfSafe(Long.MIN_VALUE, id, part);
    }

    private static void cleanupForToken(long token, TrackId id) {
        Session session = SESSIONS.get(Long.valueOf(token));
        if (session == null || !session.id.equals(id)) {
            return;
        }
        SESSIONS.remove(Long.valueOf(token));
        closeOut(session);
        deletePartIfSafe(token, id, session.part);
    }

    private static void cleanupStaleSessions() {
        long current;
        synchronized (LOCK) {
            current = epoch;
        }
        List<Long> staleKeys = new ArrayList<Long>();
        List<Session> stale = new ArrayList<Session>();
        for (Map.Entry<Long, Session> entry : SESSIONS.entrySet()) {
            if (entry.getValue().epoch != current) {
                staleKeys.add(entry.getKey());
                stale.add(entry.getValue());
            }
        }
        for (Long key : staleKeys) {
            SESSIONS.remove(key);
        }
        for (Session session : stale) {
            closeOut(session);
            deletePartIfSafe(session.token, session.id, session.part);
        }
    }

    private static void closeSessionsForIdExcept(TrackId id, long keepToken) {
        List<Long> remove = new ArrayList<Long>();
        for (Map.Entry<Long, Session> entry : SESSIONS.entrySet()) {
            Session session = entry.getValue();
            if (session.id.equals(id) && session.token != keepToken) {
                closeOut(session);
                remove.add(entry.getKey());
            }
        }
        for (Long key : remove) {
            SESSIONS.remove(key);
        }
    }

    private static void closeAndRemove(Long key, Session session) {
        if (SESSIONS.get(key) == session) {
            SESSIONS.remove(key);
        }
        closeOut(session);
    }

    private static void deletePartIfSafe(long token, TrackId id, File part) {
        if (part == null) {
            return;
        }
        Long owner;
        synchronized (LOCK) {
            owner = OWNERS.get(id);
        }
        if (owner != null && owner.longValue() != token) {
            // 该曲目已有新持有者：旧清理不得删除新任务正在用的 .part
            return;
        }
        if (part.exists()) {
            part.delete();
        }
    }

    private static void restoreBackup(File target, File backup, boolean hadTarget) {
        if (!hadTarget || target.exists()) {
            return;
        }
        if (!backup.renameTo(target)) {
            Log.warn("恢复缓存旧成品失败： " + target.getName());
        }
    }

    private static void closeOut(Session session) {
        RandomAccessFile out = session.out;
        session.out = null;
        closeQuietly(out);
    }

    private static void closeQuietly(RandomAccessFile out) {
        if (out == null) {
            return;
        }
        try {
            out.close();
        } catch (IOException e) {
            // 关不掉就算了；下一次首写会先截断再重建
        }
    }

    private static void submitCleanup(Runnable task) {
        try {
            ClientThreads.execute(IO, task);
        } catch (RejectedExecutionException e) {
            Log.warn("缓存清理任务无法排队：" + e.getMessage());
        }
    }
}
