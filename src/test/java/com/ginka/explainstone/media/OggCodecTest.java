package com.ginka.explainstone.media;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

import org.junit.Assume;
import org.junit.Test;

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
        return out;
    }

    private static byte[] opusHead() {
        byte[] head = new byte[19];
        byte[] magic = "OpusHead".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, head, 0, magic.length);
        head[8] = 1;  // version
        head[9] = 2;  // channels
        return head;
    }

    private static byte[] vorbisId() {
        byte[] head = new byte[16];
        head[0] = 1;  // 标识头类型
        byte[] magic = "vorbis".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, head, 1, magic.length);
        return head;
    }

    @Test
    public void opusHeadIsOpus() {
        assertEquals(Codec.OPUS, OggCodec.detect(page(opusHead()), 27 + 1 + 19));
    }

    @Test
    public void vorbisIdIsVorbis() {
        assertEquals(Codec.VORBIS, OggCodec.detect(page(vorbisId()), 27 + 1 + 16));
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
        assertEquals(Codec.UNKNOWN, OggCodec.detect(bytes, bytes.length));
    }

    @Test
    public void packetSpanningPagesIsUnknown() {
        byte[] bytes = page(opusHead());
        bytes[27] = (byte) 255;  // 段表说"这个包还有续页"
        assertEquals(Codec.UNKNOWN, OggCodec.detect(bytes, bytes.length));
    }

    @Test
    public void missingFileIsUnknown() {
        assertEquals(Codec.UNKNOWN, OggCodec.detect(new File("does-not-exist-请勿创建.ogg")));
        assertEquals(Codec.UNKNOWN, OggCodec.detect((File) null));
    }

    /** 真实 Vorbis（受 {@code EXPLAINSTONE_TEST_OGG} 控制，与解码用例同一个变量）。 */
    @Test
    public void realVorbisFile() {
        String path = System.getenv("EXPLAINSTONE_TEST_OGG");
        Assume.assumeTrue("需要 EXPLAINSTONE_TEST_OGG 指向一个真实 ogg", path != null);
        File file = new File(path);
        Assume.assumeTrue(file.isFile());
        assertEquals(Codec.VORBIS, OggCodec.detect(file));
    }

    /** 真实 Opus（{@code EXPLAINSTONE_TEST_OPUS}）。 */
    @Test
    public void realOpusFile() {
        String path = System.getenv("EXPLAINSTONE_TEST_OPUS");
        Assume.assumeTrue("需要 EXPLAINSTONE_TEST_OPUS 指向一个真实 opus ogg", path != null);
        File file = new File(path);
        Assume.assumeTrue(file.isFile());
        assertEquals(Codec.OPUS, OggCodec.detect(file));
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
