package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.OggDuration;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

/**
 * 导入时的哈希调度面：**待算队列、在飞名单、算完的结果、线程池、投出令牌**。
 *
 * <p>从 {@code CatalogStore} 里拆出来的理由：那一类同时管"目录是什么"与"新文件怎么被算出来"。
 * 后者的失败方式是**卡住**（一个结果丢了，队列从此停摆），前者的失败方式是**列表不对**；
 * 混在一起时，读代码的人分不清某段逻辑在防哪一种。这里只做调度，**不认识目录条目、不写索引**——
 * 算完的结果交回给 {@code CatalogStore} 的 {@link Sink}（在主线程上执行），由它去登记。
 *
 * <p><b>三条不变量</b>（改这里之前先看清）：
 * <ol>
 *   <li><b>登记按投出顺序</b>：结果回得来的先后取决于文件大小，但登记次序必须是"目录列举次序"。
 *       实现是 {@link #submitted}（在飞，按投出顺序）+ {@link #ready}（算完但轮不到），
 *       只有队头那份才算"轮到"；</li>
 *   <li><b>代次作废</b>：会话代次统一由 {@link ServerSessionEpoch} 管（换存档 / 停服推进），
 *       每次投出另带递增令牌；{@link #reset()} 清空在飞名单后旧结果既对不上会话代次、也对不上
 *       当前令牌，一律丢掉——否则它会被登记进**新世界**的列表；</li>
 *   <li><b>一个结果都不能漏</b>：{@link Task} 里那个 {@code catch (Throwable)} 不能删。
 *       漏一条，它的名字就永远堵在 {@link #submitted} 里，后面的结果全被它挡住。</li>
 * </ol>
 */
public final class HashPipeline {

    /** 登记落点：由 {@code CatalogStore} 提供，**在主线程、且已经轮到它**时调用。 */
    public interface Sink {
        void apply(Result result);
    }

    /** 一次哈希的结果：名字 + 内容 id 或失败原因（连同后台解析出的编码与时长）。 */
    public static final class Result {
        public final String name;
        public final TrackId id;
        /** 哈希时读到的源文件快照（长度 + mtime）；登记前必须与当前源文件逐项相同。 */
        public final long lengthBytes;
        public final long mtimeMs;
        /**
         * 读取期间或落成后源文件快照已变化（含被覆盖 / 截断 / 删除）。
         *
         * <p>这种结果**不得写 MTIME、不得登记**：实体可能来自旧内容，主线程要按孤儿实体回滚并把名字重新入队。
         */
        public final boolean sourceChanged;
        public final IOException error;
        /** 实体页头认出的编码 / 解析出的时长（后台已从落好的 `store/<id>.ogg` 读完，主线程不再碰盘）。 */
        public final Codec codec;
        /**
         * 这份内容**确定**不是可播音频（页头里没有 Vorbis / Opus），不是"探针没探出来"。
         *
         * <p>两者必须分开：探针自己抛异常只说明"这一次没探明白"（磁盘抖动、文件被锁），
         * 那时不能下结论；而"读到了、确实认不出"就是**确定不合格**，登记这一侧要拒收。
         */
        public final boolean notAudio;
        public final long durationMs;
        /**
         * 本次哈希任务是否真的把 `store/<id>.ogg` 落成了（{@link StoreFiles#settle} 的返回值）。
         *
         * <p>目标本来就有完好同内容时为 {@code false}：实体可能是另一条在途写路径已经落好的，
         * 回滚不能把它当本次产物删掉（AUD-S1-1）。
         */
        public final boolean ownedEntity;
        /** 投出时的会话代次；只有与 {@link ServerSessionEpoch#current()} 相同才认。 */
        final int epoch;
        /** 投出令牌（每次 start 递增）：同名字重新投出后旧结果也认不出来。 */
        final long token;

        Result(String name, TrackId id, long lengthBytes, long mtimeMs, boolean sourceChanged,
               IOException error, int epoch, long token, Codec codec, long durationMs,
               boolean notAudio, boolean ownedEntity) {
            this.name = name;
            this.id = id;
            this.lengthBytes = lengthBytes;
            this.mtimeMs = mtimeMs;
            this.sourceChanged = sourceChanged;
            this.error = error;
            this.epoch = epoch;
            this.token = token;
            this.codec = codec;
            this.durationMs = durationMs;
            this.notAudio = notAudio;
            this.ownedEntity = ownedEntity;
        }
    }

