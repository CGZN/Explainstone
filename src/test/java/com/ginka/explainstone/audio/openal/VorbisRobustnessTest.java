package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Test;

import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.audio.TruePeakSource;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.testutil.TestAudioSamples;

/**
 * 畸形 / 截断 Ogg Vorbis 的边界行为（批次 D / U62）：
 * 头不足、页坏 CRC、非法声道或采样率、截断包，以及头部里越界长度 / 条目声明的拒绝。
 *
 * <p>这里钉住两件事：① 内容不成立时按 {@link AudioException.Kind#CORRUPT} 拒绝（上层据此怀疑缓存并重下），
 * 不发散成未捕获异常；② 头部包边界不清或数据页缺失但容器仍可解时，流能干净收尾（读到 -1、帧宽对齐）。
 * 额外的头部预检防止 JOrbis 0.0.17 按畸形头里的 32 / 24 位长度字段分配巨量数组或长时间循环。
 */
public class VorbisRobustnessTest {

    private static byte[] fixture() throws Exception {
        return Files.readAllBytes(TestAudioSamples.vorbisOver().toPath());
    }

    @Test
    public void fewerThanThreeHeaderPacketsIsCorrupt() throws Exception {
        byte[] full = fixture();
        // 过幅夹具页布局：page0 = 58 字节标识头，page1 从 58 起（含注释头与 setup 头）。
        // 截到 page0 之后、page1 中间：只拿到 1 个头部包，应直接判损坏。
        expectCorrupt(truncate(full, 158));
        expectCorrupt(truncate(full, 58));
    }

    @Test
    public void missingCommentOrSetupHeaderPacketIsCorrupt() throws Exception {
        byte[] id = TestOggPages.vorbisHead(2, 44100);
        byte[] comment = validComment();
        // 只有标识头 + 注释头，没有 setup 头
        expectCorrupt(concat(page(1, 0, 2, 0, id), page(1, 1, 0, 0, comment)));
        // 头部包类型错位（把 setup 位置放了别的类型）
        byte[] wrongType = new byte[] {7, 'v', 'o', 'r', 'b', 'i', 's', 1, 2, 3};
        expectCorrupt(concat(page(1, 0, 2, 0, id), page(1, 1, 0, 0, comment, wrongType),
            page(1, 2, 4, 1000, new byte[] {1, 2, 3})));
    }

    @Test
    public void badPageCrcInHeaderPageIsCorrupt() throws Exception {
        byte[] full = fixture();
        // page1 从 58 开始、头长 27+16，正文第一字节在 58+27+16 = 101
        byte[] corrupted = full.clone();
        corrupted[101] ^= 0x55;
        expectCorrupt(corrupted);
    }

    @Test
    public void invalidChannelsOrSampleRateIsCorrupt() throws Exception {
        expectCorrupt(singleHeaderPage(0, 44100));
        expectCorrupt(singleHeaderPage(2, 0));
        expectCorrupt(singleHeaderPage(2, -1));
    }

    @Test
    public void badPageCrcInDataPageIsSkippedAndStreamEndsCleanly() throws Exception {
        byte[] full = fixture();
        byte[] corrupted = full.clone();
        // page3 从 5933 开始、头长 27+44，正文第一字节在 5933+27+44 = 6004
        corrupted[6004] ^= 0x55;
        File goodFile = writeTemp(full);
        File badFile = writeTemp(corrupted);
        long goodBytes;
        long badBytes;
        float badPeak;
        try {
            goodBytes = drain(OggFile.open(goodFile));
            PcmSource source = OggFile.open(badFile).newStream();
            try {
                byte[] buffer = new byte[16 * 1024];
                long bytes = 0L;
                while (true) {
                    int read = source.read(buffer);
                    if (read < 0) {
                        break;
                    }
                    bytes += read;
                }
                badBytes = bytes;
                badPeak = ((TruePeakSource) source).truePeak();
            } finally {
                source.close();
            }
        } finally {
            goodFile.delete();
            badFile.delete();
        }
        assertTrue("跳过坏页后仍应解出后续页的数据", badBytes > 0L);
        assertTrue("坏页应被丢弃（解出的字节数应少于完整文件）", badBytes < goodBytes);
        assertTrue("坏页后的解码仍应正常累计真峰值", badPeak > 1.0F && Float.isFinite(badPeak));
    }

