package com.ginka.explainstone.playback;

/**
 * 播放时间轴：**把 {@link PlaybackState} + 锚点 + 已播基准换算成"现在播到哪"**（决策 Q / PLAN §4.5）。
 *
 * <p>整个模组只有这一个时间公式：
 * <pre>
 *   elapsed(now) = PLAYING ? baseElapsedMs + (now - anchorTick) * 50
 *                : PAUSED  ? baseElapsedMs
 *                : 0
 * </pre>
 * 服务端用世界时间当 {@code now}，客户端用**收到包之后本设备经过的毫秒**当 {@code now}——
 * 客户端从不拿自己的世界时间去减服务端的 {@code anchorTick}（踩坑 37：两个时钟相减会算出
 * "晚加入 908 tick"这种假差距）。
 *
 * <p>为什么单独成类：时间计算若散在 TE、`TimelineTicker` 与界面各处，
 * 每处都"顺手补一点"，于是同一首歌有四个进度。这里只有一份，且纯算术——可以脱离游戏断言
 * "暂停十分钟再播仍是同一位置"这种不变量。
 *
 * <p>不可重入/非线程安全：只在一个端的一个线程里用（服务端主线程，或客户端主线程）。需要跨线程
 * 传值时传 {@link #snapshot()}，别传引用。
 */
public final class PlaybackTimeline {

    /** 1 tick = 50ms。写死在这里，别在各处乘 50。 */
    public static final long MILLIS_PER_TICK = 50L;

    /**
     * 起播前留给客户端准备的时间（决策 BI ②）：**1.7 秒 = 34 tick**。
     *
     * <p><b>为什么要有它</b>：若把服务端"开始播"的那一刻直接当锚点，各客户端解码、
     * 填缓冲、建 OpenAL 源要花几百毫秒，于是每台机器真正出声的时刻都不一样——快的先放完，
     * 慢的还在半途，服务端一判"曲末"就换歌，慢的那台就成了"没播完就切"。
     *
     * <p>把锚点放到"现在 + 1.7 秒"，等于给所有客户端留同一段准备时间，再各自按"锚点 − 现在"
     * 算出还差多久才出声。**必须与状态包里的 {@code serverTick} 配套**：
     * 只加延迟不补时间戳，客户端会提前 1.7 秒起播，反而先放完。
     *
     * <p><b>为什么是 34 而不是 20</b>：1 秒在开发机上够用，但机械盘 + 冷启动的机器上解码与填缓冲
     * 常常吃满一秒（首次打开 ogg、多人下同时下载时更明显），慢的那台仍会晚出声。1.7 秒是所有客户端
     * 都留有余量的档位，又不至于让玩家点下去之后觉得"没反应"。34 tick 是 1.7 秒的整 tick 值
     * （20 tick/s × 1.7 = 34）。
     */
    public static final int START_DELAY_TICKS = 34;

    /** 显式不要延迟：只给单测用，业务路径别传它。 */
    public static final int NO_START_DELAY = 0;

    /** 锚点 <= 0 表示"没有有效锚点"（旧存档 / 刚同步过来的半截数据）。 */
    public static final long NO_ANCHOR = 0L;

    private PlaybackState state = PlaybackState.STOPPED;
    private int currentIndex;
    private long baseElapsedMs;
    private long anchorTick;
    /** 0 = 还不知道（等服务端从 {@code store/<id>.ogg} 页头解析；解析不出时只有方块自己的时间轴可用客户端上报兜底，见 PLAN §3.4）。 */
    private long durationMs;

    /**
     * 本实例的起播延迟（tick）。业务路径用默认构造器 = {@link #START_DELAY_TICKS}；
     * 单测传 0，才能断言"调 play 后立刻按 50ms/tick 走"。
     */
    private final int startDelayTicks;

    public PlaybackTimeline() {
        this(START_DELAY_TICKS);
    }

    public PlaybackTimeline(int startDelayTicks) {
        this.startDelayTicks = Math.max(0, startDelayTicks);
    }

    /** 供界面/日志使用的只读快照，避免把可变对象传出去。 */
    public static final class Snapshot {
        public final PlaybackState state;
        public final int currentIndex;
        public final long elapsedMs;
        public final long durationMs;

        Snapshot(PlaybackState state, int currentIndex, long elapsedMs, long durationMs) {
            this.state = state;
            this.currentIndex = currentIndex;
            this.elapsedMs = elapsedMs;
            this.durationMs = durationMs;
        }
    }

    public PlaybackState state() {
        return state;
    }

