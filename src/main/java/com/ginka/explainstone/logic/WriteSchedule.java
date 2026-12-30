package com.ginka.explainstone.logic;

/**
 * 一份待写内容的"什么时候该写"：**静默 1 秒后写，但最迟不超过 2 秒**。
 *
 * <p>为什么要有上限：纯 debounce 只要内容一直变就永远不写。扫描路径正好会这样——管理员往
 * {@code music/} 里拖 500 首，每个扫描节拍都有新登记，纯 debounce 能让 {@code index.ndjson} 十分钟
 * 不落盘，中途崩一次就是十分钟的白干；而"内容一直在变"恰恰说明这段时间最该写。
 *
 * <p>为什么要有下限：一次扫描可能连登记几十首，每首写一遍就是几十次全量序列化 + 落盘（那才是
 * IO 风暴）。攒到"停下 1 秒"再写，通常只写一次。
 *
 * <p>两个界取小：{@code deadline = min(首次变脏 + 上限, 最近变脏 + 静默)}。
 *
 * <p>{@link #touchNow(long)} 是给玩家显式动作（上传、下架、审计下架）用的：不等静默，下一拍就写。
 * 它仍然是**异步**的——"立刻"指"不再攒"，不是"在调用线程上写"。
 *
 * <p>{@link #retry(long, long)} 是写失败后的重排：隔一段时间再试一次，而不是原地死循环重试
 * （盘满的时候那会变成每秒一条错误日志）。
 *
 * <p>纯逻辑、无时钟依赖（时间一律由调用方传入），单测见 {@code WriteScheduleTest}。
 * **本身不加锁**：调用方在自己的锁里调，单线程使用（{@code WriteQueue}、{@code LocalIndexStore}）。
 * 默认 {@link #touch(long)} 在重试等待期内会把截止改回普通静默；需要“重试等待期内新提交仍等到
 * 既定重试时刻”的调用方先看 {@link #isRetrying()} 再决定是否 touch。
 */
public final class WriteSchedule {

    /** 没在等写时 {@link #deadline()} 的返回值：比任何真实时刻都大，方便调用方直接比大小。 */
    public static final long NONE = Long.MAX_VALUE;

    private final long debounceMs;
    private final long maxWaitMs;

    private boolean pending;
    /** true = 下一拍就写（显式动作 / 重试），不再等静默。 */
    private boolean forced;
    /** true = 当前 forced 来自 {@link #retry}（写失败后的等待期），而不是显式立即动作。 */
    private boolean retrying;
    /** 本轮"第一次变脏"的时刻 —— 上限从它算起，连续 touch 不会把它往后推。 */
    private long firstMs;
    /** "最近一次变脏"的时刻 —— 静默从它算起。 */
    private long lastMs;

    /**
     * @param debounceMs 静默时长（毫秒），必须 {@code > 0}
     * @param maxWaitMs  从首次变脏到必须写的最长等待（毫秒），必须 {@code >= debounceMs}
     */
    public WriteSchedule(long debounceMs, long maxWaitMs) {
        if (debounceMs <= 0L) {
            throw new IllegalArgumentException("debounceMs must be > 0: " + debounceMs);
        }
        if (maxWaitMs < debounceMs) {
            throw new IllegalArgumentException("maxWaitMs must be >= debounceMs: "
                + maxWaitMs + " < " + debounceMs);
        }
        this.debounceMs = debounceMs;
        this.maxWaitMs = maxWaitMs;
        this.firstMs = 0L;
        this.lastMs = 0L;
    }

    /**
     * 内容变了一次（普通提交）。
     *
     * <p>已经在等写的时候**不重置上限的起点**：否则"每个扫描节拍来一次"的扫描会让上限永远够不着，
     * 退化成纯 debounce。
     */
    public void touch(long nowMs) {
        if (!pending || forced) {
            // 新一轮：上一轮已经被 take() 走，或者刚才是"重试/立即"状态——都从头算上限
            firstMs = nowMs;
        }
        pending = true;
        forced = false;
        retrying = false;
        lastMs = nowMs;
    }

    /** 显式动作：不等静默，下一拍就写。仍然异步。 */
    public void touchNow(long nowMs) {
        if (!pending) {
            firstMs = nowMs;
        }
        pending = true;
        forced = true;
        retrying = false;
        lastMs = nowMs;
    }

    /**
     * 写失败后重排：{@code delayMs} 之后再到点。
     *
     * <p>用 forced 而不是 touch：重试不该再叠一层静默（那会把"5 秒后重试"变成"6 秒后重试"，
     * 而且每失败一次就多一层）。
     */
    public void retry(long nowMs, long delayMs) {
        pending = true;
        forced = true;
        retrying = true;
        firstMs = nowMs + delayMs;
        lastMs = nowMs + delayMs;
    }

    /** 该写的时刻（绝对毫秒）；没在等写时返回 {@link #NONE}。 */
    public long deadline() {
        if (!pending) {
            return NONE;
        }
        if (forced) {
            return lastMs;
        }
        long debounced = lastMs + debounceMs;
        long capped = firstMs + maxWaitMs;
        return Math.min(debounced, capped);
    }

    /** 还要等多久（毫秒，负数归 0）；没在等写时返回 {@code -1}（与"0 = 现在就该写"分开）。 */
    public long remaining(long nowMs) {
        if (!pending) {
            return -1L;
        }
        long left = deadline() - nowMs;
        return left > 0L ? left : 0L;
    }

    /** 取走这次写：清掉 pending，回到"没事可做"。 */
    public void take() {
        pending = false;
        forced = false;
        retrying = false;
    }

    public boolean isPending() {
        return pending;
    }

    /** 当前是否处于 {@link #retry} 的失败重试等待期（不含 {@link #touchNow} 的显式立即动作）。 */
    public boolean isRetrying() {
        return pending && retrying;
    }

    /** 静默时长（排障/日志用）。 */
    public long debounceMs() {
        return debounceMs;
    }

    /** 上限（排障/日志用）。 */
    public long maxWaitMs() {
        return maxWaitMs;
    }
}
