package com.ginka.explainstone.media;

/**
 * Ogg 页 CRC 的共用实现（RFC 3533：多项式 0x04C11DB7，初值 0，校验和字段按 0 参与，低字节在前）。
 *
 * <p>探针（{@link OggCodec}）、时长解析（{@link OggDuration}）与顺序回退扫描共用这一份查表实现：
 * 逐位循环对 6 MB 的 Opus 文件要做几千万次迭代，每次打开都被拖长；规则只写一处，
 * 两处口径也不会漂移。
 */
final class OggCrc {

    /** 256 项查表：{@code TABLE[i]} 是字节 i 在最高位时 8 次移位后的余数。 */
    private static final int[] TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int crc = i << 24;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
            }
            TABLE[i] = crc;
        }
    }

    private OggCrc() {
    }

    /** 喂进一个字节（只取低 8 位）。 */
    static int update(int crc, int b) {
        return (crc << 8) ^ TABLE[((crc >>> 24) ^ (b & 0xFF)) & 0xFF];
    }

    /** 喂进一段字节。 */
    static int update(int crc, byte[] data, int offset, int length) {
        for (int i = 0; i < length; i++) {
            crc = update(crc, data[offset + i]);
        }
        return crc;
    }

    /**
     * 校验一个完整 Ogg 页的 CRC：页数据必须完整落在 {@code data} 里，页内校验和字段（22..25）
     * 按 0 参与，与页上存下的校验和（小端）比对。
     */
    static boolean matches(byte[] data, int pageStart, int pageLength) {
        if (data == null || pageStart < 0 || pageLength < 27 || pageStart + pageLength > data.length) {
            return false;
        }
        int stored = (data[pageStart + 22] & 0xFF)
            | ((data[pageStart + 23] & 0xFF) << 8)
            | ((data[pageStart + 24] & 0xFF) << 16)
            | ((data[pageStart + 25] & 0xFF) << 24);
        int crc = 0;
        for (int i = 0; i < pageLength; i++) {
            crc = update(crc, i >= 22 && i < 26 ? 0 : data[pageStart + i]);
        }
        return crc == stored;
    }
}