    /**
     * 同时在飞的默认上限：2。
     *
     * <p>每个任务是"读一遍源文件 + 写一份实体"，两路刚好喂住 CPU 与磁盘；再多会把机械盘 / 网络盘
     * 的寻道打散，整批反而更慢。只剩一首时仍只有一路。可用 {@code settings.json} 的
     * {@code hashThreads} 覆盖，见 {@link #threadLimit}。
     */
    private static final int DEFAULT_IN_FLIGHT = 2;

    /**
     * 线程池的**上限**（不是并发数）：池按 8 建、线程按需创建。
     *
     * <p>为什么上限是 8 而不是核数：并发收益的上限在磁盘（同时几路顺序读还能保持吞吐），
     * 不在 CPU。NVMe 上 4–8 路基本到顶，机械盘 / 网络盘上一路最好；再多的线程只会排队，
     * 还会跟游戏抢核。
     */
    private static final int POOL_MAX = 8;

    /** 后台线程池：常驻 daemon、空闲不做事、优先级比常规低一档。 */
    private static final ExecutorService HASHER = Threads.fixed(
        "explainstone-hash", POOL_MAX, Thread.NORM_PRIORITY - 1);

    /**
     * 待算的名字。按名字去重（同一份文件"排进去了还没算完"时被再次发现，不该排第二遍），
     * 但保留插入顺序。
     *
     * <p>用 {@link LinkedHashSet} 而不是 {@code ArrayList}：扫描路径每个扫描节拍会对**每个**条目做一次
     * "在不在队列里"的询问——{@code List.contains} 是 O(n)，5000 个文件就是每秒数百万次字符串
     * 比较，纯 CPU 的假风暴。
     */
    private final LinkedHashSet<String> pending = new LinkedHashSet<String>();

    /**
     * 已经投出去、还没登记的名字 → 投出令牌，**按投出顺序**（同时是限流阀：{@code size()} 就是在途数）。
     * 令牌用来拒绝换一轮加载前的旧任务结果（会话代次之外的第二道身份）。
     */
    private final LinkedHashMap<String, Long> submitted = new LinkedHashMap<String, Long>();

    /** 算完但还不能登记的结果（前面还有更早投出的名字没回来）；键集合是 {@link #submitted} 的子集。 */
    private final Map<String, Result> ready = new HashMap<String, Result>();

    /** 后台算完、等主线程取走的结果。由 {@link #RESULT_LOCK} 保护。 */
    private final Queue<Result> results = new ArrayDeque<Result>();
    private final Object RESULT_LOCK = new Object();

    /** 投出令牌序号：只增不减，{@link #reset()} 也不归零（否则旧结果可能撞上新令牌）。 */
    private long submitSeq;

    /**
     * 后台任务的调度口子（单测注入）：把 `HASHER.execute` 换成测试自己的队列 / 同步执行。
     * 默认 `null` = 照常交给 `explainstone-hash` 线程池。
     */
    interface TaskQueue {
        void execute(Runnable task);
    }

    private static volatile TaskQueue taskQueue;

    /** 单测注入调度口子（传 `null` 恢复真实线程池）。 */
    static void setTaskQueueForTest(TaskQueue queue) {
        taskQueue = queue;
    }

    /**
     * 实体页头解析口子（编码 / 是不是"确定不是音频" / 时长）：单测可替换成抛异常的桩，
     * 验证解析失败只回落、不判死整条结果。
     *
     * <p>一次读盘拿全三样（{@link OggCodec#probe(File)}）：探针已经要把文件头读进内存，
     * 分成两次读只是多一次系统调用，却会让"编码"与"是不是音频"两条结论来自两次不同的读取。
     */
    interface EntityProbe {
        OggCodec.Head headOf(File entity);

        long durationMsOf(File entity);
    }

    private static final EntityProbe REAL_PROBE = new EntityProbe() {
        @Override
        public OggCodec.Head headOf(File entity) {
            return OggCodec.probe(entity);
        }

        @Override
        public long durationMsOf(File entity) {
            return OggDuration.durationMsOf(entity);
        }
    };

    private static volatile EntityProbe entityProbe = REAL_PROBE;

    /** 单测替换实体解析（传 `null` 恢复真实实现）。 */
    static void setEntityProbeForTest(EntityProbe probe) {
        entityProbe = probe == null ? REAL_PROBE : probe;
    }

