package com.ginka.explainstone.logic;

/**
 * 曲目名单（方块勾选列表）的硬上限：服务端组包与客户端拼装共用同一组数。
 *
 * <p>为什么要单独放在 logic：{@code server} / {@code client} / {@code tile} 都会用到，
 * 且 {@code logic} 里的纯逻辑单测不能依赖方块实体类。上限同时约束条数与 UTF-8 字节总量，
 * 防止恶意服务端用一个极大的 {@code total} 或分批灌入无限名字撑爆客户端堆内存（G9-I2）。
 */
public final class TrackListLimits {

    /** 一份名单最多几首：与 {@code SpeakerTileEntity.MAX_TRACKS} 同源（256）。 */
    public static final int MAX_TRACKS = 256;

    /** 整份名单名字的 UTF-8 字节总量上限（最坏情况：每首都是满长 BMP 名字）。 */
    public static final int MAX_LIST_BYTES = MAX_TRACKS * TrackNames.MAX_UTF8_BYTES;

    private TrackListLimits() {
    }
}
