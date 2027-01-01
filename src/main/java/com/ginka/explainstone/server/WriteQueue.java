package com.ginka.explainstone.server;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.WriteSchedule;
import com.ginka.explainstone.util.Log;

/**
 * 磁盘写出的**唯一出口**：主线程拍内容，后台单线程编码 + 落盘。
 *
 * <p><b>两种写法，两条路</b>：
 * <ul>
 *   <li><b>追加</b>（{@link #append}）：文件是 NDJSON，一次变更只追加一行。这是常规路径——
 *       改一首歌不再重写整表，成本与库的规模无关。</li>
 *   <li><b>压缩</b>（{@link #compact}）：把当前状态全量写一遍再原子替换，把历史上同一 id 的
 *       多条记录一并扔掉。由调用方按"增量已经攒到多大"决定什么时候做（见
 *       {@link #shouldCompact}）。</li>
 * </ul>
 *
 * <p><b>追加绝不能"覆盖"</b>：4.2.6 的槽语义是"每个文件只有一个待写内容，新快照顶掉旧的"，
 * 那对全量覆盖是对的（中间版本对谁都没有意义），对增量是**致命的**——顶掉一次就是丢一批变更。
 * 所以追加字节在这里是**累积**的（{@code ByteArrayOutputStream}），只增不减；只有压缩会把它清零
 * （因为压缩写出的全量已经包含了它）。
 *
 * <p><b>压缩优先于追加</b>：两种都待写时先压缩。提交压缩时会先清掉累积器——快照是刚按内存拍的，
 * 已经包含那些行（不清的话 `history` 会把同一事件写两遍）；之后新到的追加留在累积器里，
 * 取走压缩任务时**拼在快照后面**一起写出，这样"快照之后、写盘之前"的变更也不会丢。
 * 万一压缩失败，那批追加会**放回队首**重试，不会丢。
 *
 * <p><b>失败</b>：写失败（盘满、文件被占用）隔 {@link #RETRY_MS} 重试一次；再失败就记一行
 * {@code write dropped} 并放弃**自动**重试。**东西不丢**：追加的字节仍留在累积器里，压缩的那份
 * 全量**放回槽里**（放回是必须的——它在 {@link #compact} 提交时已经把累积器清掉了，
 * 快照一丢，那批变更就只剩内存）。两者都还处于"没写出去"的状态：下一次任何提交都会连它一起写，
 * 停服时 {@link #flushAndWait(long)} 也会给每个槽**再试一次**，再失败才记
 * {@code write flush gave up}。
 *
 * <p><b>旧格式文件的退场</b>：4.2.6 及以前的 {@code index.json} / {@code deleted.json} /
 * {@code history.json} 只在首次迁移时读一次；迁移写出的 ndjson **整份落盘成功**之后，就按
 * {@link #dropLegacyWhenWritten} 的标记把它删掉。删之前它是唯一能回滚的副本——所以顺序只能是
 * "先写成功，再删"，反过来一旦压缩失败就两份都没了。
 *
 * <p><b>线程与换世界</b>：单线程 {@code explainstone-writer}，daemon。停服时
 * {@link #flushAndWait(long)} 由主线程调用（这是唯一会等它的地方，等不到就打一行 timeout 继续走）。
 * 调用方随后（{@code CatalogStore.reset()}）用 {@link #resetEpoch()} 清空三槽并推进代次：
 * 旧世界还没落盘 / 正在编码的任务在落盘前发现代次不符就放弃，新世界的追加不会被旧快照盖住。
 */
public final class WriteQueue {

    /**
     * 一份**全量**内容（压缩用）。
     *
     * <p>实现类**必须**在主线程构造时把数据复制走（构造后不再引用任何可变容器），
     * {@link #encodeTo(OutputStream)}（默认实现调 {@link #encode()}）在写线程上调用，而且可能被调用不止一次（重试）。
     */
    public interface Snapshot {
        /** 序列化成要原样写进文件的字节。在写线程上调用。 */
        byte[] encode();

        /**
         * 流式写出同一份内容（写线程调）：默认走 {@link #encode()} 再写出；内容可能很大时
         * （历史快照最多 1024 组 × 32 条）可覆写它，一边格式化一边写盘，不必先在堆里拼出
         * 整份 byte[]（再和后续追加行拼一份 payload，峰值会到 2–3 倍）。
         */
        default void encodeTo(OutputStream out) throws IOException {
            out.write(encode());
        }
    }

    /**
     * 三个落盘文件。
     *
     * <p>文件名只在这里出现一次：读、写、迁移三条路径都从这里取，免得各写一遍路径之后走岔。
     * {@code legacyName} 是 4.2.6 及以前的整份 JSON——只用于**首次迁移**读取。迁移写出的
     * ndjson **整份落盘成功**之后，旧文件就删掉：删之前它是唯一能回滚的副本，所以顺序只能是
     * "先写成功、再删"。删失败只记一行，下次启动会把它当"已被取代"再删一次。
     */
    public enum Kind {
        INDEX("index.ndjson", "index.json"),
        DELETED("deleted.ndjson", "deleted.json"),
        HISTORY("history.ndjson", "history.json");

        private final String fileName;
        private final String legacyName;

        Kind(String fileName, String legacyName) {
            this.fileName = fileName;
            this.legacyName = legacyName;
        }
    }

    /** 攒多久（毫秒）：内容停下 1 秒就写。 */
    private static final long DEBOUNCE_MS = 1000L;
    /** 最长攒多久（毫秒）：一直有变化也要在这之前写一次，否则崩一次丢掉的就是一整段。 */
    private static final long MAX_WAIT_MS = 2000L;
    /** 写失败后隔多久重试（毫秒）。 */
    private static final long RETRY_MS = 5000L;
    /** 停服时等最后一次落盘的上限（毫秒）：等不到就放弃等待，别把关服卡死。 */
    private static final long FLUSH_TIMEOUT_MS = 5000L;
    /** resetEpoch 等压缩提交改名的上限（毫秒）：等不到就放弃等待并推进代次（AUD-S2-4）。 */
    private static final long RESET_WAIT_MS = 5000L;
    /**
     * {@link #write} 的第三种返回值：**编码失败**（内容本身坏），与 IO 失败要区别对待——
     * 前者重试同一份没有意义，后者值得重排；两者的"增量行放回"是一样的。
     */
    private static final long ENCODE_FAILED = -2L;
    /**
     * {@link #write} 的第四种返回值：**基线没了**。
     *
     * <p>追加的前提是"文件里已经有基础数据"，而索引被外部删掉 / 截断之后这个前提不成立：
     * 从 0 字节重新追加，得到的是"只有后几行"的碎文件——重启一读，{@code ok=true}（读得出来）、
     * 条目却少一大半，绕过"索引丢了"的闸，静默丢歌。所以写之前先比一次大小，小了就不写，
     * 由调用方（{@code CatalogStore.flushDeferred}）拍一份全量重新落盘。
     */
    private static final long REBUILD_NEEDED = -3L;
    /**
     * 任务属于上一个世界（代次已变）：不写盘、不动任何状态（见 {@link #resetEpoch()}）。
     * 与 {@link #ENCODE_FAILED} / {@link #REBUILD_NEEDED} 一样只在写线程与 {@link #loop()} 之间传。
     */
    private static final long ABANDONED = -4L;
    /** 超过这个耗时就记一行 warn：盘开始变慢是"服务器周期性一顿"最早的信号。 */
    private static final long SLOW_WRITE_MS = 200L;
    /**
     * 压缩的最小门槛（字节）：增量小于它也压缩就是白折腾——小文件（几百条以内）全量写也就几十毫秒。
     *
     * <p>为什么不设成"增量超过全量的 1.5 倍"：全量很小的时候那个判据永远够不着，文件会一直长。
     * 两个条件取**或**：{@code 增量 > 64KiB} 或 {@code 增量 > 上次全量}，够哪个都压。
     */
    private static final long MIN_COMPACT_BYTES = 64L * 1024L;

