package com.ginka.explainstone.media;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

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
        return out;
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
}
