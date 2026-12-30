package com.ginka.explainstone.logic;

import java.util.HashSet;
import java.util.Set;

/**
 * "本设备打不开某个文件"这条提示的去重。
 *
 * <p><b>为什么需要它</b>：打开失败会按退避（{@link RetryBackoff}）反复重试——同一份文件每隔
 * 10 秒、20 秒、40 秒……试一次（{@code SourceGroup} 的打开失败冷却）。每次都提示就是刷屏；
 * 一次都不提示又等于没修：玩家还是只会看到"正在播放"却没声音。
 *
 * <p>去重键是**曲目 + 代次 + 原因**：同一首的同一代次、同一个原因只报一次；代次变了（换曲 /
 * 重建 / 重来）或原因变了（内容换了、失败类别变了）就再报一次——那说明情况真的变了，
 * 值得再说一遍。
 *
 * <p>纯逻辑、无依赖，可直接单测。断线 / 换服时由调用方 {@link #reset()} 清掉
 * （新会话里同一首又打不开时，应当再报一次）。
 */
public final class OpenFailureNotice {

    private static final Set<String> NOTIFIED = new HashSet<String>();

    private OpenFailureNotice() {
    }

    /**
     * 这次（曲目 + 代次 + 原因）是不是第一次报：第一次返回 {@code true}，之后同一组合一直返回 {@code false}。
     *
     * <p>曲目或原因为空时返回 {@code false}（不提示）：没有名字就没有"哪一首打不开"可写。
     */
    public static synchronized boolean firstTime(String track, long generation, String reason) {
        if (track == null || track.isEmpty() || reason == null || reason.isEmpty()) {
            return false;
        }
        return NOTIFIED.add(track + "\u0000" + generation + "\u0000" + reason);
    }

    /** 断线 / 换服：上一段会话报过的重新算一次。 */
    public static synchronized void reset() {
        NOTIFIED.clear();
    }
}
