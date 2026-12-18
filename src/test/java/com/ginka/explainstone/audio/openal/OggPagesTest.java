package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import com.ginka.explainstone.media.TestOggPages;

/**
 * Ogg 页链扫描：只要能可靠回答"末页 granulepos 是多少"。
 *
 * <p>这是 Opus 曲末裁剪的依据，也是将来做页索引的基础。用**手工构造的页**测，
 * 不依赖真文件——真文件只能证明"这一首对"，证明不了 granule = -1、垃圾前缀这些分支。
 */
public class OggPagesTest {

    private static final int HEADER = 27;

    /** 造一页：一个 4 字节的小包，body 长度写进 lacing 表。 */
    private static byte[] page(long granule, int serial, int bodyLength) {
        byte[] data = new byte[HEADER + 1 + bodyLength];
        data[0] = 'O';
        data[1] = 'g';
        data[2] = 'g';
        data[3] = 'S';
        data[4] = 0; // version
        data[5] = 0; // header type
        for (int i = 0; i < 8; i++) {
            data[6 + i] = (byte) ((granule >>> (8 * i)) & 0xFF);
        }
        for (int i = 0; i < 4; i++) {
            data[14 + i] = (byte) ((serial >>> (8 * i)) & 0xFF);
        }
        data[26] = 1; // 一个 lacing 值
        data[27] = (byte) bodyLength;
        return TestOggPages.seal(data);
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        byte[] out = new byte[length];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }

    @Test
    public void readsLastPageGranule() {
        byte[] data = concat(page(1000L, 7, 4), page(3000L, 7, 4), page(5760L, 7, 4));
        assertEquals(5760L, OggPages.lastGranule(data));
    }

    @Test
    public void ignoresNegativeGranuleOnLastPage() {
        // 末页 granule 常常写 -1（"还没定"）：用前一页的，而不是当场变成 -1
        byte[] data = concat(page(4800L, 7, 4), page(-1L, 7, 4));
        assertEquals(4800L, OggPages.lastGranule(data));
    }

    @Test
    public void skipsLeadingGarbage() {
        byte[] garbage = "ID3\u0004garbage".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] data = concat(garbage, page(2400L, 3, 4));
        assertEquals(2400L, OggPages.lastGranule(data));
    }

    @Test
    public void ignoresOtherLogicalStreams() {
        // 后面串了另一条流（chained）：只认第一条的 serial，否则时长会算到另一首歌上
        byte[] data = concat(page(9600L, 11, 4), page(999999L, 12, 4));
        assertEquals(9600L, OggPages.lastGranule(data));
    }

    @Test
    public void returnsMinusOneWithoutAnyPage() {
        assertEquals(-1L, OggPages.lastGranule(new byte[0]));
        assertEquals(-1L, OggPages.lastGranule("not an ogg file".getBytes()));
    }

    @Test
    public void stopsAtTruncatedPage() {
        byte[] first = page(7200L, 5, 4);
        byte[] second = page(7204L, 5, 40);
        byte[] truncated = new byte[HEADER + 1];
        System.arraycopy(second, 0, truncated, 0, truncated.length);
        assertEquals(7200L, OggPages.lastGranule(concat(first, truncated)));
    }

    @Test
    public void skipsCorruptedCrcPage() {
        byte[] good = page(7200L, 5, 4);
        byte[] bad = page(9999L, 5, 4);
        bad[bad.length - 1] ^= 0x5A;
        assertEquals(7200L, OggPages.lastGranule(concat(good, bad)));
    }
}