    /** 这一拍允许多少个任务同时跑（0 以下不可能出现，调用方保证）。 */
    public int threadLimit(boolean allowParallel) {
        int configured = ServerSettings.hashThreads();
        if (configured > 0) {
            return Math.min(configured, POOL_MAX);
        }
        return allowParallel ? DEFAULT_IN_FLIGHT : 1;
    }

    /** 这个名字是否"已经在排队或在算"（扫描据此跳过重复发现）。 */
    public boolean isQueuedOrRunning(String name) {
        return pending.contains(name) || submitted.containsKey(name);
    }

    /** 排进待算队列；已经在里面就不重复排。 */
    public void enqueue(String name) {
        pending.add(name);
    }

    public int pendingSize() {
        return pending.size();
    }

    public int inFlight() {
        return submitted.size();
    }

    /** 队列跑空且没有在飞任务。 */
    public boolean idle() {
        return pending.isEmpty() && submitted.isEmpty();
    }

    /** 从队头取一个名字（{@link LinkedHashSet} 没有 {@code removeFirst}，用迭代器）。 */
    public String poll() {
        Iterator<String> iterator = pending.iterator();
        if (!iterator.hasNext()) {
            return null;
        }
        String name = iterator.next();
        iterator.remove();
        return name;
    }

    /** 投出一个任务（调用方已确认文件还在、且 {@link #inFlight()} 没到上限）。 */
    public void start(String name, File source) {
        final int epoch = ServerSessionEpoch.current();
        final long token = ++submitSeq;
        submitted.put(name, Long.valueOf(token));
        Log.debug("hash start name=" + name + " inflight=" + submitted.size());
        Task task = new Task(name, source, epoch, token);
        TaskQueue queue = taskQueue;
        if (queue != null) {
            queue.execute(task);
        } else {
            HASHER.execute(task);
        }
    }

    /**
     * 把算完的结果**按投出顺序**交给 {@code sink}（主线程调用）。
     *
     * <p>先按代次与在飞名单筛一遍，再只放行"队头那份"——中间那些算完了也得等，否则导入次序会
     * 变成"谁小谁先"。
     */
    public void drain(Sink sink) {
        Result done;
        while (true) {
            synchronized (RESULT_LOCK) {
                done = results.poll();
            }
            if (done == null) {
                break;
            }
            Long token = submitted.get(done.name);
            if (!ServerSessionEpoch.isCurrent(done.epoch) || token == null
                || token.longValue() != done.token) {
                // 上一个世界/上一次加载的任务，或者已经不在队列里的名字：对新表没有意义
                Log.debug("hash result dropped name=" + done.name + " epoch=" + done.epoch);
                continue;
            }
            ready.put(done.name, done);
        }
        while (!submitted.isEmpty()) {
            String head = submitted.keySet().iterator().next();
            Result next = ready.remove(head);
            if (next == null) {
                // 还在算：它后面的先不登记，等下一拍
                return;
            }
            submitted.remove(head);
            sink.apply(next);
        }
    }

    /**
     * 停服 / 换存档 / 重新读盘：三个表清空。会话代次由会话重置入口统一推进；
     * 重新读盘不推进会话代次，靠清空投出令牌让旧任务的结果对不上号而被丢掉。
     */
    public void reset() {
        pending.clear();
        submitted.clear();
        ready.clear();
        synchronized (RESULT_LOCK) {
            results.clear();
        }
    }

    /**
     * 后台任务：算 sha1 + 落实体。**不碰任何共享可变状态**，结果只往 {@link #results} 里放一条。
     *
     * <p>异常必须自己吞掉并交一条"失败结果"回去：漏一条，它的名字就永远留在 {@link #submitted}
     * 里，后面的结果全被它堵住、整个队列从此停摆（而且日志里什么都看不到）。
     */
    private final class Task implements Runnable {
        private final String name;
        private final File source;
        private final int epoch;
        private final long token;

        Task(String name, File source, int epoch, long token) {
            this.name = name;
            this.source = source;
            this.epoch = epoch;
            this.token = token;
        }