    @Test
    public void truncatedAudioPageEndsCleanlyWithWholeFrames() throws Exception {
        byte[] full = fixture();
        // 12000 落在 page6 中间（page0..5 完整），page6 半页应被 SyncState 丢弃、前面页正常解完
        File file = writeTemp(truncate(full, 12000));
        try {
            OggFile ogg = OggFile.open(file);
            assertEquals(com.ginka.explainstone.media.Codec.VORBIS, ogg.codec());
            PcmSource source = ogg.newStream();
            try {
                byte[] buffer = new byte[16 * 1024];
                long bytes = 0L;
                while (true) {
                    int read = source.read(buffer);
                    if (read < 0) {
                        break;
                    }
                    bytes += read;
                }
                int frameBytes = source.channels() * 2;
                assertTrue("截断前完整页应解出数据", bytes > 0L);
                assertEquals("字节数应是帧宽的整数倍", 0L, bytes % frameBytes);
                float truePeak = ((TruePeakSource) source).truePeak();
                assertTrue("截断流仍应累计有限真峰值", truePeak > 0f && Float.isFinite(truePeak));
            } finally {
                source.close();
            }
        } finally {
            file.delete();
        }
    }

    @Test
    public void oversizedCommentHeaderDeclarationsAreRejected() throws Exception {
        byte[] id = TestOggPages.vorbisHead(2, 44100);
        // JOrbis 会按 32 位 vendor_length 直接 new byte[len+1]：14 字节的畸形包声明 ~1.86GB
        byte[] hugeVendor = new byte[14];
        hugeVendor[0] = 3;
        System.arraycopy("vorbis".getBytes(StandardCharsets.US_ASCII), 0, hugeVendor, 1, 6);
        for (int i = 7; i < hugeVendor.length; i++) {
            hugeVendor[i] = (byte) (i * 37);
        }
        expectCorrupt(concat(page(1, 0, 2, 0, id), page(1, 1, 0, 0, hugeVendor, new byte[10]),
            page(1, 2, 4, 1000, new byte[] {1, 2, 3})));

        // 评论条数声明 0xFFFFFFFF、但包里没有对应长度字段
        byte[] hugeCount = new byte[16];
        hugeCount[0] = 3;
        System.arraycopy("vorbis".getBytes(StandardCharsets.US_ASCII), 0, hugeCount, 1, 6);
        // vendor_length = 0（7..10），comments = 0xFFFFFFFF（11..14），framing = 1（15）
        hugeCount[11] = (byte) 0xFF;
        hugeCount[12] = (byte) 0xFF;
        hugeCount[13] = (byte) 0xFF;
        hugeCount[14] = (byte) 0xFF;
        hugeCount[15] = 1;
        expectCorrupt(concat(page(1, 0, 2, 0, id), page(1, 1, 0, 0, hugeCount, new byte[10]),
            page(1, 2, 4, 1000, new byte[] {1, 2, 3})));
    }

    @Test
    public void oversizedSetupCodebookDeclarationsAreRejected() throws Exception {
        byte[] id = TestOggPages.vorbisHead(2, 44100);
        byte[] comment = validComment();
        // 1 本 codebook：sync=0x564342、dim=1、entries=0xFFFFFF（24 位最大），有序位 / 稀疏位为 0
        // JOrbis 会按 entries 直接 new int[0xFFFFFF]（64MB）；预检应在进入 JOrbis 前拒绝。
        BitWriter writer = new BitWriter();
        writer.write(0, 8);            // codebook_count - 1 = 0 → 1 本
        writer.write(0x564342, 24);    // sync
        writer.write(1, 16);           // dim
        writer.write(0xFFFFFF, 24);    // entries
        writer.write(0, 1);            // ordered = 0
        writer.write(0, 1);            // sparse = 0
        byte[] setupBits = writer.toBytes();
        byte[] setup = new byte[7 + setupBits.length];
        setup[0] = 5;
        System.arraycopy("vorbis".getBytes(StandardCharsets.US_ASCII), 0, setup, 1, 6);
        System.arraycopy(setupBits, 0, setup, 7, setupBits.length);
        expectCorrupt(concat(page(1, 0, 2, 0, id), page(1, 1, 0, 0, comment, setup),
            page(1, 2, 4, 1000, new byte[] {1, 2, 3})));

        // dim=0 同样应被拒绝（JOrbis 的 maptype1_quantvals 会陷入异常循环）
        BitWriter zeroDim = new BitWriter();
        zeroDim.write(0, 8);
        zeroDim.write(0x564342, 24);
        zeroDim.write(0, 16);
        zeroDim.write(1, 24);
        zeroDim.write(0, 1);
        zeroDim.write(0, 1);
        byte[] zeroBits = zeroDim.toBytes();
        byte[] zeroSetup = new byte[7 + zeroBits.length];
        zeroSetup[0] = 5;
        System.arraycopy("vorbis".getBytes(StandardCharsets.US_ASCII), 0, zeroSetup, 1, 6);
        System.arraycopy(zeroBits, 0, zeroSetup, 7, zeroBits.length);
        expectCorrupt(concat(page(1, 0, 2, 0, id), page(1, 1, 0, 0, comment, zeroSetup),
            page(1, 2, 4, 1000, new byte[] {1, 2, 3})));
    }

