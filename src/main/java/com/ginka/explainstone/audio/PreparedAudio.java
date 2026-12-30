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
     * 释放这份准备结果的引用：成功建源（{@link #openTrack(long)} 已返回独立声源）之后、或它没有被用上
     * （任务作废 / 换歌 / 断线）时，调用方都必须调用且只调用一次，并丢掉对该对象的引用。
     * 多个等待者共享同一份准备结果时，外层按等待者引用计数，最后一个引用释放时才真正调用底层
     * {@code discard()}。纯 Java 实现（{@code OpenAlBackend}）没有原生资源可释放，靠丢掉引用让 GC 回收。
     */
    void discard();
}