        @Override
        public void run() {
            TrackId id = null;
            long length = 0L;
            long mtime = 0L;
            boolean changed = false;
            IOException error = null;
            File tmp = null;
            Codec codec = Codec.UNKNOWN;
            boolean notAudio = false;
            long durationMs = 0L;
            boolean ownedEntity = false;
            try {
                if (!ServerSessionEpoch.isCurrent(epoch)) {
                    // 旧会话：不再读盘 / 写临时副本，交一条旧代次结果让 drain 按代次丢弃
                    error = new IOException("session epoch changed");
                } else {
                // 读前拍快照：长度与 mtime 一起作为"读到的是哪一份"的凭据，随结果带回主线程复核
                length = source.length();
                mtime = source.lastModified();
                // **一遍读完**：同时算 sha1 与写副本（原来"算哈希读一遍、复制再读一遍"）
                tmp = StoreFiles.incoming();
                id = Hasher.sha1OfWhileCopying(source, tmp);
                // 读后立刻再拍一次：覆盖中 / 尚未拷完的源文件会被这里拦下，绝不落成实体
                if (source.length() != length || source.lastModified() != mtime) {
                    changed = true;
                    id = null;
                } else if (!ServerSessionEpoch.isCurrent(epoch)) {
                    // 算哈希期间换了会话：不落实体，临时副本由 finally 清掉
                    error = new IOException("session epoch changed");
                } else {
                    // 目标名要等哈希算完才知道：临时副本在这里落成 store/<id>.ogg（已有同内容就丢掉）
                    ownedEntity = StoreFiles.settle(id, tmp);
                    tmp = null;   // 已经落成正式文件（或被判重合丢掉），finally 别再动它
                    // 编码与时长也从落好的实体读（8 KB 头 + 最多 256 KB 尾）：后台线程本来就在做文件 IO，
                    // 顺带读掉，主线程登记时不再为新曲目逐首碰盘（附录 G.1）。
                    // **解析单独 try/catch**（G.8 A2）：哈希与实体已经成功，解析抛异常只回落 UNKNOWN / 0，
                    // 不能把整条结果判死（否则实体已落盘却永远不登记，MTIME 又把重试也堵死）。
                    File entity = new File(StoreFiles.dir(), id.hex() + ".ogg");
                    try {
                        EntityProbe probe = entityProbe;
                        OggCodec.Head head = probe.headOf(entity);
                        codec = head == null ? Codec.UNKNOWN : head.codec;
                        // 判据与入口策略收在 CatalogAdmission（决策 DK）：投放口只有"确定认不出"才拒收；
                        // "读不到"只是判不了，按投放口策略放行，不下结论
                        notAudio = CatalogAdmission.dropRejects(head);
                        durationMs = probe.durationMsOf(entity);
                    } catch (Throwable t) {
                        Log.warn("hash entity probe failed id=" + id.shortHex(), t);
                        codec = Codec.UNKNOWN;
                        // **探针自己坏了 ≠ 文件不合格**（G.8 A2）：解析失败只回落，不能把整条结果判死
                        notAudio = false;
                        durationMs = 0L;
                    }
                    // 落成并探测实体后最终复核：此刻源文件又被换掉也要交回主线程回滚实体并重新入队
                    if (source.length() != length || source.lastModified() != mtime) {
                        changed = true;
                    }
                }
                }
            } catch (IOException e) {
                error = e;
                if (source.length() != length || source.lastModified() != mtime) {
                    changed = true;
                }
            } catch (RuntimeException e) {
                // 内存不够、路径非法这类：当成一次失败，队列必须能继续往下走
                error = new IOException(e.toString(), e);
                if (source.length() != length || source.lastModified() != mtime) {
                    changed = true;
                }
            } catch (Throwable e) {
                // Error（OOM 之类）也兜住：漏一条结果，它的名字就永远堵在 submitted 里
                error = new IOException(e.toString());
                if (source.length() != length || source.lastModified() != mtime) {
                    changed = true;
                }
            } finally {
                // 中途失败（读到一半 IO 错、内存不够）会留下一份几十兆的临时副本：
                // 它不以 `.ogg` 结尾，扫描与"放错目录"警告都看不见，只能在这里清
                if (tmp != null && tmp.isFile() && !tmp.delete()) {
                    Log.warn("hash temp remove failed file=" + tmp.getAbsolutePath());
                }
            }
            synchronized (RESULT_LOCK) {
                results.add(new Result(name, id, length, mtime, changed, error, epoch, token,
                    codec, durationMs, notAudio, ownedEntity));
            }
        }
    }
}
