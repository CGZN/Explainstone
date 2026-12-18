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

    /** 一页测试用的完整 Vorbis 标识头（30 字节）：2 声道、44100 Hz、块大小 256/2048、framing=1。 */
    public static byte[] vorbisHead() {
        return vorbisHead(2, 44100);
    }

    /** 按给定声道数与采样率造一个合法的 30 字节 Vorbis 标识头。 */
    public static byte[] vorbisHead(int channels, int sampleRate) {
        byte[] head = new byte[30];
        head[0] = 1;
        byte[] magic = "vorbis".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, head, 1, magic.length);
        head[11] = (byte) channels;
        head[12] = (byte) sampleRate;
        head[13] = (byte) (sampleRate >>> 8);
        head[14] = (byte) (sampleRate >>> 16);
        head[15] = (byte) (sampleRate >>> 24);
        head[28] = (byte) 0xB8; // blocksize_0=8 (256), blocksize_1=11 (2048)
        head[29] = 1;           // framing
        return head;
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
