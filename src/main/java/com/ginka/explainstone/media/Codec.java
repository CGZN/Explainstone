package com.ginka.explainstone.media;

/**
 * 容器里装的是哪种编码。
 *
 * <p>Ogg 只是一个盒子，里面可以是 Vorbis、Opus、Speex……判定依据是**第一个包**（标识头）：
 * {@code \x01vorbis} 或 {@code OpusHead}。这一步与解码器无关，所以哪怕是还不支持的编码，
 * 也能给出"认得出、但不会解"这种准确的结论，而不是笼统地报"文件坏了"。
 *
 * <p><b>为什么放在 {@code media/} 而不是解码层</b>：服务端也要认（目录里标 codec、按客户端能力过滤），
 * 而专用服不保证有 jorbis、更不该加载 OpenAL。这里只有常量与一个纯字节判定（{@link OggCodec}），
 * 零依赖，两端共用同一份结论——否则两边判得不一样，过滤就白做了。
 *
 * <p>{@link #UNKNOWN} 只用于"认不出/读不全"，**不是**一种可播的编码：解码层见到它应当报 UNSUPPORTED，
 * 目录侧见到它照旧显示、不隐藏。
 */
public enum Codec {

    VORBIS("Vorbis"),
    OPUS("Opus"),
    UNKNOWN("未知");

    private final String label;

    Codec(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /**
     * 从持久化/日志里的名字解析，认不出返回 {@link #VORBIS}。
     *
     * <p>缺省给 Vorbis 是刻意的：`index.ndjson` 里没有 `codec` 字段的旧行全是 Vorbis 时代留下的，
     * 而 Vorbis 是"谁都能播"的那一边——认错成 UNKNOWN 会让老曲目在日志里显得可疑，
     * 认错成 OPUS 则会把它们从 2.x 客户端眼前藏起来，那才是真事故。
     */
    public static Codec parse(String name) {
        if (name == null) {
            return VORBIS;
        }
        String trimmed = name.trim();
        for (Codec codec : values()) {
            if (codec.name().equalsIgnoreCase(trimmed)) {
                return codec;
            }
        }
        return VORBIS;
    }

    @Override
    public String toString() {
        return label;
    }
}
