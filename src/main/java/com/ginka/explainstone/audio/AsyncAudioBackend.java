package com.ginka.explainstone.audio;

import java.io.File;
import java.io.IOException;

/**
 * 支持把"读盘 / 解头"放后台的音频后端。
 *
 * <p>调用约定：
 * <ol>
 *   <li>后台线程调 {@link #prepareTrack(File)}——可以整文件读盘、解容器，耗时随文件大小增长；</li>
 *   <li>结果回到客户端主线程后，主线程调 {@link PreparedAudio#openTrack(long)} 建声源；</li>
 *   <li>不会用到时调 {@link PreparedAudio#discard()}。</li>
 * </ol>
 *
 * <p>单独一个接口而不是给 {@link AudioBackend} 加抽象方法：测试里的假后端（只关心打开失败冷却）
 * 可以继续只实现同步的 {@link AudioBackend#openTrack}，不必被迫实现后台准备。
 */
public interface AsyncAudioBackend extends AudioBackend {

    /**
     * 后台读盘并解析容器格式。**不要在这个方法里调 OpenAL**（它可以在任意线程被调用）。
     *
     * @throws AudioException 文件认不出来 / 不支持
     * @throws IOException    读盘失败
     */
    PreparedAudio prepareTrack(File file) throws IOException;
}
