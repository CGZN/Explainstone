package com.ginka.explainstone.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link OggCrc} 的查表实现与逐位定义逐字节等价（分段更新、整页校验、边界输入）。
 */
public class OggCrcTest {

    private static byte[] sample(int length) {
        byte[] data = new byte[length];
        for (int i = 0; i < length; i++) {
            data[i] = (byte) (i * 31 + 7);
        }
        return data;
    }

    /** 独立的逐位参考实现（RFC 3533 多项式 0x04C11DB7，初值 0）。 */
    private static int bitwise(int crc, byte[] data) {
        for (int i = 0; i < data.length; i++) {
            crc ^= (data[i] & 0xFF) << 24;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
            }
        }
        return crc;
    }

    @Test
    public void tableUpdateMatchesBitwiseReferenceAcrossLengths() {
        int[] lengths = {0, 1, 2, 17, 250, 65536};
        for (int i = 0; i < lengths.length; i++) {
            byte[] data = sample(lengths[i]);
            assertEquals("长度 " + lengths[i], bitwise(0, data),
                OggCrc.update(0, data, 0, data.length));
        }
    }

    @Test
    public void splitUpdatesEqualOneFullUpdate() {
        byte[] data = sample(1000);
        int whole = OggCrc.update(0, data, 0, data.length);

        int crc = 0;
        int[] step = {1, 3, 16, 100, 200, 680};
        int offset = 0;
        for (int i = 0; i < step.length; i++) {
            crc = OggCrc.update(crc, data, offset, step[i]);
            offset += step[i];
        }
        crc = OggCrc.update(crc, data, offset, data.length - offset);
        assertEquals(whole, crc);

        // 逐字节入口与批量入口口径一致
        int single = 0;
        for (int i = 0; i < data.length; i++) {
            single = OggCrc.update(single, data[i]);
        }
        assertEquals(whole, single);
    }

    @Test
    public void matchesAcceptsSealedPageAndRejectsBitFlip() {
        byte[] page = sample(37);
        TestOggPages.seal(page);
        assertTrue(OggCrc.matches(page, 0, page.length));
        assertTrue(OggCodec.crcMatches(page, 0, page.length));

        page[10] ^= 0x01;
        assertFalse("改一个字节后校验应失败", OggCrc.matches(page, 0, page.length));
        assertFalse(OggCodec.crcMatches(page, 0, page.length));
    }

    @Test
    public void matchesSupportsOffsetAndRejectsInvalidBounds() {
        byte[] page = sample(37);
        TestOggPages.seal(page);
        byte[] buffer = new byte[page.length + 9];
        System.arraycopy(page, 0, buffer, 5, page.length);
        assertTrue(OggCrc.matches(buffer, 5, page.length));
        assertFalse("偏移错一位就不该匹配", OggCrc.matches(buffer, 4, page.length));

        assertFalse(OggCrc.matches(null, 0, 27));
        assertFalse(OggCrc.matches(page, -1, page.length));
        assertFalse(OggCrc.matches(page, 0, 26));
        assertFalse(OggCrc.matches(page, 1, page.length));
        assertFalse(OggCrc.matches(page, 0, page.length + 1));
    }
}