    // ------------------------------------------------------------------ helpers

    private static void expectCorrupt(byte[] content) throws Exception {
        File file = writeTemp(content);
        try {
            try {
                OggFile ogg = OggFile.open(file);
                PcmSource source = ogg.newStream();
                try {
                    byte[] buffer = new byte[4096];
                    while (source.read(buffer) >= 0) {
                        // 读到 -1 为止：能完整读完说明没有被判损坏
                    }
                } finally {
                    source.close();
                }
            } catch (AudioException e) {
                assertEquals("应按 CORRUPT 拒绝", AudioException.Kind.CORRUPT, e.kind());
                return;
            }
            fail("畸形 / 截断的 Vorbis 应当被拒为 CORRUPT");
        } finally {
            file.delete();
        }
    }

    private static long drain(OggFile ogg) throws Exception {
        PcmSource source = ogg.newStream();
        try {
            byte[] buffer = new byte[16 * 1024];
            long bytes = 0L;
            while (true) {
                int read = source.read(buffer);
                if (read < 0) {
                    return bytes;
                }
                bytes += read;
            }
        } finally {
            source.close();
        }
    }

    private static File writeTemp(byte[] content) throws Exception {
        File file = File.createTempFile("explainstone-vorbis-robust-", ".ogg");
        Files.write(file.toPath(), content);
        return file;
    }

    private static byte[] truncate(byte[] source, int length) {
        byte[] out = new byte[length];
        System.arraycopy(source, 0, out, 0, length);
        return out;
    }

    private static byte[] validComment() {
        byte[] comment = new byte[16];
        comment[0] = 3;
        System.arraycopy("vorbis".getBytes(StandardCharsets.US_ASCII), 0, comment, 1, 6);
        // vendor_length = 0（7..10）、comments = 0（11..14）、framing = 1（15）
        comment[15] = 1;
        return comment;
    }

    private static byte[] singleHeaderPage(int channels, int sampleRate) {
        byte[] packet = TestOggPages.vorbisHead(channels, sampleRate);
        byte[] out = new byte[27 + 1 + packet.length];
        out[0] = 'O';
        out[1] = 'g';
        out[2] = 'g';
        out[3] = 'S';
        out[5] = 0x02;
        out[14] = 1;
        out[26] = 1;
        out[27] = (byte) packet.length;
        System.arraycopy(packet, 0, out, 28, packet.length);
        return TestOggPages.seal(out);
    }

    private static byte[] concat(byte[]... arrays) {
        int length = 0;
        for (byte[] array : arrays) {
            length += array.length;
        }
        byte[] out = new byte[length];
        int offset = 0;
        for (byte[] array : arrays) {
            System.arraycopy(array, 0, out, offset, array.length);
            offset += array.length;
        }
        return out;
    }

    private static byte[] page(int serial, int sequence, int flags, long granule, byte[]... packets) {
        ByteArrayOutputStream lacing = new ByteArrayOutputStream();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] packet : packets) {
            body.write(packet, 0, packet.length);
            int remaining = packet.length;
            while (remaining >= 255) {
                lacing.write(255);
                remaining -= 255;
            }
            lacing.write(remaining);
        }
        byte[] lacingBytes = lacing.toByteArray();
        byte[] bodyBytes = body.toByteArray();
        byte[] out = new byte[27 + lacingBytes.length + bodyBytes.length];
        out[0] = 'O';
        out[1] = 'g';
        out[2] = 'g';
        out[3] = 'S';
        out[5] = (byte) flags;
        for (int i = 0; i < 8; i++) {
            out[6 + i] = (byte) (granule >>> (8 * i));
        }
        for (int i = 0; i < 4; i++) {
            out[14 + i] = (byte) (serial >>> (8 * i));
        }
        for (int i = 0; i < 4; i++) {
            out[18 + i] = (byte) (sequence >>> (8 * i));
        }
        out[26] = (byte) lacingBytes.length;
        System.arraycopy(lacingBytes, 0, out, 27, lacingBytes.length);
        System.arraycopy(bodyBytes, 0, out, 27 + lacingBytes.length, bodyBytes.length);
        return TestOggPages.seal(out);
    }

    /** 按 Vorbis 位序（LSB-first）拼位流的最小写入器。 */
    private static final class BitWriter {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private int current;
        private int bitCount;

        void write(int value, int bits) {
            for (int i = 0; i < bits; i++) {
                current |= ((value >>> i) & 1) << bitCount;
                if (++bitCount == 8) {
                    out.write(current);
                    current = 0;
                    bitCount = 0;
                }
            }
        }

        byte[] toBytes() {
            if (bitCount > 0) {
                out.write(current);
            }
            return out.toByteArray();
        }
    }
}