    private static final Object LOCK = new Object();

    private static final Slot[] SLOTS = new Slot[Kind.values().length];

    static {
        Kind[] kinds = Kind.values();
        for (int i = 0; i < kinds.length; i++) {
            SLOTS[i] = new Slot(kinds[i]);
        }
    }

    /**
     * 一个落盘槽的全部待写状态（按 {@link Kind} 一一对应）。所有字段都在 {@link WriteQueue#LOCK} 下读写。
     */
    private static final class Slot {
        final Kind kind;
        /** 这个槽的写调度（静默 / 最长等待 / 失败重试）。 */
        WriteSchedule when;
        /** 待追加的字节（累积，**不覆盖**）。 */
        ByteArrayOutputStream append;
        /** 待压缩的全量内容（可以覆盖：新的一定包含旧的）。 */
        Snapshot compact;
        /** 自上次压缩以来提交过的追加字节数（"文件大概长到多大了"，用来判压缩）。 */
        long appended;
        /** 上次压缩写出的字节数（0 = 还没压缩过）。 */
        long compactBytes;
        /**
         * 压缩正在写（已取走、还没写完）。
         *
         * <p>{@link Slot#shouldCompact} 必须看它：{@code appended} 要等写**成功**才减，
         * 而写一份全量可能要好几百毫秒。不看的话，写线程还没写完，调用方每个看家节拍就会再判一次
         * "该压了"，每次都拍一份全表快照（几千条 POJO 的拷贝），白白做几遍。
         */
        boolean compacting;
        /** 这一份内容已经重试过一次了吗（失败两次就放弃自动重试，见类注释）。 */
        boolean retried;
        /**
         * 已知的"盘上应该有这么多字节"。
         *
         * <p>追加写只在**文件里已经有基础数据**时才成立。索引被外部删掉（或截成半截）之后，
         * 追加会从 0 字节重新建一个文件，里面只有后几行：重启读得出来、条目却少一大半，
         * 于是 {@code CatalogIndex.load} 判 {@code ok=true}、绕过"索引丢了"的闸，静默丢歌。
         *
         * <p>所以记一个大小基线：读盘成功后由调用方 {@link WriteQueue#noteBaseline} 记一次，之后每次写成功
         * 顺带更新。真去写之前比一次，比基线小就说明文件被动过——放弃这次追加，改请调用方拍全量
         * （见 {@link WriteQueue#rebuildNeeded}）。{@code 0} = 还没有基线（没读过盘 / 文件本来就是空的）。
         *
         * <p>只记大小、不记内容：判"文件是不是被换了"一个 stat 就够，读一遍是几千行。
         */
        long base;
        /** 这个槽的基线丢了、全量重写还没提交（见 {@link WriteQueue#rebuildNeeded}）。 */
        boolean rebuild;
        /**
         * 这个槽因为"盘上文件比基线小"被退回（追加写不进去），正在等整份重写。
         *
         * <p>与 {@code rebuild} 区分：编码失败也会置 rebuild（让看门狗拍全量），但那种槽后续的
         * 追加仍然写得出去，停服冲洗不能跳过它。只有基线丢失退回的槽才该跳过（否则热循环）。
         */
        boolean baselineStuck;
        /**
         * 迁移完成后要删掉的旧格式文件。
         *
         * <p>**不能提交完就删**：迁移时 ndjson 还一个字节都没有，压缩任务只是排进队里。这时候删
         * `index.json`，万一压缩失败，两份就都没了。所以记一个标记，等这个槽的**整份压缩写成功**
         * 之后才动手——那时盘上的 ndjson 已经是完整状态，旧文件才真的多余。
         */
        boolean legacyDrop;

        Slot(Kind kind) {
            this.kind = kind;
            reset();
        }

        /** 回到这个槽刚初始化时的状态（换世界 / 停服隔离时清空）。 */
        void reset() {
            when = new WriteSchedule(DEBOUNCE_MS, MAX_WAIT_MS);
            append = new ByteArrayOutputStream();
            appended = 0L;
            compact = null;
            compactBytes = 0L;
            compacting = false;
            retried = false;
            base = 0L;
            rebuild = false;
            baselineStuck = false;
            legacyDrop = false;
        }

        /** 立刻写（紧急提交 / 停服冲洗，调用方必须持有 {@link WriteQueue#LOCK}）。 */
        void writeNow(long now) {
            when.touchNow(now);
        }

        /** 追加一批行（调用方必须持有 {@link WriteQueue#LOCK}）。 */
        void enqueueAppend(byte[] payload, long now, boolean urgent) {
            append.write(payload, 0, payload.length);
            appended += payload.length;
            retried = false;
            if (urgent) {
                when.touchNow(now);
            } else {
                when.touch(now);
            }
        }

        /** 提交一份全量快照（调用方必须持有 {@link WriteQueue#LOCK}）。 */
        void submitSnapshot(Snapshot snapshot, long now, boolean urgent) {
            drain();
            appended = 0L;
            compact = snapshot;
            retried = false;
            // 快照本身就是全量，写出去之后基线自然重建（大小在写成功时更新）；
            // 这里先清标记，避免 flushDeferred 每个看家节拍都再提交一份同样的快照
            rebuild = false;
            baselineStuck = false;
            if (urgent) {
                when.touchNow(now);
            } else {
                when.touch(now);
            }
        }

        boolean isPending() {
            return when.isPending();
        }

        /** 最近的待写截止时刻；没排期时返回 {@link WriteSchedule#NONE}。 */
        long pendingDeadline() {
            return when.isPending() ? when.deadline() : WriteSchedule.NONE;
        }

