package com.ginka.explainstone.media;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

import org.junit.Test;

import com.ginka.explainstone.testutil.TestAudioSamples;

/**
 * {@link OggCodec} 的字节级判定：手工构造 Ogg 页，覆盖"认得出 / 认不出 / 读不全 / 前面有垃圾"四类边界。
 *
 * <p>为什么值得单测：这个判定决定"某首曲目会不会被藏起来"（{@link CatalogFilter}）。认错成 Opus，
 * 不会解 Opus 的玩家就再也看不到那首歌；认错成 Vorbis 只是不藏，代价小得多。
 * 所以下面每条用例其实都在回答同一个问题：**什么情况下才允许说它是 Opus**。
 */
public class OggCodecTest {

    /** 手工拼一个只有一个包的 Ogg 页。 */
    private static byte[] page(byte[] packet) {
        byte[] out = new byte[27 + 1 + packet.length];
        out[0] = 'O';
        out[1] = 'g';
        out[2] = 'g';
        out[3] = 'S';
        out[4] = 0;      // version
        out[5] = 0x02;   // BOS
        // granule / serial / seq / crc 全 0 就够判定用了
        out[26] = 1;     // page_segments
        out[27] = (byte) packet.length; // 段表：一个包，长度 < 255
        System.arraycopy(packet, 0, out, 28, packet.length);
        return TestOggPages.seal(out);
    }

