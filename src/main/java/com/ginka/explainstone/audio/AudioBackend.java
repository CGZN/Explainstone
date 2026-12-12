package com.ginka.explainstone.audio;

import java.io.File;
import java.io.IOException;

/**
 * 音频后端：这个平台**能不能出声、怎么解文件**。
 *
 * <p>整个模组只有这一处知道"声音最后由谁放"。1.12.2 上唯一的实现是
 * {@code audio.openal.OpenAlBackend}（自建 AL 流式音源）：{@code ISound} 做不到
 * "暂停保留进度"与"按位置起播"，这两件只能自己实现。
 *
 * <p>接口里的两个方法分别对应两条互不相干的用途：
 * <ul>
 *   <li>{@link #openPcm} —— 只要样本，用于量时长与峰值（{@code DecodeAnalyzer}）；</li>
 *   <li>{@link #openTrack} —— 要出声，返回一路可播放的流。</li>
 * </ul>
 * 两者共用同一套解码器，所以"支持一种新编码"只改实现，不动这里。
 */
public interface AudioBackend {

    /**
     * 打开一路解码流（不出声）。调用方负责 {@link PcmSource#close()}。
     *
     * @throws AudioException 文件认不出来（{@code CORRUPT}）或这一版还不支持（{@code UNSUPPORTED}）
     * @throws IOException    读盘失败
     */
    PcmSource openPcm(File file) throws IOException;

    /**
     * 打开一路用于播放的流，并从 {@code startMs} 起播。
     *
     * <p>{@code startMs} 就是 seek：晚到、重连、Esc 恢复、对账回退都靠它，
     * 所以它必须在**打开时**生效（而不是先从头播再跳）。
     *
     * @throws AudioException 声卡起不来（{@code UNAVAILABLE}）、文件认不出来或不被支持
     * @throws IOException    读盘失败
     */
    AudioTrack openTrack(File file, long startMs) throws IOException;
}
