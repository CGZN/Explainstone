package com.ginka.explainstone.audio.openal;

import java.io.File;
import java.io.IOException;

import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.PcmSource;

/**
 * 1.12.2 上的音频后端：容器与 Vorbis 走 JOrbis，Opus 走 Concentus（都是纯 Java），出声用自建
 * OpenAL 流式音源。具体是哪种编码由 {@code OggFile} 按第一个包判定。
 *
 * <p>这个类只做一件事——把"文件"变成"能出声的流"或"能读的 PCM"，顺带把各种失败翻译成
 * {@link AudioException} 的类别。它不持有任何状态，也**不自己建 AL context**：
 * Minecraft 的 SoundManager 已经建好了，我们只是在同一台设备上多开几个声源。
 */
public final class OpenAlBackend implements AudioBackend {

    @Override
    public PcmSource openPcm(File file) throws IOException {
        return OggFile.open(file).newStream();
    }

    @Override
    public AudioTrack openTrack(File file, long startMs) throws IOException {
        OggFile ogg = OggFile.open(file);
        PcmSource pcm = ogg.newStream();
        try {
            return new OpenAlTrack(pcm, startMs);
        } catch (RuntimeException e) {
            pcm.close();
            throw new AudioException(AudioException.Kind.UNAVAILABLE, "创建音频源失败：" + e, e);
        }
    }
}