        /**
         * 这个槽是不是"追加已被判不能写、正在等调用方交整份重写"（调用方必须持有 {@link WriteQueue#LOCK}）。
         *
         * <p>{@code baselineStuck} 置位后调用方会很快通过 {@link WriteQueue#compact} 交快照（那里会清掉标记）；
         * 在这之前对它再调 {@code touchNow} 只会让写线程立刻取走、立刻退回，形成热循环。
         */
        boolean waitingForRewrite() {
            return baselineStuck && compact == null && !compacting;
        }

        /** 累积器里还有字节，或槽里压着一份失败过的全量。 */
        boolean hasPendingBytes() {
            return append.size() > 0 || compact != null;
        }

        /** 有内容在排队 / 正在写（记基线或停服冲洗时用）。 */
        boolean isBusy() {
            return compact != null || compacting || append.size() > 0;
        }

        boolean hasSnapshot() {
            return compact != null;
        }

        int appendBytes() {
            return append.size();
        }

        /** 这个槽是不是已经有一份全量在排队 / 正在写了。 */
        boolean compactQueued() {
            return compact != null || compacting;
        }

        /** 现在该压缩了吗：增量超过 {@link WriteQueue#MIN_COMPACT_BYTES}，或者超过上次全量的规模。 */
        boolean shouldCompact() {
            if (compacting || compact != null) {
                // 已经有一份全量在写 / 在等着写了：再拍一份只是重复劳动
                return false;
            }
            if (appended <= 0L) {
                return false;
            }
            long limit = Math.max(MIN_COMPACT_BYTES, compactBytes);
            return appended > limit;
        }

        /** 读盘成功后清掉重建标记。 */
        void clearRebuild() {
            rebuild = false;
            baselineStuck = false;
        }

        /** 取走累积器里的字节并换一个新的（调用方必须持有 {@link WriteQueue#LOCK}）。 */
        byte[] drain() {
            byte[] bytes = append.toByteArray();
            if (bytes.length > 0) {
                append = new ByteArrayOutputStream();
            }
            return bytes;
        }

        /**
         * 把字节放回累积器**前面**（调用方必须持有 {@link WriteQueue#LOCK}）。
         *
         * <p>必须放前面：写失败的是"较早那批"，而失败期间主线程可能又追加了新字节，顺序不能反。
         */
        void prepend(byte[] bytes) {
            if (bytes == null || bytes.length == 0) {
                return;
            }
            byte[] now = append.toByteArray();
            ByteArrayOutputStream merged = new ByteArrayOutputStream(bytes.length + now.length);
            merged.write(bytes, 0, bytes.length);
            merged.write(now, 0, now.length);
            append = merged;
        }

        /** 排一次重试（调用方必须持有 {@link WriteQueue#LOCK}）。 */
        void retryIn(long now) {
            when.retry(now, RETRY_MS);
        }

        /**
         * 取走这个槽的任务（调用方必须持有 {@link WriteQueue#LOCK}）。
         *
         * <p>压缩优先。**累积器里此刻的字节一定是"快照提交之后"的新增**（{@link WriteQueue#compact}
         * 已把提交前的清掉了），所以它们要跟着压缩一起写出去，不能丢——{@code write} 会把它们拼在
         * 快照后面。
         */
        Task take() {
            long appendedAtTake = appended;
            byte[] lines = drain();
            Snapshot snapshot = compact;
            compact = null;
            when.take();
            if (snapshot != null) {
                compacting = true;
                return new Task(kind, true, snapshot, lines, appendedAtTake,
                    ServerSessionEpoch.current());
            }
            if (lines.length == 0) {
                // 没有内容可写（只可能发生在"提交了空数组"这种调用上）：丢掉这次调度
                return null;
            }
            return new Task(kind, false, null, lines, appendedAtTake, ServerSessionEpoch.current());
        }
    }

    /** 正在写的份数（0/1）：{@link #flushAndWait(long)} 要等它归零。 */
    private static int inFlight;
    private static Thread worker;
    /**
     * 正在提交改名（压缩写临时文件 → 原子替换）的任务数。
     *
     * <p>提交改名是磁盘 IO，按决策 DN 不放在 {@link #LOCK} 里；但代次判定与改名之间仍不能
     * 让 {@link #resetEpoch()} 插进来，所以改用这个计数：提交期间 {@code resetEpoch} 在锁上等它
     * 归零，等的时候不持锁做 IO。
     */
    private static int commitInFlight;

    /**
     * 单测注入的追加写入口子（传 {@code null} 恢复真实写盘）：只用于确定地停在
     * {@code checkEpoch} 之后、{@code Ndjson.append} 之前，覆盖"代次判定与写入之间的窗口"。
     */
    interface AppendHook {
        void beforeAppend(Kind kind, byte[] lines) throws IOException;
    }

    private static volatile AppendHook appendHook;

    static void setAppendHookForTest(AppendHook hook) {
        appendHook = hook;
    }

    /**
     * 写线程创建口子（单测注入）：默认照旧 `new Thread(body, "explainstone-writer")`。
     *
     * <p>为什么只注入"创建"不注入"循环"：{@link #loop()} 会阻塞在 {@code LOCK.wait} 上，测试没法
     * 同步地一步一步驱动它；单测要的是"线程中断退出 → 引用清掉 → 下一次提交能重新拉起"这条路径，
     * 把测试自己的包装体塞进线程就行，真实线程行为一个字不变。
     */
    interface WorkerSpawn {
        /** 返回尚未启动的线程；{@link WriteQueue} 负责设 daemon 并 start。 */
        Thread create(Runnable body, String name);
    }

    private static volatile WorkerSpawn workerSpawn;

    /** 单测注入写线程创建口子（传 `null` 恢复真实线程）。 */
    static void setWorkerSpawnForTest(WorkerSpawn spawn) {
        workerSpawn = spawn;
    }

    private WriteQueue() {
    }

