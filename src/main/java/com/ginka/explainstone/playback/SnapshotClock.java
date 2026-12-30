package com.ginka.explainstone.playback;

/**
 * 把"收到快照那一刻"换算成"现在该播到哪、还要等多久"（纯算术，可单测）。
 *
 * <p><b>为什么单独成类</b>：服务端起播留 1.7 秒准备时间（决策 BI ②），锚点落在未来。这段
 * 时间不算"已播"——曲目还没出声。但客户端拿到的快照里只有"发包那一刻的 elapsed"，之后再按
 * 本设备时钟累加；若直接累加，准备期那 1.7 秒会被算进进度，于是起播点凭空多出 1.7 秒，
 * 听感是<b>每首歌开头都被吞掉一段</b>。这里把"发包 → 锚点"那段单独扣掉。
 *
 * <pre>
 *   sinceSend  = (收到之后过了多久) + (包在路上多久)      // 距发包的总时长
 *   startDelay = max(0, 锚点 − 发包时刻)                  // 准备期，锚点在过去时为 0
 *   已播        = base + max(0, sinceSend − startDelay)
 *   还要等      = max(0, startDelay − sinceSend)
 * </pre>
 *
 * <p>两个量都是"距发包时长"的函数，所以同一个快照无论隔多少个 tick 来问，答案都自洽：
 * 准备期内已播停在 {@code base}，跨过锚点那一刻从 {@code base} 开始走，不跳变。
 */
public final class SnapshotClock {

    private SnapshotClock() {
    }

    /**
     * 这一轮起播的准备期（毫秒）：锚点比发包时刻晚多久。
     *
     * @param anchorTick 时间轴锚点（服务端世界时间）；0/负数 = 没有锚点
     * @param serverTick 发包瞬间的服务端世界时间；0 = 旧包没带
     * @param maxTicks   准备期上限（tick）：两端时钟差异很大时限幅，免得算出几十秒
     * @return 0 表示"锚点已经过去"（或无从判断），调用方按已在播处理
     */
    public static long startDelayMs(long anchorTick, long serverTick, long maxTicks) {
        if (anchorTick <= 0L || serverTick <= 0L || maxTicks <= 0L) {
            return 0L;
        }
        long ticks = anchorTick - serverTick;
        if (ticks <= 0L) {
            return 0L;
        }
        return Math.min(ticks, maxTicks) * PlaybackTimeline.MILLIS_PER_TICK;
    }

    /**
     * 现在播到哪（毫秒）。
     *
     * @param baseElapsedMs 发包那一刻服务端报的已播毫秒
     * @param sinceSendMs   从发包到现在过了多久（含包在路上的时间）
     * @param startDelayMs  这一轮的准备期，见 {@link #startDelayMs}
     */
    public static long elapsedMs(long baseElapsedMs, long sinceSendMs, long startDelayMs) {
        long running = Math.max(0L, sinceSendMs) - Math.max(0L, startDelayMs);
        long base = Math.max(0L, baseElapsedMs);
        long add = Math.max(0L, running);
        // 饱和加法：外来极值（如 Long.MAX_VALUE）不能溢出成负数（G9-I7）
        return add > Long.MAX_VALUE - base ? Long.MAX_VALUE : base + add;
    }

    /**
     * 还要等多久才该出声（毫秒）；0 = 现在就该出声。
     *
     * @param startDelayMs 这一轮的准备期，见 {@link #startDelayMs}
     * @param sinceSendMs  从发包到现在过了多久（含包在路上的时间）
     */
    public static long untilStartMs(long startDelayMs, long sinceSendMs) {
        return Math.max(0L, Math.max(0L, startDelayMs) - Math.max(0L, sinceSendMs));
    }

    /**
     * 从服务端发包到现在过了多久（毫秒）：本设备收到后停留的时长 + 包在路上的年龄。
     *
     * <p>本设备停留时长只认单调时钟的差值：时钟倒退或同一刻按 0，不读世界 tick，也不读墙钟。
     * 包年龄是接收时算好的固定值（0..1000ms）；两端相加饱和，外来极值不能溢出成负数。
     *
     * @param nowMs            当前单调毫秒
     * @param receivedAtMonoMs 收到快照那一刻的单调毫秒
     * @param packetAgeMs      包在路上的时间（毫秒；负数按 0）
     */
    public static long sinceSendMs(long nowMs, long receivedAtMonoMs, long packetAgeMs) {
        long waited = nowMs <= receivedAtMonoMs ? 0L : nowMs - receivedAtMonoMs;
        if (waited < 0L) {
            waited = Long.MAX_VALUE;
        }
        long age = Math.max(0L, packetAgeMs);
        return waited > Long.MAX_VALUE - age ? Long.MAX_VALUE : waited + age;
    }
}
