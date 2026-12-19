package com.ginka.explainstone.media;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * "这文件是不是 ogg"的回归网（与投放口 / 认领同一口径：Ogg 页结构 + Vorbis/Opus 标识头）。
 *
 * <p>这个判断决定两件事：客户端要不要提醒"可能失败"、服务端收不收。判错的方向只有一种是致命的——
 * **把非 ogg 判成 ogg**（于是坏文件进了列表，所有客户端解码失败）。反向判错（把 ogg 判成不像）
 * 只会多一句提醒，代价小得多，所以这里不做过松动。只带 `OggS` 魔数、后面是垃圾的文件必须拒收。
 */
public class OggProbeTest {

    private File dir;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("explainstone-oggprobe").toFile();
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

    private File write(String name, byte[] content) throws IOException {
        File file = new File(dir, name);
        Files.write(file.toPath(), content);
        return file;
    }

    /** 手工拼一个一页一包的最小 Ogg 页（Vorbis 标识头 / OpusHead）。 */
    private static byte[] page(byte[] packet) {
        byte[] out = new byte[27 + 1 + packet.length];
        out[0] = 'O';
        out[1] = 'g';
        out[2] = 'g';
        out[3] = 'S';
        out[4] = 0;      // version
        out[5] = 0x02;   // BOS
        out[26] = 1;     // page_segments
        out[27] = (byte) packet.length;
        System.arraycopy(packet, 0, out, 28, packet.length);
        return TestOggPages.seal(out);
    }

    private static byte[] vorbisId() {
        return TestOggPages.vorbisHead();
    }

    private static byte[] opusHead() {
        byte[] head = new byte[19];
        byte[] magic = "OpusHead".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, head, 0, magic.length);
        head[8] = 1;
        head[9] = 2;
        return head;
    }

    /** 多声道 Opus / 截断头 / 坏 CRC 页：上传前提示与服务端拒收口径必须一致地判"不是可播 ogg"。 */
    @Test
    public void invalidOpusHeadsAndBadCrcAreRejected() throws IOException {
        byte[] multi = opusHead();
        multi[9] = 6;
        multi[18] = 1;
        assertFalse(OggProbe.looksLikeOgg(write("multi.ogg", page(multi))));

        byte[] shortHead = new byte[12];
        System.arraycopy(opusHead(), 0, shortHead, 0, shortHead.length);
        assertFalse(OggProbe.looksLikeOgg(write("short-head.ogg", page(shortHead))));

        byte[] badCrc = page(opusHead());
        badCrc[badCrc.length - 1] ^= 0x5A;
        assertFalse(OggProbe.looksLikeOgg(write("bad-crc.ogg", badCrc)));
    }

    @Test
    public void validVorbisPageIsAccepted() throws IOException {
        assertTrue(OggProbe.looksLikeOgg(write("vorbis.ogg", page(vorbisId()))));
    }

    /** 29 字节的截断 Vorbis 标识头与 Opus 同口径：上传前提示判定为"不是可播 ogg"。 */
    @Test
    public void truncatedVorbisHeadIsRejected() throws IOException {
        byte[] full = vorbisId();
        byte[] shortHead = new byte[29];
        System.arraycopy(full, 0, shortHead, 0, shortHead.length);
        assertFalse(OggProbe.looksLikeOgg(write("short-vorbis.ogg", page(shortHead))));
    }

    @Test
    public void validOpusPageIsAccepted() throws IOException {
        assertTrue(OggProbe.looksLikeOgg(write("opus.ogg", page(opusHead()))));
    }

    /** 只带魔数、后面全是任意字节：不是合法 Ogg 页，必须拒收（旧实现只看 4 字节会放过）。 */
    @Test
    public void magicWithGarbageIsRejected() throws IOException {
        byte[] content = new byte[64];
        content[0] = 'O';
        content[1] = 'g';
        content[2] = 'g';
        content[3] = 'S';
        assertFalse(OggProbe.looksLikeOgg(write("garbage.ogg", content)));
    }

    /** 只有 4 字节 `OggS`：页头都不够，不是 ogg。 */
    @Test
    public void bareMagicIsRejected() throws IOException {
        byte[] content = "OggS".getBytes(StandardCharsets.US_ASCII);
        assertFalse(OggProbe.looksLikeOgg(write("header-only.ogg", content)));
    }

    /** 页头和 Vorbis 标识头开头对，但包体被截断：页结构不成立，拒收。 */
    @Test
    public void truncatedPageIsRejected() throws IOException {
        byte[] bytes = page(vorbisId());
        byte[] truncated = new byte[30];
        System.arraycopy(bytes, 0, truncated, 0, truncated.length);
        assertFalse(OggProbe.looksLikeOgg(write("truncated.ogg", truncated)));
    }

    /** 最常见的骗法：mp3 改名成 .ogg。 */
    @Test
    public void renamedMp3IsRejected() throws IOException {
        byte[] content = new byte[128];
        content[0] = 'I';
        content[1] = 'D';
        content[2] = '3';
        assertFalse(OggProbe.looksLikeOgg(write("fake.ogg", content)));
    }

    @Test
    public void tooShortIsRejected() throws IOException {
        assertFalse(OggProbe.looksLikeOgg(write("tiny.ogg", new byte[] {'O', 'g', 'g'})));
        assertFalse(OggProbe.looksLikeOgg(write("empty.ogg", new byte[0])));
    }

    @Test
    public void missingFileIsRejected() {
        assertFalse(OggProbe.looksLikeOgg(new File(dir, "nope.ogg")));
        assertFalse(OggProbe.looksLikeOgg(null));
    }

    /**
     * "确定不是可播音频"与"读不到、判不了"必须分开。
     *
     * <p>前者拒收（投放口登记据此把坏文件挡在曲库外），后者放行：
     * 一次磁盘抖动或杀软锁文件不该把一份好歌踢出曲库。
     */
    @Test
    public void notPlayableOnlyWhenTheFileWasReadAndIsNotAudio() throws IOException {
        byte[] theora = "theora".getBytes(StandardCharsets.US_ASCII);
        File video = write("video.ogg", page(theora));
        assertTrue("读到、且页头里没有 Vorbis/Opus = 确定不是音频",
            OggProbe.notPlayable(OggCodec.probe(video)));

        File good = write("good.ogg", page(vorbisId()));
        assertFalse("认得出 Vorbis 就不是\"确定不是音频\"",
            OggProbe.notPlayable(OggCodec.probe(good)));

        File missing = new File(dir, "missing.ogg");
        assertFalse("读不到只能算判不了，不能据此拒收",
            OggProbe.notPlayable(OggCodec.probe(missing)));
        assertFalse(OggProbe.notPlayable(null));
    }

    /** 大小写敏感：`OGGS` 不是 Ogg 的魔数（真文件一定是 `OggS`）。 */
    @Test
    public void magicIsCaseSensitive() throws IOException {
        byte[] content = new byte[16];
        content[0] = 'O';
        content[1] = 'G';
        content[2] = 'G';
        content[3] = 'S';
        assertFalse(OggProbe.looksLikeOgg(write("upper.ogg", content)));
    }
}