    /** 当前文件（NDJSON）。读、写两侧都从这里取。 */
    public static File file(Kind kind) {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), kind.fileName);
    }

    /** 迁移前的整份 JSON（4.2.6 及以前）。只在 {@code *.ndjson} 不存在时读一次。 */
    public static File legacyFile(Kind kind) {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), kind.legacyName);
    }

    /**
     * 迁移的 ndjson **写成功之后**删掉旧格式文件。
     *
     * <p>只记一个标记：真正删除发生在该文件槽的整份压缩成功之后（见槽的 {@code legacyDrop} 标记）。
     * 压缩失败、放弃重试时标记继续留着——旧文件是最后一份完整数据，不能先删。
     */
    public static void dropLegacyWhenWritten(Kind kind) {
        if (kind == null) {
            return;
        }
        synchronized (LOCK) {
            SLOTS[kind.ordinal()].legacyDrop = true;
        }
    }

    /**
     * ndjson 已经是权威来源：旧格式文件（如果有）**立刻**删掉。
     *
     * <p>用于"上一次迁移已经写完、但进程在删文件之前退出了"这种残留。调用方必须已经成功读出
     * ndjson（{@code ok=true}），否则删掉旧文件等于把最后一份完整数据也扔掉。
     */
    public static void dropLegacyNow(Kind kind) {
        if (kind == null) {
            return;
        }
        int slot = kind.ordinal();
        synchronized (LOCK) {
            SLOTS[slot].legacyDrop = false;
        }
        // 以下 stat / 删除都是磁盘 IO：按决策 DN 放在类锁外
        File legacy = legacyFile(kind);
        long legacyBytes = Ndjson.sizeOf(legacy);
        if (legacyBytes <= 0L) {
            // 旧文件不存在或本身就是空的：删了不丢任何东西
            deleteLegacy(kind, "superseded");
            return;
        }
        if (Ndjson.sizeOf(file(kind)) <= 0L) {
            // **ndjson 是空的、旧文件却有内容**：这不是"已被取代"，更像 ndjson 被截断了。
            // 这时候旧文件可能是唯一一份完整数据，留着；下次启动若 ndjson 正常了再删
            Log.warn("legacy kept file=" + kind.legacyName + " bytes=" + legacyBytes
                + " why=ndjson-empty");
            return;
        }
        deleteLegacy(kind, "superseded");
    }

    /** 删旧格式文件。只在调用线程上做磁盘 IO，不要求持有 {@link #LOCK}。 */
    private static void deleteLegacy(Kind kind, String why) {
        File legacy = legacyFile(kind);
        if (!legacy.isFile()) {
            return;
        }
        long bytes = legacy.length();
        if (legacy.delete()) {
            // 字段名一律 ASCII（附录 C.34）：中文 Windows 的控制台是 GBK，中文 grep 不到
            Log.info("legacy removed file=" + kind.legacyName + " bytes=" + bytes
                + " why=" + why);
        } else {
            // 删不掉（被占用 / 只读）不算错：迁移已经完成，下次启动会再试一次
            Log.warn("legacy remove failed file=" + kind.legacyName + " why=" + why);
        }
    }

    /**
     * 追加若干行（{@code lines} 必须以 {@code \n} 结尾，空数组直接忽略）。
     *
     * @param urgent {@code true} = 不等静默，下一拍就写（玩家显式动作）；仍然异步
     */
    public static void append(Kind kind, byte[] lines, boolean urgent) {
        if (kind == null || lines == null || lines.length == 0) {
            return;
        }
        // 行没有以换行结尾时补一个：两行拼在一起会变成一条坏行，而且是"一条坏、一条丢"。
        // 调用方（三个 Index）都按行拼好了，这里是最后一道防线。
        byte[] payload = lines;
        if (lines[lines.length - 1] != '\n') {
            payload = new byte[lines.length + 1];
            System.arraycopy(lines, 0, payload, 0, lines.length);
            payload[lines.length] = '\n';
        }
        int slot = kind.ordinal();
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            SLOTS[slot].enqueueAppend(payload, now, urgent);
            startWorker();
            LOCK.notifyAll();
        }
    }

    /**
     * 提交一份**全量**内容，实际写入走压缩（重写整个文件）。
     *
     * <p>覆盖同一文件上一份没写的全量：新快照来自"当前内存状态"，一定比旧的完整。
     *
     * <p><b>提交时清掉累积器</b>：快照是调用方**刚刚照着内存拍的**，累积器里那些还没写出的行
     * 一定已经被它包含。留着它们会在压缩写完之后再写一遍——`index` / `deleted` 是幂等的，但
     * `history` 的 `ev` 会重复计数，时间线凭空多一条。所以这里连同 {@link Slot#appended} 一起清掉。
     *
     * <p><b>契约</b>：调用方必须"先拍快照、紧接着调这个方法"，中间不提交别的变更（现有三个
     * {@code compactXxx} 都在同一线程顺序做这两件事）。之后到来的追加不受影响：它们留在累积器里，
     * 由 {@link Slot#take} 取走、拼在快照后面写出去（见 {@code write}）。
     */
    public static void compact(Kind kind, Snapshot snapshot, boolean urgent) {
        if (kind == null || snapshot == null) {
            return;
        }
        int slot = kind.ordinal();
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            SLOTS[slot].submitSnapshot(snapshot, now, urgent);
            startWorker();
            LOCK.notifyAll();
        }
    }



    /**
     * 现在该压缩了吗：增量超过 {@link #MIN_COMPACT_BYTES}，或者超过上次全量的规模。
     *
     * <p>"超过上次全量"这条保证文件最多长到两倍：再多就直接重写一遍，把历史记录全扔掉。
     */
    public static boolean shouldCompact(Kind kind) {
        synchronized (LOCK) {
            return SLOTS[kind.ordinal()].shouldCompact();
        }
    }

    /**
     * 记下"盘上现在有多少字节"作为追加的基线：读盘成功后由调用方调一次。
     *
     * <p>文件不存在记 0（全新安装：第一次追加本来就该从空文件开始建）。顺带清掉重建标记——
     * 刚读过一份完整文件，之前的"基线丢了"已经过去了。
     */
    public static void noteBaseline(Kind kind) {
        if (kind == null) {
            return;
        }
        Slot slot = SLOTS[kind.ordinal()];
        synchronized (LOCK) {
            slot.clearRebuild();
            if (slot.isBusy()) {
                // 这一份正有内容在排队：现在读到的大小**不是**写完之后的大小（压缩会把它改小、
                // 追加会把它改大）。让写线程在写成功那一刻记——它记的才是准的。
                // 这里硬记一个偏大的值会让"基线丢了"永远为真，于是每次写都退回去重写全量
                return;
            }
        }
        // stat 在锁外做（决策 DN：锁内只做内存操作）；记回去之前复核一次，排队状态变了就不记
        long size = Ndjson.sizeOf(file(kind));
        synchronized (LOCK) {
            if (slot.isBusy()) {
                return;
            }
            slot.base = size;
        }
    }

    /**
     * 这个槽是不是已经有一份全量在排队 / 正在写了。
     *
     * <p>给"基线丢了"的看门狗用：那份快照写完就把基线立回去了，看门狗在它落地之前
     * 每个看家节拍再拍一份只是白白拷贝一遍全表。
     */
    public static boolean compactQueued(Kind kind) {
        if (kind == null) {
            return false;
        }
        synchronized (LOCK) {
            return SLOTS[kind.ordinal()].compactQueued();
        }
    }

    /**
     * 这个文件的基线丢了吗：比已知基线**小**就是被删 / 被截断了。
     *
     * <p>给 {@code CatalogStore.flushDeferred} 当看门狗用（每个看家节拍一次、每个文件一次 stat）：
     * 覆盖"没人写、只是文件被删"的情形——那种情形下没有 {@link #append}，写线程那条路根本
     * 不会被走到。文件比基线大不算（管理员手工补过行，下次写成功时基线会自动校正）。
     */
    public static boolean baselineLost(Kind kind) {
        if (kind == null) {
            return false;
        }
        long base;
        synchronized (LOCK) {
            base = SLOTS[kind.ordinal()].base;
        }
        if (base <= 0L) {
            // 没有基线：没读过盘，或者文件本来就是空的——没有任何"少了"可比
            return false;
        }
        return Ndjson.sizeOf(file(kind)) < base;
    }

    /**
     * 写线程发现了基线丢失、已经把那次追加退回：调用方**必须**拍一份全量重写。
     *
     * <p>与 {@link #baselineLost} 的区别：那条是定时检查，这条是"写之前那一刻"的检查结果——
     * 后者覆盖"检查之后、写之前"这几百毫秒里文件被删的窗口，那一小段时间里追加会写出一份
     * 只有碎片的文件。压缩提交时清掉这个标记。
     */
    public static boolean rebuildNeeded(Kind kind) {
        if (kind == null) {
            return false;
        }
        synchronized (LOCK) {
            return SLOTS[kind.ordinal()].rebuild;
        }
    }

    /**
     * 换世界 / 停服等不到落盘时的隔离：**推进统一会话代次并清空三槽、基线与待写任务**。
     *
     * <p>调用方（{@code CatalogStore.reset()}）已经先试过 {@link #flushAndWait(long)}；只有等不到 /
     * 已超时的时候，旧世界残留的追加 / 全量任务才会继续待着。推进代次后：
     * <ul>
     *   <li>槽里还没被取走的任务全部清掉（它们写的是旧世界的内容）；</li>
     *   <li>已经在写线程上、还没落到盘的任务，在真正写盘前 / 编码结束提交前发现代次不符就放弃
     *       （临时文件清掉），完成后也不回写基线或任何标志；</li>
     *   <li>槽的基线（{@code base}）清零：新世界第一次 {@code noteBaseline} 之前不会用旧世界的大小去判
     *       "文件被截断"。</li>
     * </ul>
     *
     * <p>只清队列与基线，**不删盘上文件**：重建与压缩仍由新世界自己的看门狗 / 提交决定。
     */
    public static void resetEpoch() {
        boolean interrupted = false;
        synchronized (LOCK) {
            // 正在提交改名的压缩任务：等它完成再推进代次（提交是磁盘 IO，不在锁里做；
            // 等的时候锁会释放，写完由写线程 notifyAll）。与旧实现持锁执行提交的可达顺序一致。
            // 给等待加时限并支持中断退出（AUD-S2-4）：盘卡死时 commitInFlight 可能长期不归零，
            // 无限 wait 会把 resetEpoch 的主线程永久挂住；超时/中断后照样推进代次，旧任务随之作废。
            long deadline = System.currentTimeMillis() + RESET_WAIT_MS;
            while (commitInFlight > 0) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0L) {
                    Log.warn("write reset wait timeout commits=" + commitInFlight);
                    break;
                }
                try {
                    LOCK.wait(remaining);
                } catch (InterruptedException e) {
                    interrupted = true;
                    break;
                }
            }
            // 统一会话代次（决策 DN）：在清槽前推进，flush 超时后仍在写线程上的旧任务随之作废
            ServerSessionEpoch.advance();
            for (int i = 0; i < SLOTS.length; i++) {
                SLOTS[i].reset();
            }
            LOCK.notifyAll();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** 这个任务还属于当前世界吗（调用方须持有 {@link #LOCK}；代次读取无锁）。 */
    private static boolean isCurrent(int taskEpoch) {
        return ServerSessionEpoch.isCurrent(taskEpoch);
    }

    /** 写线程上确认任务代次仍是当前世界；不是就抛 {@link Abandoned} 终止写盘（不删原文件）。 */
    private static void checkEpoch(int taskEpoch) {
        synchronized (LOCK) {
            if (!isCurrent(taskEpoch)) {
                throw new Abandoned();
            }
        }
    }

    /**
     * 把攒着的全部写掉，并等它们落盘（**只在停服/换存档时调**）。
     *
     * <p>为什么必须等：写盘搬进后台之后，"内存已经改了"不再等于"盘上已经有了"。停服这一下要是
     * 不等，最后 1–2 秒的变更（正好是"管理员拷完歌就 stop"最常见的那一段）会丢——文件还在
     * {@code music/}，下次启动会重扫，但版本号会回退，客户端那份列表也会跟着回退。
     *
     * <p><b>"放弃自动重试"也纳入判据</b>：连续失败两次之后，追加的字节留在累积器里、
     * 压缩的那份全量留在槽里，但 {@link WriteSchedule} 已经不 pending——只看 pending 的话
     * 这里会立刻返回，把最后一批变更静默留在内存里带进关服。现在这种"有字节没写出去"的槽
     * 每个**再试一次**；第二次仍失败才记 {@code write flush gave up}（盘坏透时不许在这里热循环：
     * 每 tick 撞一次坏盘，代价比丢最后一批变更更大）。
     *
     * <p>调用方持有自己的锁也没关系：写线程不回调 {@code CatalogStore}（快照是纯数据）。
     */
    public static void flushAndWait(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        // 每槽只额外来一次：forced = 已经为"没写出去的字节"排过一次期；gaveUp = 排过还是失败
        boolean[] forced = new boolean[SLOTS.length];
        boolean[] gaveUp = new boolean[SLOTS.length];
        synchronized (LOCK) {
            startWorker();
            while (true) {
                // 每一轮都把"攒着"改成"现在就写"：包括刚刚因为失败被排到 5 秒后的那一份——
                // 关服不等它，但也不该为了它多等 5 秒（重试一次还是失败就会放弃，见 loop）
                long now = System.currentTimeMillis();
                for (int i = 0; i < SLOTS.length; i++) {
                    Slot slot = SLOTS[i];
                    if (slot.waitingForRewrite()) {
                        // 这个槽已判"追加不能写、必须整份重写"：flush 再把它拉回现在只会把退回来的
                        // 追加反复重试（热循环刷日志到超时）。交快照是调用方的事，这里不等它。
                        continue;
                    }
                    if (slot.isPending()) {
                        slot.writeNow(now);
                        continue;
                    }
                    if (slot.hasPendingBytes()) {
                        if (!forced[i]) {
                            forced[i] = true;
                            slot.writeNow(now);
                        } else {
                            gaveUp[i] = true;
                            Log.error("write flush gave up file=" + slot.kind.fileName
                                + " bytes=" + slot.appendBytes()
                                + (slot.hasSnapshot() ? " snapshot=kept" : ""));
                        }
                    }
                }
                if (inFlight == 0 && !anyPending(true) && !hasUnwritten(gaveUp, true)) {
                    return;
                }
                LOCK.notifyAll();
                long left = deadline - now;
                if (left <= 0L) {
                    Log.warn("write flush timeout in-flight=" + inFlight
                        + " pending=" + pendingKinds());
                    return;
                }
                try {
                    LOCK.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** 还在等写吗（排障用）。 */
    public static boolean isIdle() {
        synchronized (LOCK) {
            return inFlight == 0 && !anyPending() && !hasUnwritten(null);
        }
    }

    /**
     * 还有没写出去的字节吗：累积器非空，或者槽里还压着一份失败过的全量。排障与单测用
     * （{@link #isIdle()} 与 {@link #flushAndWait(long)} 共用同一个判据）。
     */
    public static boolean hasUnwrittenBytes() {
        synchronized (LOCK) {
            return hasUnwritten(null);
        }
    }

    /**
     * "有东西没写出去"：累积器里还有字节，或槽里压着一份压缩失败的全量。
     *
     * <p>{@code gaveUp} 为 {@code null} 表示不排除任何槽；{@code skipRewrite} 为真时跳过
     * {@link Slot#waitingForRewrite()} 的槽（停服冲洗不等"必须整份重写"的槽）。调用方必须持有
     * {@link #LOCK}。
     */
    private static boolean hasUnwritten(boolean[] gaveUp) {
        return hasUnwritten(gaveUp, false);
    }

    private static boolean hasUnwritten(boolean[] gaveUp, boolean skipRewrite) {
        for (int i = 0; i < SLOTS.length; i++) {
            Slot slot = SLOTS[i];
            if (gaveUp != null && gaveUp[i]) {
                continue;
            }
            if (skipRewrite && slot.waitingForRewrite()) {
                continue;
            }
            if (slot.hasPendingBytes()) {
                return true;
            }
        }
        return false;
    }

    /** 一个待写任务：压缩（全量）或追加（增量）。 */
    private static final class Task {
        final Kind kind;
        final boolean compact;
        final Snapshot snapshot;
        final byte[] lines;
        /** 取走任务那一刻 {@link Slot#appended} 的值：写成功后减掉它，压缩期间新提交的增量才不会被误清零。 */
        final long appendedAtTake;
        /** 取走任务那一刻的会话代次；与 {@link ServerSessionEpoch#current()} 对不上就放弃（见 {@link #resetEpoch()}）。 */
        final int epoch;
        /** 追加路径发现基线丢失时读到的盘上大小（写线程填，只给 {@code loop} 打日志用）。 */
        long observedSize;

        Task(Kind kind, boolean compact, Snapshot snapshot, byte[] lines, long appendedAtTake,
             int epoch) {
            this.kind = kind;
            this.compact = compact;
            this.snapshot = snapshot;
            this.lines = lines;
            this.appendedAtTake = appendedAtTake;
            this.epoch = epoch;
        }
    }

    /** 快照编码把内容写坏了（内容问题，不是 IO 失败）：从流式写回调里抛给 {@link #write(Task)} 分辨。 */
    private static final class EncodeFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        EncodeFailure(Throwable cause) {
            super(cause);
        }
    }

    /** 写线程发现任务已经属于上一个世界（{@link #resetEpoch()}）：终止本次写出并静默丢掉。 */
    private static final class Abandoned extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Abandoned() {
            super("write queue epoch changed");
        }
    }

    // ------------------------------------------------------------------ 后台

    /** 调用方必须持有 {@link #LOCK}。 */
    private static boolean anyPending() {
        return anyPending(false);
    }

    /**
     * 调用方必须持有 {@link #LOCK}。{@code skipRewrite} 为真时忽略等整份重写的槽
     * （它们的重试由 5 秒后那一次兜底，停服冲洗不追着它转）。
     */
    private static boolean anyPending(boolean skipRewrite) {
        for (int i = 0; i < SLOTS.length; i++) {
            Slot slot = SLOTS[i];
            if (skipRewrite && slot.waitingForRewrite()) {
                continue;
            }
            if (slot.isPending()) {
                return true;
            }
        }
        return false;
    }

    /** 调用方必须持有 {@link #LOCK}。 */
    private static String pendingKinds() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < SLOTS.length; i++) {
            Slot slot = SLOTS[i];
            if (slot.isPending()) {
                if (builder.length() > 0) {
                    builder.append(',');
                }
                builder.append(slot.kind.fileName);
            }
        }
        return builder.length() == 0 ? "none" : builder.toString();
    }

    /** 调用方必须持有 {@link #LOCK}。 */
    private static void startWorker() {
        // 光看"引用非空"不够——线程被中断退出后引用还在，于是这里永远不再拉起新的，
        // 整条落盘链静默停摆（flushAndWait 只能等超时）。两道保险：退出时清引用 + 这里判存活
        if (worker != null && worker.isAlive()) {
            return;
        }
        Runnable body = new Runnable() {
            @Override
            public void run() {
                try {
                    loop();
                } finally {
                    synchronized (LOCK) {
                        worker = null;
                        LOCK.notifyAll();
                    }
                }
            }
        };
        WorkerSpawn spawn = workerSpawn;
        worker = spawn != null ? spawn.create(body, "explainstone-writer")
            : new Thread(body, "explainstone-writer");
        // daemon：客户端退出时不必等它；停服路径另有 flushAndWait
        worker.setDaemon(true);
        worker.start();
    }

    private static void loop() {
        while (true) {
            Task task = null;
            synchronized (LOCK) {
                while (task == null) {
                    long now = System.currentTimeMillis();
                    long best = WriteSchedule.NONE;
                    Slot bestSlot = null;
                    for (int i = 0; i < SLOTS.length; i++) {
                        Slot slot = SLOTS[i];
                        long at = slot.pendingDeadline();
                        if (at < best) {
                            best = at;
                            bestSlot = slot;
                        }
                    }
                    if (bestSlot == null) {
                        if (!pause(0L)) {
                            return;
                        }
                        continue;
                    }
                    long wait = best - now;
                    if (wait > 0L && !pause(wait)) {
                        return;
                    }
                    if (wait > 0L) {
                        // 被提前叫醒（有新内容 / 变成紧急）：重新算最近的截止时刻
                        continue;
                    }
                    task = bestSlot.take();
                    if (task == null) {
                        continue;
                    }
                    inFlight++;
                }
            }
            long written;
            try {
                written = write(task);
            } catch (Throwable t) {
                // **线程绝不能死**：`worker` 非空就不再重启，一次意外异常（安全策略、OOM 边缘的
                // RuntimeException）之后整条落盘链会永久停摆，而且没有人会再写。当成一次 IO 失败处理。
                Log.error("write crashed file=" + task.kind.fileName, t);
                written = -1L;
            }
            // 失败的重排也要在锁里做（重置"已重试"标记由 append/compact 负责）
            // 删除旧格式文件是磁盘 IO：先把要删的槽记下来、继续占着 inFlight，锁外删完再放行 flushAndWait
            Kind dropLegacyKind = null;
            synchronized (LOCK) {
                inFlight--;
                Slot slot = SLOTS[task.kind.ordinal()];
                String name = task.kind.fileName;
                if (!ServerSessionEpoch.isCurrent(task.epoch)) {
                    // 换世界了：这份任务属于上一个世界，不写盘（或写盘前被拦下）、不动任何状态
                    LOCK.notifyAll();
                    continue;
                }
                if (task.compact) {
                    // 这一份全量已经落地（或彻底放弃）：解除在途标记，让下一轮重新判断要不要再压
                    slot.compacting = false;
                }
                if (written == ABANDONED) {
                    // 写线程在真正落盘前发现代次变了：什么都不能应用（不重试、不回写增量）
                    LOCK.notifyAll();
                    continue;
                }
                // 新的压缩快照是在本任务取走之后提交的（take 已清过 compact）：它拍的是当前内存状态，
                // 已经包含这批追加行。失败后若仍把这批行放回累积器，take 会把"快照 + 累积器"拼着写出，
                // history 的 ev 就会重复计数（G9-S8）。所以只要槽里已有快照，就丢弃这次重放。
                boolean coveredBySnapshot = slot.hasSnapshot();
                if (written == REBUILD_NEEDED) {
                    if (coveredBySnapshot) {
                        Log.debug("write stale dropped (baseline) file=" + name);
                        LOCK.notifyAll();
                        continue;
                    }
                    // 文件比已知基线小：**这一批绝不能写出去**（写出去就是"只有后几行"的碎文件，
                    // 重启读得出来却少一大半条目）。字节放回累积器，报给调用方拍全量。
                    // 不置 retried：这不是写失败，盘是好的，只是那份文件不是我们的了
                    slot.prepend(task.lines);
                    if (!slot.rebuild) {
                        slot.rebuild = true;
                        Log.warn("write baseline lost file=" + name
                            + " expected=" + slot.base
                            + " actual=" + task.observedSize
                            + " -> full rewrite requested");
                    }
                    slot.baselineStuck = true;
                    // 兜底排一次：调用方的看门狗（每个看家节拍）万一看不到这个标记，
                    // 5 秒后自己再撞一次也不会写坏任何东西（仍然是退回来）
                    slot.retryIn(System.currentTimeMillis());
                } else if (written < 0L) {
                    if (coveredBySnapshot) {
                        // 这一份是旧快照或已被新快照覆盖的追加：不重放、不重试，等新快照落地
                        Log.debug("write stale dropped file=" + name + " why=snapshot-covers");
                        LOCK.notifyAll();
                        continue;
                    }
                    // 未被新快照覆盖的失败都要把字节放回队首：压缩失败时那是"被它清掉的增量"，
                    // 追加失败时那是"还没写出去的那批"——不放回去，这批变更就只存在于内存里
                    slot.prepend(task.lines);
                    if (written == ENCODE_FAILED && slot.retried) {
                        // 编码失败重试过两次：丢掉这一份，**不放回槽里**（放回去等于每次提交都再撞
                        // 一次同一份坏内容）。但**必须让上层知道盘上已经缺了这批**：置 rebuild，
                        // 下一次看门狗会用当前内存状态整份重编一遍。不置的话索引会永久缺这些条目，
                        // 而上层以为"版本已经持久化了"（{@code persistedVersion} 早就推过去了）。
                        slot.rebuild = true;
                        Log.error("write dropped (encode) file=" + name);
                    } else if (!slot.retried) {
                        if (task.compact) {
                            slot.compact = task.snapshot;
                        }
                        slot.retried = true;
                        slot.retryIn(System.currentTimeMillis());
                        Log.warn("write retry in " + RETRY_MS + "ms file=" + name);
                    } else {
                        // 重试也失败：放弃**自动**重试，但东西不能丢——追加的字节留在累积器里，
                        // 压缩的那份全量**放回槽里**。两者都还在"没写出去"的状态：
                        // 下一次提交会连它一起写，关服时 flushAndWait 会再试一次
                        if (task.compact) {
                            slot.compact = task.snapshot;
                        }
                        Log.error("write dropped file=" + name
                            + " pending=" + (task.compact ? "snapshot" : "append")
                            + " bytes=" + task.lines.length);
                    }
                } else {
                    slot.retried = false;
                    slot.baselineStuck = false;
                    if (task.compact) {
                        slot.compactBytes = written;
                        // 只减掉"取走那一刻"的统计：压缩期间新提交的增量要留着，那才是下一次压缩的判据
                        slot.appended = Math.max(0L, slot.appended - task.appendedAtTake);
                        if (slot.legacyDrop) {
                            // 整份已经落盘：旧格式文件从这一刻起才是真的多余。删除是磁盘 IO，
                            // 放到锁外；inFlight 先保持占用，让 flushAndWait 等到旧文件真的删完
                            slot.legacyDrop = false;
                            dropLegacyKind = task.kind;
                            inFlight++;
                        }
                    }
                }
                LOCK.notifyAll();
            }
            if (dropLegacyKind != null) {
                try {
                    deleteLegacy(dropLegacyKind, "migrated");
                } finally {
                    synchronized (LOCK) {
                        inFlight--;
                        LOCK.notifyAll();
                    }
                }
            }
        }
    }

    /** 在锁里等；被中断返回 false（线程该结束了）。{@code millis == 0} = 一直等到有人叫。 */
    private static boolean pause(long millis) {
        try {
            if (millis > 0L) {
                LOCK.wait(millis);
            } else {
                LOCK.wait();
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 把一次已经落盘的追加回滚到写前状态：原来不存在的文件删掉；原来存在就截回写前大小。
     * 失败只记一行，不回滚也不改基线。磁盘 IO，调用方不得持有 {@link #LOCK}。
     */
    /** 追加写抛 IOException 后把半行截回写前状态（AUD-S2-1）；失败只记一行，不改基线。 */
    private static void rollbackPartialAppend(File target, boolean existedBefore, long sizeBefore) {
        try {
            if (!target.isFile()) {
                // 压根没写出文件（目标被目录占住 / 不存在等）：不能删掉盘上的占位目录
                return;
            }
            if (!existedBefore) {
                if (!target.delete()) {
                    Ndjson.truncate(target, 0L);
                }
            } else {
                Ndjson.truncate(target, sizeBefore);
            }
        } catch (IOException e) {
            Log.error("write partial rollback failed file=" + target.getName(), e);
        }
    }

    private static void rollbackAppend(File target, boolean existedBefore, long sizeBefore) {
        try {
            if (!existedBefore) {
                if (target.exists() && !target.delete()) {
                    Ndjson.truncate(target, 0L);
                }
            } else {
                Ndjson.truncate(target, sizeBefore);
            }
            Log.warn("write rollback file=" + target.getName() + " bytes=" + sizeBefore
                + " why=epoch-changed");
        } catch (IOException e) {
            Log.error("write rollback failed file=" + target.getName(), e);
        }
    }

    /**
     * 真正写一个文件。
     *
     * @return 写入的字节数；{@code -1} = IO 失败（值得重排）；{@link #ENCODE_FAILED} =
     *         编码就把自己炸了（内容问题，重试同一份没意义，只把增量放回去）;
     *         {@link #REBUILD_NEEDED} = 文件比已知基线小（被删 / 被截断），这一批追加不能写
     */
    private static long write(Task task) {
        synchronized (LOCK) {
            if (!isCurrent(task.epoch)) {
                return ABANDONED;
            }
        }
        File target = file(task.kind);
        Slot slot = SLOTS[task.kind.ordinal()];
        long startedAt = System.currentTimeMillis();
        long written;
        if (task.compact) {
            // **边编码边写临时文件**：先把快照整份 encode 成 byte[]、再拼追加行，压缩历史这种大快照
            // 时堆里会同时压着 2–3 倍；这里只保留流式输出与那一行追加。
            try {
                final File tmp = Ndjson.writeTemp(target, new Ndjson.Writer() {
                    @Override
                    public void writeTo(OutputStream out) throws IOException {
                        checkEpoch(task.epoch);
                        try {
                            task.snapshot.encodeTo(out);
                        } catch (EncodeFailure e) {
                            throw e;
                        } catch (IOException e) {
                            // 编码过程中的 IO 失败（盘满等）要与内容问题分开：重试可能成功，增量行也不该丢
                            throw e;
                        } catch (RuntimeException e) {
                            throw new EncodeFailure(e);
                        } catch (Throwable t) {
                            throw new EncodeFailure(t);
                        }
                        if (task.lines.length > 0) {
                            out.write(task.lines);
                        }
                    }
                });
                // 代次判定在锁内、提交改名（磁盘 IO）在锁外：提交期间 commitInFlight > 0，
                // resetEpoch 会等它归零再推进代次（见 resetEpoch），换世界仍不会落在提交中间
                boolean commitAllowed;
                synchronized (LOCK) {
                    commitAllowed = isCurrent(task.epoch);
                    if (commitAllowed) {
                        commitInFlight++;
                    }
                }
                if (!commitAllowed) {
                    tmp.delete();
                    return ABANDONED;
                }
                long committed = -1L;
                try {
                    committed = Ndjson.commitTemp(tmp, target);
                } finally {
                    final long finalized = committed;
                    synchronized (LOCK) {
                        commitInFlight--;
                        if (finalized >= 0L && isCurrent(task.epoch)) {
                            slot.base = finalized;
                        }
                        LOCK.notifyAll();
                    }
                }
                written = committed;
            } catch (Abandoned e) {
                // 编码期间换了世界：临时文件已经删掉，旧快照绝不能覆盖新存档
                return ABANDONED;
            } catch (EncodeFailure e) {
                // 编码失败是内容本身的问题，重试一万次也是同一份坏数据。但**增量行是好的**：
                // 返回失败走失败路径，`prepend` 会把它们放回累积器，下一次照样能写出去。
                // （返回 0 会被当成成功：那批增量就跟着清掉的统计一起没了。）
                Log.error("write encode failed file=" + task.kind.fileName, e.getCause());
                return ENCODE_FAILED;
            } catch (IOException e) {
                Log.error("write failed file=" + task.kind.fileName, e);
                return -1L;
            }
        } else {
            // **写之前先比大小**：比已知基线小，说明盘上这份已经不是我们写的那份
            // （被删、被截断、被别的进程整个换掉）。此刻追加出去就是一份"只有后几行"的碎文件，
            // 重启读得出来却少一大半条目——那比"没写"糟得多，所以宁可退回去
            long size = Ndjson.sizeOf(target);
            long base;
            synchronized (LOCK) {
                if (!isCurrent(task.epoch)) {
                    return ABANDONED;
                }
                base = slot.base;
            }
            if (base > 0L && size < base) {
                // 说明只在 loop() 首次置 rebuild 时打一行 warn；重试再走到这里不再重复刷日志
                task.observedSize = size;
                return REBUILD_NEEDED;
            }
            boolean existedBefore = false;
            long beforeAppend = 0L;
            try {
                checkEpoch(task.epoch);
                AppendHook hook = appendHook;
                if (hook != null) {
                    hook.beforeAppend(task.kind, task.lines);
                }
                // 记下写前盘面：若写入期间换了世界，要按这个状态回滚（G9-S4）
                existedBefore = target.isFile();
                beforeAppend = Ndjson.sizeOf(target);
                Ndjson.append(target, task.lines);
            } catch (Abandoned e) {
                return ABANDONED;
            } catch (IOException e) {
                Log.error("write failed file=" + task.kind.fileName
                    + " bytes=" + task.lines.length, e);
                // 半行回滚（AUD-S2-1）：Files.write 可能写了一部分再抛 IOException。不截回写前大小
                // 的话，5 秒后重试时 Ndjson.append 见末尾不是换行会先补 '\n'，把残行固化成文件
                // 中部的坏行——下次启动 CatalogIndex.load 判 corrupt，触发 INDEX_MISSING 禁写。
                rollbackPartialAppend(target, existedBefore, beforeAppend);
                return -1L;
            }
            written = task.lines.length;
            boolean rollback = false;
            synchronized (LOCK) {
                if (!isCurrent(task.epoch)) {
                    rollback = true;
                } else {
                    // 写成功之后盘上就是这么大了：下次比的是新的基线
                    slot.base = beforeAppend + written;
                }
            }
            if (rollback) {
                // 判定与写入之间换了世界：旧世界的行已经落进共享 ndjson，必须把截断/删除放到锁外做。
                // 写线程是单线程，新世界的任务还没开始写，此时回滚不会碰到新内容。
                rollbackAppend(target, existedBefore, beforeAppend);
                return ABANDONED;
            }
        }
        long tookMs = System.currentTimeMillis() - startedAt;
        // 字段名一律 ASCII（附录 C.34）：中文 Windows 的控制台是 GBK，中文 grep 不到
        String mode = task.compact ? "compact" : "append";
        if (tookMs >= SLOW_WRITE_MS) {
            Log.warn("write slow file=" + task.kind.fileName + " mode=" + mode
                + " bytes=" + written + " tookMs=" + tookMs);
        } else {
            Log.debug("write ok file=" + task.kind.fileName + " mode=" + mode
                + " bytes=" + written + " tookMs=" + tookMs);
        }
        return written;
    }
}
