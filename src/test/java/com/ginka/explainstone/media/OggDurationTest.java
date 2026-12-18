package com.ginka.explainstone.media;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link OggDuration} 的页头时长解析：Opus（48 kHz granule - pre-skip）、Vorbis（采样率）、
 * 末页 granule -1 / 截断 / 别的 serial 与上限夹取。
 */
public class OggDurationTest {

    private File dir;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("explainstone-oggduration").toFile();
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

    private File write(String name, byte[]... pages) throws IOException {
        File file = new File(dir, name);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (byte[] page : pages) {
            out.write(page);
        }
        Files.write(file.toPath(), out.toByteArray());
        return file;
    }

    /** 一个完整的 Ogg 页：1 个段、1 个包（包长 < 255）。 */
    private static byte[] page(int serial, int seq, long granule, byte[] packet) {
        byte[] out = new byte[27 + 1 + packet.length];
        out[0] = 'O';
        out[1] = 'g';
        out[2] = 'g';
        out[3] = 'S';
        out[4] = 0;
        out[5] = seq == 0 ? (byte) 0x02 : 0; // BOS
        writeLongLe(out, 6, granule);
        writeIntLe(out, 14, serial);
        writeIntLe(out, 18, seq);
        out[26] = 1;
        out[27] = (byte) packet.length;
        System.arraycopy(packet, 0, out, 28, packet.length);
        return TestOggPages.seal(out);
    }

    private static void writeIntLe(byte[] data, int offset, int value) {
        data[offset] = (byte) value;
        data[offset + 1] = (byte) (value >>> 8);
        data[offset + 2] = (byte) (value >>> 16);
        data[offset + 3] = (byte) (value >>> 24);
    }

    private static void writeLongLe(byte[] data, int offset, long value) {
        for (int i = 0; i < 8; i++) {
            data[offset + i] = (byte) (value >>> (8 * i));
        }
    }

