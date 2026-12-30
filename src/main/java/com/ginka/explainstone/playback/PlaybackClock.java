package com.ginka.explainstone.playback;

/**
 * 播放链路的单调时钟入口（毫秒）。
 *
 * <p>凡是要判断"经过了多久 / 是否到期"的计时都从这里取时刻：只读取差值，进程内单调不回退，
 * 不受系统墙钟调整与世界 tick 停滞影响；不落盘、不入协议、不发网络。
 * 单测一律由调用方传入 {@code nowMs}，不读真实时钟。
 */
public final class PlaybackClock {

    private PlaybackClock() {
    }

    /** 当前单调毫秒（{@link System#nanoTime()} 换算；只用于取差值，不跨进程比较）。 */
    public static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }
}