    /**
     * 从存档/同步包还原（{@code readFromNBT} 与 5 秒对账共用）。
     *
     * <p>单独给一个工厂方法而不是一堆 setter：还原出来的是**可能自相矛盾**的状态
     * （"在播但没有锚点"）。这里**不就地修**：不做旧存档兼容，坏数据一律当"跳过"，
     * 由玩家重新点一次播放。
     */
    public static PlaybackTimeline restore(PlaybackState state, int currentIndex,
                                           long baseElapsedMs, long anchorTick, long durationMs) {
        PlaybackTimeline timeline = new PlaybackTimeline();
        timeline.state = state == null ? PlaybackState.STOPPED : state;
        timeline.currentIndex = Math.max(0, currentIndex);
        timeline.baseElapsedMs = Math.max(0L, baseElapsedMs);
        timeline.anchorTick = Math.max(NO_ANCHOR, anchorTick);
        timeline.durationMs = Math.max(0L, durationMs);
        // 进度超过已知时长 = 这条记录对不上这首曲目（换过曲目、时长被改小、存档是旧的）：
        // 从结尾起播等于没声音，直接归零。时长未知（0）时不猜。
        if (timeline.durationMs > 0L && timeline.baseElapsedMs > timeline.durationMs) {
            timeline.baseElapsedMs = 0L;
        }
        // **"在播但没有锚点"是坏数据**（正常写盘时 PLAYING 至少写 1）。放行的话
        // {@code elapsedAt} 会拿"当前世界时间 − 0"去算，得到一个必然超过时长的值，
        // 于是一进世界就判曲末、立刻换下一首——比"当作停止"糟得多。这里按类注释说的
        // "坏数据一律当跳过"处理：降级成 STOPPED，由玩家重新点一次播放。
        if (timeline.state == PlaybackState.PLAYING && timeline.anchorTick <= NO_ANCHOR) {
            timeline.state = PlaybackState.STOPPED;
            timeline.baseElapsedMs = 0L;
        }
        return timeline;
    }

    public int currentIndex() {
        return currentIndex;
    }

    public long baseElapsedMs() {
        return baseElapsedMs;
    }

    public long anchorTick() {
        return anchorTick;
    }

    public long durationMs() {
        return durationMs;
    }

    /** 设置当前曲目时长；0 表示未知。不改变进度，只是让 clamp 与曲末判断有依据。 */
    public void setDurationMs(long durationMs) {
        this.durationMs = durationMs < 0L ? 0L : durationMs;
    }

    /**
     * 现在播到哪（毫秒）。
     *
     * <p>夹在 {@code 0..duration}：锚点在未来（服务器回拨时间、客户端时钟被拽）时返回 0 而不是负数，
     * 否则界面会画出反向进度条；超过时长时返回时长，避免进度条越界。
     */
    public long elapsedAt(long nowTick) {
        if (state == PlaybackState.STOPPED) {
            return 0L;
        }
        if (state == PlaybackState.PAUSED) {
            return clampToDuration(baseElapsedMs);
        }
        long deltaTicks = nowTick - anchorTick;
        if (deltaTicks < 0L) {
            deltaTicks = 0L;
        }
        return clampToDuration(baseElapsedMs + deltaTicks * MILLIS_PER_TICK);
    }

    public boolean isFinishedAt(long nowTick) {
        return durationMs > 0L && state == PlaybackState.PLAYING && elapsedAt(nowTick) >= durationMs;
    }

    /**
     * 播放/续播。
     *
     * <ul>
     *   <li>STOPPED → 从 0 开始（{@code base=0}）；</li>
     *   <li>PAUSED → **从暂停点继续**（{@code base} 不动，只换锚点）；</li>
     *   <li>PLAYING → **幂等，什么都不做**（界面没有"从头播放"按钮了，要重头请 Stop → Play）。</li>
     * </ul>
     */
    public void play(long nowTick) {
        play(nowTick, startDelayTicks);
    }

    /**
     * @param delayTicks 起播延迟（tick）。业务路径一律用 {@link #START_DELAY_TICKS}（决策 BI ②）；
     *                   单测传 {@link #NO_START_DELAY} 才能断言"调 play 后立刻按 50ms/tick 走"。
     *                   延迟期内 {@link #elapsedAt} 停在 {@code baseElapsedMs}（负 delta 已被夹到 0）。
     */
    public void play(long nowTick, int delayTicks) {
        if (state == PlaybackState.PLAYING) {
            return;
        }
        if (state == PlaybackState.STOPPED) {
            baseElapsedMs = 0L;
        }
        state = PlaybackState.PLAYING;
        anchorTick = Math.max(1L, nowTick + Math.max(0, delayTicks));
    }

    /** 暂停：把"现在"冻进 {@code base}，清锚点。进度不丢。 */
    public void pause(long nowTick) {
        if (state != PlaybackState.PLAYING) {
            return;
        }
        baseElapsedMs = elapsedAt(nowTick);
        anchorTick = NO_ANCHOR;
        state = PlaybackState.PAUSED;
    }

