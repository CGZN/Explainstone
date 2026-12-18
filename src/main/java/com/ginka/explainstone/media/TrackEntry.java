package com.ginka.explainstone.media;

/**
 * 音频文件列表里的一条记录：**id + 显示名 + 体积 + 时长 + 编码**。
 *
 * <p>对应服务端 {@code index.ndjson} 里的一个对象，同时也是客户端缓存索引的一行——两边结构一致，
 * 同步时不需要两套模型。
 *
 * <p><b>时长从哪来</b>：服务端不解码音频，但能从 {@code store/<id>.ogg} 的 Ogg 页头/granule
 * 算出时长（{@link OggDuration}，不需要 JOrbis）。读不出时索引保持未知或旧值——客户端上报
 * 只作用于方块自己的时间轴，不再写进这里（6.2.10 起）。
 * 时长只用于"曲末推进"和进度条总长。
 *
 * <p>不可变对象：索引发生变化时换一个新实例，旧实例继续被正在播的会话安全引用。
 */
public final class TrackEntry {

    /** 1 秒。比这更短的曲子当作"时长未知/异常"，避免服务端每几 tick 就推进一次。 */
    public static final long MIN_DURATION_MS = 1000L;
    /** 30 分钟。超过就当异常时长丢弃（同时兜住 NBT / 包的数值范围）。 */
    public static final long MAX_DURATION_MS = 30L * 60L * 1000L;

    private final TrackId id;
    private final String name;
    private final long sizeBytes;
    private final long durationMs;
    /** 容器里的编码；索引里没有这个字段时按 Vorbis 记。 */
    private final Codec codec;

    /** 不知道编码时的构造：按 Vorbis 记（早期索引里的曲目都是 Vorbis）。 */
    public TrackEntry(TrackId id, String name, long sizeBytes, long durationMs) {
        this(id, name, sizeBytes, durationMs, Codec.VORBIS);
    }

    public TrackEntry(TrackId id, String name, long sizeBytes, long durationMs, Codec codec) {
        if (id == null) {
            throw new IllegalArgumentException("id 不能为空");
        }
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("名字不能为空");
        }
        if (sizeBytes < 0L) {
            throw new IllegalArgumentException("体积不能为负: " + sizeBytes);
        }
        this.id = id;
        this.name = name;
        this.sizeBytes = sizeBytes;
        this.durationMs = clampDuration(durationMs);
        this.codec = codec == null ? Codec.VORBIS : codec;
    }

    /** 把任意外来时长夹进合法区间。0 表示"还不知道"，原样保留（服务端会等上报）。 */
    public static long clampDuration(long durationMs) {
        if (durationMs <= 0L) {
            return 0L;
        }
        if (durationMs < MIN_DURATION_MS) {
            return MIN_DURATION_MS;
        }
        if (durationMs > MAX_DURATION_MS) {
            return MAX_DURATION_MS;
        }
        return durationMs;
    }

    public TrackId id() {
        return id;
    }

    public String name() {
        return name;
    }

    public long sizeBytes() {
        return sizeBytes;
    }

    /** 毫秒；0 = 未知。 */
    public long durationMs() {
        return durationMs;
    }

    public boolean hasDuration() {
        return durationMs > 0L;
    }

    /** 编码。{@link Codec#UNKNOWN} = 认不出，不等于"不能播"（按老样子对所有人可见）。 */
    public Codec codec() {
        return codec;
    }

    /** 只有这一个是"2.x 客户端放不了"的：目录按客户端能力过滤时只藏它。 */
    public boolean needsOpus() {
        return codec == Codec.OPUS;
    }

    /** 同一 id 换时长（服务端重新解析页头得到权威值后回写）。名字、体积、编码不变。 */
    public TrackEntry withDuration(long newDurationMs) {
        return new TrackEntry(id, name, sizeBytes, newDurationMs, codec);
    }

    /** 同一 id 换编码（旧索引缺 codec 字段，后台解析文件头后回填）。名字、体积、时长不变。 */
    public TrackEntry withCodec(Codec newCodec) {
        return new TrackEntry(id, name, sizeBytes, durationMs, newCodec);
    }

    @Override
    public String toString() {
        return name + " (" + id.shortHex() + ", " + sizeBytes + "B, " + durationMs + "ms"
            + (codec == Codec.VORBIS ? "" : ", " + codec.name()) + ")";
    }
}
