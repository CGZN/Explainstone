package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.PreparedAudio;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.testutil.TestAudioSamples;

/**
 * {@link OpenAlBackend#prepareTrack} 与 {@link OpenAlBackend#openTrack} 的真实实现：
 * 后台读盘 / 解容器走真实的 {@link OggFile}，损坏或不认识的容器按 {@link AudioException.Kind} 分流
 * （上层据此决定删缓存重下还是安静跳过）。建 OpenAL 声源需要游戏内的 AL context，单测不做。
 */
public class OpenAlBackendTest {

    private File dir;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("explainstone-openal").toFile();
    }

    @After
    public void tearDown() {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        dir.delete();
    }

    private File write(String name, byte[] content) throws Exception {
        File file = new File(dir, name);
        Files.write(file.toPath(), content);
        return file;
    }

    private static byte[] page(byte[] packet) {
        byte[] out = new byte[27 + 1 + packet.length];
        out[0] = 'O';
        out[1] = 'g';
        out[2] = 'g';
        out[3] = 'S';
        out[5] = 0x02;
        out[26] = 1;
        out[27] = (byte) packet.length;
        System.arraycopy(packet, 0, out, 28, packet.length);
        return TestOggPages.seal(out);
    }

    @Test
    public void prepareTrackReadsRealVorbisAndDiscardIsSafe() throws Exception {
        OpenAlBackend backend = new OpenAlBackend();
        PreparedAudio prepared = backend.prepareTrack(TestAudioSamples.vorbis());
        assertNotNull(prepared);
        prepared.discard();
        prepared.discard();
    }

    @Test
    public void prepareTrackRejectsCorruptFile() throws Exception {
        File junk = write("junk.ogg", "not an ogg".getBytes(StandardCharsets.US_ASCII));
        try {
            new OpenAlBackend().prepareTrack(junk);
            fail("垃圾文件应当抛 AudioException");
        } catch (AudioException e) {
            org.junit.Assert.assertEquals(AudioException.Kind.CORRUPT, e.kind());
        }
        File empty = write("empty.ogg", new byte[0]);
        try {
            new OpenAlBackend().prepareTrack(empty);
            fail("空文件应当抛 AudioException");
        } catch (AudioException e) {
            org.junit.Assert.assertEquals(AudioException.Kind.CORRUPT, e.kind());
        }
    }

    @Test
    public void prepareTrackRejectsTruncatedVorbisHeadAsCorrupt() throws Exception {
        byte[] full = TestOggPages.vorbisHead();
        byte[] shortHead = new byte[29];
        System.arraycopy(full, 0, shortHead, 0, shortHead.length);
        File file = write("short.ogg", page(shortHead));
        try {
            new OpenAlBackend().prepareTrack(file);
            fail("截断 Vorbis 标识头应当被拒");
        } catch (AudioException e) {
            org.junit.Assert.assertEquals(AudioException.Kind.CORRUPT, e.kind());
        }
    }

    @Test
    public void prepareTrackRejectsUnknownCodecAsUnsupported() throws Exception {
        byte[] speex = "Speex   ".getBytes(StandardCharsets.US_ASCII);
        File file = write("speex.ogg", page(speex));
        try {
            new OpenAlBackend().prepareTrack(file);
            fail("认不出的编码应当抛 AudioException");
        } catch (AudioException e) {
            org.junit.Assert.assertEquals(AudioException.Kind.UNSUPPORTED, e.kind());
        }
    }

    @Test
    public void prepareTrackRejectsWrongVorbisVersionAsUnsupported() throws Exception {
        byte[] head = TestOggPages.vorbisHead();
        head[7] = 1;
        File file = write("v2.ogg", page(head));
        try {
            new OpenAlBackend().prepareTrack(file);
            fail("未来头版本应当被拒");
        } catch (AudioException e) {
            org.junit.Assert.assertEquals(AudioException.Kind.UNSUPPORTED, e.kind());
        }
    }

    @Test
    public void openTrackPropagatesPrepareFailureBeforeTouchingOpenAl() throws Exception {
        File junk = write("junk.ogg", "not an ogg".getBytes(StandardCharsets.US_ASCII));
        try {
            new OpenAlBackend().openTrack(junk, 0L);
            fail("损坏文件应当在进入 OpenAL 之前就抛 AudioException");
        } catch (AudioException e) {
            org.junit.Assert.assertEquals(AudioException.Kind.CORRUPT, e.kind());
        }
    }
}
