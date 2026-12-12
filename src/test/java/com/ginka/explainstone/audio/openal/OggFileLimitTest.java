package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.RandomAccessFile;

import org.junit.Test;

import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.logic.TransferLimits;

/**
 * {@code OggFile.open} 的"读之前先看长度"。
 *
 * <p>正常一首 3–6MB，但一份被换掉 / 拷错 / 手改的文件可能是几个 GB，{@code Files.readAllBytes}
 * 会直接 OOM——而这条路(client/PlaybackDriver.openTrack)在客户端主线程上，OOM 就是崩游戏。
 * 所以先看 {@code length()} 再读，并把上限交给 {@code TransferLimits}（与上传同一个常量）。
 *
 * <p>用稀疏文件构造，不真占 33MB 硬盘。
 */
public class OggFileLimitTest {

    @Test
    public void oversizedFileIsRejectedBeforeReading() throws Exception {
        File tmp = File.createTempFile("explainstone-oversize", ".ogg");
        try {
            RandomAccessFile raf = new RandomAccessFile(tmp, "rw");
            try {
                raf.setLength(TransferLimits.MAX_TRACK_BYTES + 1L);
            } finally {
                raf.close();
            }
            try {
                OggFile.open(tmp);
                fail("超过单曲上限的文件应当被拒");
            } catch (AudioException e) {
                // UNSUPPORTED 而不是 CORRUPT：上层对 CORRUPT 会"删缓存重下"，而重下还是同一个超大文件
                assertEquals(AudioException.Kind.UNSUPPORTED, e.kind());
            }
        } finally {
            tmp.delete();
        }
    }
}
