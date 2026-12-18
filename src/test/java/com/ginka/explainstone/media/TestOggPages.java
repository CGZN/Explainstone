package com.ginka.explainstone.media;

/**
 * 单测用的 Ogg 页 CRC 封口（RFC 3533：多项式 0x04C11DB7，初值 0，校验和字段按 0 参与，低字节在前）。
 *
 * <p>与生产代码里的实现各写一份：测试侧自己算 CRC，才能独立验证探针/时长解析的校验没有写反。
 */
public final class TestOggPages {

    private TestOggPages() {
    }

    /** 把整个数组当成一页封口。 */
    public static byte[] seal(byte[] page) {
        return seal(page, page.length);
    }

    /** 只对前 {@code pageLength} 字节（一页）计算并写入 22..25 字节的校验和。 */
    public static byte[] seal(byte[] page, int pageLength) {
        page[22] = 0;
        page[23] = 0;
        page[24] = 0;
        page[25] = 0;
        int crc = 0;
        for (int i = 0; i < pageLength; i++) {
            crc ^= (page[i] & 0xFF) << 24;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
            }
        }
        page[22] = (byte) (crc & 0xFF);
        page[23] = (byte) ((crc >>> 8) & 0xFF);
        page[24] = (byte) ((crc >>> 16) & 0xFF);
        page[25] = (byte) ((crc >>> 24) & 0xFF);
        return page;
    }
}
