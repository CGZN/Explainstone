package com.ginka.explainstone.media;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 目录**按能力过滤**：不会解 Opus 的客户端，列表里就不该出现 Opus 曲目。
 *
 * <p><b>为什么要在服务端过滤，而不是发下去让客户端自己跳过</b>：能跳过的前提是客户端认识这条数据。
 * 读不懂 {@code codec} 字段的客户端只会看到一个"点了没声"的曲目——而"看得到却点不开"必须消灭
 * （判据 V15）。所以过滤必须发生在**发之前**。
 *
 * <p>纯函数、零依赖：{@code CatalogFilterTest} 直接覆盖"有没有位"与"认不出的编码怎么办"两类边界。
 */
public final class CatalogFilter {

    private CatalogFilter() {
    }

    /**
     * 这个客户端能看到哪些曲目。
     *
     * <p>规则只有一条：**只有 OPUS 会被藏**。{@link Codec#UNKNOWN} 对所有人可见——
     * "放不出来"的文件照旧显示（点下去才有错误提示）；藏起来反而会让"文件坏了"变成
     * "歌曲消失了"，更难查。
     */
    public static List<TrackEntry> visible(List<TrackEntry> entries, int capabilities) {
        if (entries == null || entries.isEmpty()) {
            return Collections.emptyList();
        }
        if (Capability.hasOpus(capabilities)) {
            return entries;
        }
        List<TrackEntry> visible = new ArrayList<TrackEntry>(entries.size());
        for (TrackEntry entry : entries) {
            if (entry == null || entry.needsOpus()) {
                continue;
            }
            visible.add(entry);
        }
        return visible;
    }

    /** 有多少首被这个能力挡住了（只用于日志与"你看不到几首"的提示）。 */
    public static int hiddenCount(List<TrackEntry> entries, int capabilities) {
        if (entries == null || entries.isEmpty() || Capability.hasOpus(capabilities)) {
            return 0;
        }
        int hidden = 0;
        for (TrackEntry entry : entries) {
            if (entry != null && entry.needsOpus()) {
                hidden++;
            }
        }
        return hidden;
    }

    /** 有多少首是 Opus（给 `/es status` 与日志用）。 */
    public static int opusCount(List<TrackEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (TrackEntry entry : entries) {
            if (entry != null && entry.needsOpus()) {
                count++;
            }
        }
        return count;
    }
}