    private static byte[] opusHead(int preSkip) {
        byte[] head = new byte[19];
        byte[] magic = "OpusHead".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, head, 0, magic.length);
        head[8] = 1;
        head[9] = 2;
        head[10] = (byte) preSkip;
        head[11] = (byte) (preSkip >>> 8);
        return head;
    }

    private static byte[] vorbisId(int sampleRate) {
        byte[] head = new byte[30];
        head[0] = 1;
        byte[] magic = "vorbis".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, head, 1, magic.length);
        head[11] = 2; // channels
        writeIntLe(head, 12, sampleRate);
        head[28] = (byte) 0xB8; // blocksize_0=8 (256), blocksize_1=11 (2048)
        head[29] = 1; // framing
        return head;
    }

    @Test
    public void opusDurationSubtractsPreSkipAt48k() throws IOException {
        // 10 秒：granule = 480000 + preSkip 312
        File file = write("a.ogg",
            page(42, 0, 0L, opusHead(312)),
            page(42, 1, 480312L, new byte[] {1, 2, 3}));
        assertEquals(10_000L, OggDuration.durationMsOf(file));
    }

    @Test
    public void vorbisDurationUsesHeaderSampleRate() throws IOException {
        // 5 秒 @ 44100
        File file = write("v.ogg",
            page(7, 0, 0L, vorbisId(44100)),
            page(7, 1, 220500L, new byte[] {4, 5}));
        assertEquals(5_000L, OggDuration.durationMsOf(file));
    }

    @Test
    public void unspecifiedLastGranuleFallsBackToPreviousPage() throws IOException {
        File file = write("b.ogg",
            page(42, 0, 0L, opusHead(312)),
            page(42, 1, 480312L, new byte[] {1}),
            page(42, 2, -1L, new byte[] {2}));
        assertEquals(10_000L, OggDuration.durationMsOf(file));
    }

    @Test
    public void truncatedTailPageIsIgnored() throws IOException {
        byte[] last = page(42, 2, 960312L, new byte[] {9, 9, 9, 9});
        byte[] truncated = new byte[last.length - 2]; // 包体缺 2 字节
        System.arraycopy(last, 0, truncated, 0, truncated.length);
        File file = write("c.ogg",
            page(42, 0, 0L, opusHead(312)),
            page(42, 1, 480312L, new byte[] {1}),
            truncated);
        assertEquals(10_000L, OggDuration.durationMsOf(file));
    }

    @Test
    public void otherSerialIsIgnored() throws IOException {
        File file = write("d.ogg",
            page(42, 0, 0L, opusHead(312)),
            page(42, 1, 480312L, new byte[] {1}),
            page(99, 1, 48000L * 60L, new byte[] {2}));
        assertEquals(10_000L, OggDuration.durationMsOf(file));
    }

    @Test
    public void tooLongIsClampedToThirtyMinutes() throws IOException {
        File file = write("long.ogg",
            page(42, 0, 0L, opusHead(0)),
            page(42, 1, 48000L * 3600L, new byte[] {1}));
        assertEquals(TrackEntry.MAX_DURATION_MS, OggDuration.durationMsOf(file));
    }

    @Test
    public void nonOggOrMissingFileIsZero() throws IOException {
        assertEquals(0L, OggDuration.durationMsOf(new File(dir, "nope.ogg")));
        assertEquals(0L, OggDuration.durationMsOf(null));
        File junk = new File(dir, "junk.ogg");
        Files.write(junk.toPath(), "not an ogg".getBytes(StandardCharsets.US_ASCII));
        assertEquals(0L, OggDuration.durationMsOf(junk));
    }

    /** 与 OpusHead / OggCodec 共用同一套校验：6 声道或截断的 OpusHead 不能算出时长。 */
    @Test
    public void invalidOpusHeadDoesNotYieldDuration() throws IOException {
        byte[] multi = opusHead(312);
        multi[9] = 6;
        File sixChannel = write("six.ogg",
            page(42, 0, 0L, multi),
            page(42, 1, 480312L, new byte[] {1}));
        assertEquals(0L, OggDuration.durationMsOf(sixChannel));

        byte[] shortHead = new byte[12];
        System.arraycopy(opusHead(312), 0, shortHead, 0, shortHead.length);
        File truncated = write("short-head.ogg",
            page(42, 0, 0L, shortHead),
            page(42, 1, 480312L, new byte[] {1}));
        assertEquals(0L, OggDuration.durationMsOf(truncated));
    }

    /** pre_skip 大于等于末页 granule：没有可听样本，返回 0 而不是负数/错时长。 */
    @Test
    public void preSkipNotLessThanGranuleIsZero() throws IOException {
        File equal = write("skip-eq.ogg",
            page(42, 0, 0L, opusHead(312)),
            page(42, 1, 312L, new byte[] {1}));
        assertEquals(0L, OggDuration.durationMsOf(equal));
        File less = write("skip-gt.ogg",
            page(42, 0, 0L, opusHead(312)),
            page(42, 1, 300L, new byte[] {1}));
        assertEquals(0L, OggDuration.durationMsOf(less));
    }

    /**
     * 链式文件：首条流在 256KB 尾窗口之前就结束了，窗口里只有第二条流。
     * 末尾扫描找不到首流末页时必须回退整文件顺序扫描，与客户端播放端算出的时长一致。
     */
    @Test
    public void chainedFirstStreamBeyondTailWindowFallsBackToWholeFileScan() throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(page(42, 0, 0L, opusHead(312)));
        out.write(page(42, 1, 480312L, new byte[] {1}));
        byte[] filler = new byte[200];
        long secondGranule = 4_800_000L;
        for (int seq = 0; seq < 1400; seq++) {
            out.write(page(99, seq, secondGranule += 960L, filler));
        }
        assertTrue("总大小应超过 256KB 尾窗口", out.size() > 256 * 1024 + 1000);
        File file = write("chained.ogg", out.toByteArray());
        // 首流 480312 granule - 312 pre_skip = 480000 样本 @48k = 10 秒
        assertEquals(10_000L, OggDuration.durationMsOf(file));
        assertEquals("共用整文件入口也认首流末页",
            480312L, OggDuration.lastGranuleOf(out.toByteArray()));
    }

    /** 一个版本字节可指定的完整 Ogg 页（1 段 1 包）。 */
    private static byte[] pageVersioned(int serial, int seq, long granule, byte[] packet, int version) {
        byte[] out = new byte[27 + 1 + packet.length];
        out[0] = 'O';
        out[1] = 'g';
        out[2] = 'g';
        out[3] = 'S';
        out[4] = (byte) version;
        out[5] = seq == 0 ? (byte) 0x02 : 0;
        writeLongLe(out, 6, granule);
        writeIntLe(out, 14, serial);
        writeIntLe(out, 18, seq);
        out[26] = 1;
        out[27] = (byte) packet.length;
        System.arraycopy(packet, 0, out, 28, packet.length);
        return TestOggPages.seal(out);
    }

    /** 一个大页：255 段 × 255 字节（页体 65025 字节），版本字节可指定。 */
    private static byte[] bigPageVersioned(int serial, int seq, long granule, int version) {
        int segments = 255;
        int body = 255 * 255;
        byte[] out = new byte[27 + segments + body];
        out[0] = 'O';
        out[1] = 'g';
        out[2] = 'g';
        out[3] = 'S';
        out[4] = (byte) version;
        writeLongLe(out, 6, granule);
        writeIntLe(out, 14, serial);
        writeIntLe(out, 18, seq);
        out[26] = (byte) segments;
        for (int i = 0; i < segments; i++) {
            out[27 + i] = (byte) 255;
        }
        return TestOggPages.seal(out);
    }

    /**
     * 页版本字节不是 0 的页与尾窗口路径同口径：不采信它的 granule。
     * 整份字节扫描（{@link OggDuration#lastGranuleOf}）也要跳过它。
     */
    @Test
    public void nonZeroVersionPageIsIgnoredInWholeBufferScan() throws IOException {
        byte[] data = concat(
            page(42, 0, 0L, opusHead(312)),
            page(42, 1, 480312L, new byte[] {1}),
            pageVersioned(42, 2, 4_800_000L, new byte[] {2}, 1));
        assertEquals(480312L, OggDuration.lastGranuleOf(data));
    }

    /**
     * 整文件回退扫描同样跳过版本字节非 0 的页：尾窗口里全是版本 1 的页（找不到首流有效末页）
     * → 回退整文件扫描 → 首流最后一个有效页是 seq1（480312）→ 10 秒。
     */
    @Test
    public void nonZeroVersionPagesAreIgnoredInWholeFileScan() throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(page(42, 0, 0L, opusHead(312)));
        out.write(page(42, 1, 480312L, new byte[] {1}));
        for (int i = 0; i < 5; i++) {
            out.write(bigPageVersioned(42, 2 + i, 4_800_000L, 1));
        }
        assertTrue("总大小应超过 256KB 尾窗口", out.size() > 256 * 1024);
        File file = write("version.ogg", out.toByteArray());
        assertEquals(10_000L, OggDuration.durationMsOf(file));
    }

    private static byte[] concat(byte[]... pages) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (byte[] page : pages) {
            out.write(page, 0, page.length);
        }
        return out.toByteArray();
    }

    /** 末页 CRC 不对（解码端会跳过它）：往前找有效页，不采信坏页的 granule。 */
    @Test
    public void corruptedLastPageIsIgnored() throws IOException {
        byte[] good = page(42, 0, 0L, opusHead(312));
        byte[] older = page(42, 1, 480312L, new byte[] {1});
        byte[] badTail = page(42, 2, 960312L, new byte[] {2, 3, 4, 5});
        badTail[badTail.length - 1] ^= 0x5A;
        File file = write("bad-tail-crc.ogg", good, older, badTail);
        assertEquals(10_000L, OggDuration.durationMsOf(file));
    }

    /** 29 字节的截断 Vorbis 头与 Opus 同口径：不成立，算不出时长。 */
    @Test
    public void truncatedVorbisHeadDoesNotYieldDuration() throws IOException {
        byte[] shortHead = new byte[29];
        System.arraycopy(vorbisId(44100), 0, shortHead, 0, shortHead.length);
        File file = write("short-vorbis-head.ogg",
            page(7, 0, 0L, shortHead),
            page(7, 1, 220500L, new byte[] {1}));
        assertEquals(0L, OggDuration.durationMsOf(file));
    }

    // ------------------------------------------------------------------ 页链扫描（原 audio.openal.OggPagesTest）

    @Test
    public void readsLastPageGranule() {
        byte[] data = concat(page(7, 0, 1000L, new byte[4]),
            page(7, 1, 3000L, new byte[4]), page(7, 2, 5760L, new byte[4]));
        assertEquals(5760L, OggDuration.lastGranuleOf(data));
    }

    @Test
    public void ignoresNegativeGranuleOnLastPage() {
        // 末页 granule 常常写 -1（"还没定"）：用前一页的，而不是当场变成 -1
        byte[] data = concat(page(7, 0, 4800L, new byte[4]), page(7, 1, -1L, new byte[4]));
        assertEquals(4800L, OggDuration.lastGranuleOf(data));
    }

    @Test
    public void skipsLeadingGarbage() {
        byte[] garbage = "ID3\u0004garbage".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] data = concat(garbage, page(3, 0, 2400L, new byte[4]));
        assertEquals(2400L, OggDuration.lastGranuleOf(data));
    }

    @Test
    public void ignoresOtherLogicalStreams() {
        // 后面串了另一条流（chained）：只认第一条的 serial，否则时长会算到另一首歌上
        byte[] data = concat(page(11, 0, 9600L, new byte[4]), page(12, 0, 999999L, new byte[4]));
        assertEquals(9600L, OggDuration.lastGranuleOf(data));
    }

    @Test
    public void returnsMinusOneWithoutAnyPage() {
        assertEquals(-1L, OggDuration.lastGranuleOf(new byte[0]));
        assertEquals(-1L, OggDuration.lastGranuleOf(
            "not an ogg file".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    }

    @Test
    public void stopsAtTruncatedPage() {
        byte[] first = page(5, 0, 7200L, new byte[4]);
        byte[] second = page(5, 1, 7204L, new byte[40]);
        byte[] truncated = new byte[27 + 1];
        System.arraycopy(second, 0, truncated, 0, truncated.length);
        assertEquals(7200L, OggDuration.lastGranuleOf(concat(first, truncated)));
    }

    @Test
    public void skipsCorruptedCrcPage() {
        byte[] good = page(5, 0, 7200L, new byte[4]);
        byte[] bad = page(5, 1, 9999L, new byte[4]);
        bad[bad.length - 1] ^= 0x5A;
        assertEquals(7200L, OggDuration.lastGranuleOf(concat(good, bad)));
    }
}
