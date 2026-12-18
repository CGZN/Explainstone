package com.ginka.explainstone.audio;

import java.io.IOException;

/**
 * 已在后台读完盘、解好容器与格式信息的音频文件；主线程只用它建声源。
 *
 * <p>为什么要有这一步：{@code OggFile.open} 要整文件读进内存（正常 3–6MB，上限 32MiB）并解析头部、
 * 扫描 Opus 末页 granule。这些放在客户端主线程上就是一次明显卡顿；拆成"后台 prepare、主线程
 * {@link #openTrack(long)}（只建解码器与 AL 声源）"两段。
 *
 * <p>线程：{@link #openTrack(long)} 与 {@link #discard()} 在客户端主线程调用；对象在后台线程创建并填好，
 * 结果在 {@code synchronized(pending)} 内写入 {@code PendingOpen}，由 {@code SourceGroup.pendingOpen}
 * （volatile）发布给主线程；主线程读 {@code done/prepared} 前同样持有那把锁。
 */
public interface PreparedAudio {

    /**
     * 在主线程开一路从 {@code startMs} 起播的声源。失败时不得留下已创建的 AL 对象。
     *
     * @throws AudioException 声卡起不来（{@code UNAVAILABLE}）、文件认不出来或不被支持
     * @throws IOException    读盘失败（后台 prepare 通常已读完，这里不会发生）
     */
    AudioTrack openTrack(long startMs) throws IOException;

    /**
     * 这份准备结果没有被用上（任务作废 / 换歌 / 断线）：释放它持有的资源。调用方必须同时丢掉
     * 对该对象的所有引用——纯 Java 实现（{@code OpenAlBackend}）没有原生资源可释放，靠丢掉引用让 GC 回收。
     */
    void discard();
}