    private static byte[] opusHead() {
        byte[] head = new byte[19];
        byte[] magic = "OpusHead".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, head, 0, magic.length);
        head[8] = 1;  // version
        head[9] = 2;  // channels
        return head;
    }

    private static byte[] opusHead(int version, int channels, int family) {
        byte[] head = opusHead();
        head[8] = (byte) version;
        head[9] = (byte) channels;
        head[18] = (byte) family;
        return head;
    }

    private static byte[] vorbisId() {
        return TestOggPages.vorbisHead();
    }

    @Test
    public void opusHeadIsOpus() {
        assertEquals(Codec.OPUS, OggCodec.detect(page(opusHead()), 27 + 1 + 19));
    }

    @Test
    public void vorbisIdIsVorbis() {
        assertEquals(Codec.VORBIS, OggCodec.detect(page(vorbisId()), 27 + 1 + 30));
    }

    @Test
    public void otherCodecIsUnknown() {
        byte[] speex = "Speex   ".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] bytes = page(speex);
        // "Speex   " 不是 Vorbis 也不是 Opus：既不谎报成 Opus（那会把歌藏起来），也不报成 Vorbis
        assertEquals(Codec.UNKNOWN, OggCodec.detect(bytes, bytes.length));
    }

    @Test
    public void shortBufferIsUnknown() {
        assertEquals(Codec.UNKNOWN, OggCodec.detect(new byte[10], 10));
        assertEquals(Codec.UNKNOWN, OggCodec.detect(null, 0));
    }

    @Test
    public void noOggMagicIsUnknown() {
        byte[] bytes = new byte[64];
        bytes[4] = 1;
        assertEquals(Codec.UNKNOWN, OggCodec.detect(bytes, bytes.length));
    }

    @Test
    public void wrongPageVersionIsUnknown() {
        byte[] bytes = page(opusHead());
        bytes[4] = 1;  // RFC 3533 只定义了 0
        TestOggPages.seal(bytes); // 改字节后重封 CRC：确认是被版本校验拦下而不是先被 CRC 拦下
        assertEquals(Codec.UNKNOWN, OggCodec.detect(bytes, bytes.length));
    }

    @Test
    public void truncatedPacketIsUnknown() {
        byte[] bytes = page(opusHead());
        // 只给到包头的前一半：宁可说"不知道"，也不能靠半截字节猜出 Opus
        assertEquals(Codec.UNKNOWN, OggCodec.detect(bytes, 30));
    }

    @Test
    public void leadingGarbageIsTolerated() {
        byte[] body = page(opusHead());
        byte[] bytes = new byte[body.length + 7];
        System.arraycopy(body, 0, bytes, 7, body.length);
        // 与解码层同一条容忍度：允许前面有几个字节的空洞/垃圾
        assertEquals(Codec.OPUS, OggCodec.detect(bytes, bytes.length));
    }

    /** 这一页标着"续上一页"：页内第一个"包"只是片段，不能拿它当标识头。 */
    @Test
    public void continuedFirstPageIsUnknown() {
        byte[] bytes = page(opusHead());
        bytes[5] = 0x01;  // header type 的 continued 位
        TestOggPages.seal(bytes); // 改字节后重封 CRC：确认走到 continued 分支
        assertEquals(Codec.UNKNOWN, OggCodec.detect(bytes, bytes.length));
    }

    @Test
    public void packetSpanningPagesIsUnknown() {
        // 完整的一页：一个 255 字节的段（lacing=255 表示包延续到下一页），页体也按 255 字节补齐
        byte[] bytes = new byte[27 + 1 + 255];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[5] = 0x02;
        bytes[26] = 1;
        bytes[27] = (byte) 255;
        byte[] head = opusHead();
        System.arraycopy(head, 0, bytes, 28, head.length);
        TestOggPages.seal(bytes);
        assertEquals(Codec.UNKNOWN, OggCodec.detect(bytes, bytes.length));
    }

    @Test
    public void missingFileIsUnknown() {
        assertEquals(Codec.UNKNOWN, OggCodec.detect(new File("does-not-exist-请勿创建.ogg")));
        assertEquals(Codec.UNKNOWN, OggCodec.detect((File) null));
    }

    /** 与 OpusHead / OggDuration 同一口径：6 声道（family 0 或 family 1）不算可播的 Opus。 */
    @Test
    public void multichannelOpusHeadIsUnknown() {
        assertEquals(Codec.UNKNOWN, OggCodec.detect(page(opusHead(1, 6, 0)), 27 + 1 + 19));
        assertEquals(Codec.UNKNOWN, OggCodec.detect(page(opusHead(1, 6, 1)), 27 + 1 + 19));
    }

    /** 12–18 字节的截断头：以前只比对 8 字节魔数会认成 Opus，现在与 OpusHead.parse 同判。 */
    @Test
    public void truncatedOpusHeadIsUnknown() {
        for (int len = 8; len < 19; len++) {
            byte[] packet = new byte[len];
            System.arraycopy(opusHead(), 0, packet, 0, len);
            byte[] bytes = page(packet);
            assertEquals("截断到 " + len + " 字节不应认成 Opus",
                Codec.UNKNOWN, OggCodec.detect(bytes, bytes.length));
        }
    }

    /** 7–29 字节的截断 Vorbis 头（与 Opus 同口径）：完整 30 字节之前一律不认。 */
    @Test
    public void truncatedVorbisHeadIsUnknown() {
        byte[] full = vorbisId();
        for (int len = 7; len < full.length; len++) {
            byte[] packet = new byte[len];
            System.arraycopy(full, 0, packet, 0, len);
            byte[] bytes = page(packet);
            assertEquals("截断到 " + len + " 字节不应认成 Vorbis",
                Codec.UNKNOWN, OggCodec.detect(bytes, bytes.length));
        }
    }

    /** 字段不合法的 Vorbis 标识头（版本 / 声道 / 采样率 / 块大小 / framing）不认成可播。 */
    @Test
    public void invalidVorbisHeadFieldsAreUnknown() {
        byte[] version = vorbisId();
        version[7] = 1;
        assertUnknown(version, "版本不是 0");

        byte[] channels = vorbisId();
        channels[11] = 0;
        assertUnknown(channels, "声道数为 0");

        byte[] rate = vorbisId();
        rate[12] = 0;
        rate[13] = 0;
        rate[14] = 0;
        rate[15] = 0;
        assertUnknown(rate, "采样率为 0");

        byte[] blocksize = vorbisId();
        blocksize[28] = (byte) 0x17; // blocksize_0=7 > blocksize_1=1
        assertUnknown(blocksize, "块大小指数不成立");

        byte[] framing = vorbisId();
        framing[29] = 0;
        assertUnknown(framing, "缺少 framing 位");
    }

    private static void assertUnknown(byte[] packet, String why) {
        byte[] bytes = page(packet);
        assertEquals("不合法的 Vorbis 头应判 UNKNOWN：" + why,
            Codec.UNKNOWN, OggCodec.detect(bytes, bytes.length));
    }

    /** 页 CRC 不对（与解码端 jogg 同口径）：探针不能把它认成可播。 */
    @Test
    public void corruptedPageCrcIsUnknown() {
        byte[] bytes = page(opusHead());
        bytes[bytes.length - 1] ^= 0x5A;
        assertEquals(Codec.UNKNOWN, OggCodec.detect(bytes, bytes.length));
    }

    /**
     * 真实 Vorbis：默认用仓库内置 6.5 秒夹具（{@code src/test/resources/audio/sample-vorbis.ogg}），
     * 设了 {@code EXPLAINSTONE_TEST_OGG} 则改用外部文件（见 {@link TestAudioSamples}）。
     */
    @Test
    public void realVorbisFile() {
        assertEquals(Codec.VORBIS, OggCodec.detect(TestAudioSamples.vorbis()));
    }

    /** 真实 Opus：默认用内置夹具，设了 {@code EXPLAINSTONE_TEST_OPUS} 则改用外部文件。 */
    @Test
    public void realOpusFile() {
        assertEquals(Codec.OPUS, OggCodec.detect(TestAudioSamples.opus()));
    }

    /**
     * 探测窗口是前 8 KB：首个 {@code OggS} 落在窗口之外的文件按"认不出"处理（{@link OggCodec#detect(File)}），
     * 而同一串字节整段交给内存入口时仍认得出——两条入口的边界要钉清楚。
     */
    @Test
    public void headerBeyondProbeWindowIsUnknown() throws IOException {
        byte[] body = page(opusHead());
        byte[] bytes = new byte[OggCodec.PROBE_BYTES + body.length];
        for (int i = 0; i < OggCodec.PROBE_BYTES; i++) {
            bytes[i] = 'x';
        }
        System.arraycopy(body, 0, bytes, OggCodec.PROBE_BYTES, body.length);

        File file = File.createTempFile("explainstone-codec-far", ".ogg");
        try {
            FileOutputStream out = new FileOutputStream(file);
            try {
                out.write(bytes);
            } finally {
                out.close();
            }
            assertEquals("8 KB 之外的首个页不应被探针读到", Codec.UNKNOWN, OggCodec.detect(file));
        } finally {
            if (!file.delete()) {
                file.deleteOnExit();
            }
        }
        assertEquals("内存入口看调用方给的全部字节，不受 8 KB 窗口限制",
            Codec.OPUS, OggCodec.detect(bytes, bytes.length));
    }

    /** 垃圾在窗口之内（首个 OggS 偏移 100）时仍然认得出。 */
    @Test
    public void headerInsideProbeWindowIsRecognized() throws IOException {
        byte[] body = page(opusHead());
        byte[] bytes = new byte[100 + body.length];
        for (int i = 0; i < 100; i++) {
            bytes[i] = 'x';
        }
        System.arraycopy(body, 0, bytes, 100, body.length);
        File file = File.createTempFile("explainstone-codec-near", ".ogg");
        try {
            FileOutputStream out = new FileOutputStream(file);
            try {
                out.write(bytes);
            } finally {
                out.close();
            }
            assertEquals(Codec.OPUS, OggCodec.detect(file));
        } finally {
            if (!file.delete()) {
                file.deleteOnExit();
            }
        }
    }

    /**
     * 魔数在缓冲区里、但页头被推到末尾（前面有垃圾）：必须判认不出，而不是抛越界。
     *
     * <p>真实入口是玩家上传的文件——现在上传闸用的是同一个页结构判定（{@code OggProbe} 委托
     * {@link OggCodec#detect(File)}），这里只是保证解析器本身不会因为坏缓冲越界。
     */
    @Test
    public void truncatedHeaderIsUnknownNotCrash() {
        byte[] data = new byte[29];
        data[0] = 'x';
        data[1] = 'x';
        data[2] = 'x';
        data[3] = 'O';
        data[4] = 'g';
        data[5] = 'g';
        data[6] = 'S';
        assertEquals(Codec.UNKNOWN, OggCodec.detect(data, data.length));
    }

    /** 写一个临时文件再读回来：走的是 {@code detect(File)} 的真实路径（含 8KB 上限）。 */
    @Test
    public void detectsFromRealFile() throws IOException {
        File file = File.createTempFile("explainstone-codec", ".ogg");
        try {
            FileOutputStream out = new FileOutputStream(file);
            try {
                byte[] bytes = page(opusHead());
                out.write(bytes);
            } finally {
                out.close();
            }
            assertEquals(Codec.OPUS, OggCodec.detect(file));
        } finally {
            if (!file.delete()) {
                file.deleteOnExit();
            }
        }
    }
}