    /**
     * 停止：进度归零。
     *
     * <p>**不改 {@code currentIndex}**——"回到第一首"是服务端 STOP 动作的职责（5.5 的表），
     * 状态机只负责"不再播、没有进度"。两件事混在一起，就会出现"点停止跳回第一首，
     * 但列表位置还在第三首"的错位。
     */
    public void stop() {
        state = PlaybackState.STOPPED;
        baseElapsedMs = 0L;
        anchorTick = NO_ANCHOR;
    }

    /** 换一首：索引由调用方给（列表推进/点选），进度从头开始。 */
    public void selectTrack(int index, long nowTick) {
        // 用实例字段而不是静态常量：单测注入 NO_START_DELAY 之后，换歌路径也得跟着为 0，
        // 否则"换歌"与"播放"两条路的延迟会不一致（服务端的 advanceAndBegin 正是先 select 后 play）
        selectTrack(index, nowTick, startDelayTicks);
    }

    /** @param delayTicks 同 {@link #play(long, int)}：换歌也要给客户端准备时间。 */
    public void selectTrack(int index, long nowTick, int delayTicks) {
        currentIndex = Math.max(0, index);
        baseElapsedMs = 0L;
        anchorTick = Math.max(1L, nowTick + Math.max(0, delayTicks));
        durationMs = 0L;
    }

    /**
     * 跳到指定位置（纠偏 / 广播对齐 / 晚到起播）。
     *
     * <p>正常播放里不该频繁调用——每次调用都会让声源 `seek`，听感上是一次断音。调用方应先用
     * {@link SeekPlan} 判断"偏差是否值得 seek"。
     */
    public void seekTo(long positionMs, long nowTick) {
        baseElapsedMs = clampToDuration(Math.max(0L, positionMs));
        if (state == PlaybackState.PLAYING) {
            anchorTick = Math.max(1L, nowTick);
        }
    }

    /**
     * 曲末推进（简化规格，供 {@code PlaybackTimelineTest} 锁定基本语义）。
     *
     * <p><b>生产路径不调用这个方法</b>：服务端的推进在 {@code tile/SpeakerTileEntity#advanceInternal}
     * （它还要顺带改方块实体里的列表下标、写 NBT、发快照），客户端的对账在
     * {@code client/SpeakerPlayback}。本方法与生产对齐的部分：
     * <ul>
     *   <li>换下一首：锚点 {@code now + startDelayTicks}、进度归零、时长清 0（对应
     *       {@code advanceAndBegin} 的 {@code selectTrack}）；</li>
     *   <li>单曲循环：进度归零、锚点就是 {@code now}（**不加起播延迟**）、时长保留（对应
     *       {@code restartTimeline} 的 {@code seekTo(0, now)}）。</li>
     * </ul>
     * 已知差异（AUD-N-2）：列表放完时本方法只把状态置 STOPPED、**下标保持不动**（测试锁住了这一点），
     * 生产 {@code finishPlaylist} 额外把下标归 0。别把它当线上行为；生产改动时同步能对齐的部分。
     *
     * @param trackCount 当前列表长度；<=0 视为结束
     * @param repeatOne  单曲循环：留在本首从头再来
     * @return true = 还在播（推进成功或循环），false = 列表放完了，状态已变 STOPPED（下标不变）
     */
    public boolean advance(long nowTick, int trackCount, boolean repeatOne) {
        if (state == PlaybackState.STOPPED) {
            return false;
        }
        if (repeatOne) {
            baseElapsedMs = 0L;
            // 与生产 restartTimeline -> seekTo(0L, now) 一致：单曲循环立刻起播，不留起播准备期
            anchorTick = Math.max(1L, nowTick);
            state = PlaybackState.PLAYING;
            return true;
        }
        if (currentIndex + 1 < trackCount) {
            currentIndex++;
            baseElapsedMs = 0L;
            anchorTick = Math.max(1L, nowTick + startDelayTicks);
            durationMs = 0L;
            state = PlaybackState.PLAYING;
            return true;
        }
        stop();
        return false;
    }

    /**
     * 跟随服务端状态（规格副本，同 {@link #advance}：生产路径在客户端 {@code SpeakerPlayback}）。
     *
     * @return true 表示状态真的变了，客户端需要停/建声源；false 表示状态一致（进度纠偏另算）
     */
    public boolean followState(PlaybackState serverState, long serverElapsedMs, long nowTick) {
        if (serverState == null) {
            return false;
        }
        if (serverState == state) {
            return false;
        }
        state = serverState;
        baseElapsedMs = Math.max(0L, serverElapsedMs);
        anchorTick = serverState == PlaybackState.PLAYING ? Math.max(1L, nowTick) : NO_ANCHOR;
        return true;
    }

    public Snapshot snapshot(long nowTick) {
        return new Snapshot(state, currentIndex, elapsedAt(nowTick), durationMs);
    }

    private long clampToDuration(long value) {
        long safe = value < 0L ? 0L : value;
        if (durationMs > 0L && safe > durationMs) {
            return durationMs;
        }
        return safe;
    }
}
