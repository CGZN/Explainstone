package com.ginka.explainstone.audio.openal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.ginka.explainstone.media.TestOggPages;

/**
 * AUD-M 系列单测用的 Ogg 页拼装工具：把一个包按 RFC 3533 切成若干页（必要时跨页），
 * 以及拆页 / 改页序号后重新封 CRC。只给测试用，不进主代码。
 */
final class AuditEOggPages {

    private AuditEOggPages() {
    }

    /** 把整段数据按 Ogg 页拆开（夹具都是首页从 0 开始、页页相接）。 */
    static List<byte[]> splitPages(byte[] data) {
        List<byte[]> pages = new ArrayList<byte[]>();
        int pos = 0;
        while (pos + 27 <= data.length
            && data[pos] == 'O' && data[pos + 1] == 'g' && data[pos + 2] == 'g' && data[pos + 3] == 'S') {
            int segments = data[pos + 26] & 0xFF;
            int bodyBytes = 0;
            for (int i = 0; i < segments; i++) {
                bodyBytes += data[pos + 27 + i] & 0xFF;
            }
            int pageLength = 27 + segments + bodyBytes;
            if (pos + pageLength > data.length) {
                break;
            }
            pages.add(Arrays.copyOfRange(data, pos, pos + pageLength));
            pos += pageLength;
        }
        return pages;
    }

    /** 页里的 serialno（小端，位于页头 14..17）。 */
    static int serialOf(byte[] page) {
        return (page[14] & 0xFF) | ((page[15] & 0xFF) << 8)
            | ((page[16] & 0xFF) << 16) | ((page[17] & 0xFF) << 24);
    }

    /** 页里的页序号（小端，位于页头 18..21）。 */
    static int sequenceOf(byte[] page) {
        return (page[18] & 0xFF) | ((page[19] & 0xFF) << 8)
            | ((page[20] & 0xFF) << 16) | ((page[21] & 0xFF) << 24);
    }

    /** 复制一页、改掉页序号并重新封 CRC。 */
    static byte[] withSequence(byte[] page, int seq) {
        byte[] copy = page.clone();
        copy[18] = (byte) (seq & 0xFF);
        copy[19] = (byte) ((seq >>> 8) & 0xFF);
        copy[20] = (byte) ((seq >>> 16) & 0xFF);
        copy[21] = (byte) ((seq >>> 24) & 0xFF);
        return TestOggPages.seal(copy);
    }

    /**
     * 把一个完整包切成若干 Ogg 页。
     *
     * @param firstFlags   首页的 header type（新包起始页为 0）
     * @param finalGranule 包结束那一页的 granulepos（中间页写 -1）
     */
    static List<byte[]> packetPages(byte[] packet, int serial, int firstSeq, int firstFlags,
            long finalGranule) {
        // 段表：每 255 字节一段，余数一段（整除时补 0 段作为包结束标记）
        byte[] lacing = new byte[packet.length / 255 + 1];
        int remaining = packet.length;
        int index = 0;
        while (remaining >= 255) {
            lacing[index++] = (byte) 255;
            remaining -= 255;
        }
        lacing[index] = (byte) remaining;
        int lacingCount = index + 1;

        List<byte[]> pages = new ArrayList<byte[]>();
        int lacingIndex = 0;
        int bodyIndex = 0;
        int seq = firstSeq;
        boolean first = true;
        while (lacingIndex < lacingCount) {
            int segCount = Math.min(255, lacingCount - lacingIndex);
            int bodyLength = 0;
            for (int i = 0; i < segCount; i++) {
                bodyLength += lacing[lacingIndex + i] & 0xFF;
            }
            boolean last = lacingIndex + segCount == lacingCount;
            int flags = first ? firstFlags : (firstFlags | 0x01);
            long granule = last ? finalGranule : -1L;
            pages.add(page(flags, granule, serial, seq++, packet, bodyIndex, bodyLength,
                lacing, lacingIndex, segCount));
            bodyIndex += bodyLength;
            lacingIndex += segCount;
            first = false;
        }
        return pages;
    }

    /** 手工拼一页并封 CRC。 */
    static byte[] page(int flags, long granule, int serial, int seq, byte[] body, int bodyOffset,
            int bodyLength, byte[] lacing, int lacingOffset, int segCount) {
        byte[] out = new byte[27 + segCount + bodyLength];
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
            out[18 + i] = (byte) (seq >>> (8 * i));
        }
        out[26] = (byte) segCount;
        System.arraycopy(lacing, lacingOffset, out, 27, segCount);
        System.arraycopy(body, bodyOffset, out, 27 + segCount, bodyLength);
        return TestOggPages.seal(out);
    }

    static byte[] concat(List<byte[]> chunks) {
        int length = 0;
        for (byte[] chunk : chunks) {
            length += chunk.length;
        }
        byte[] out = new byte[length];
        int offset = 0;
        for (byte[] chunk : chunks) {
            System.arraycopy(chunk, 0, out, offset, chunk.length);
            offset += chunk.length;
        }
        return out;
    }
}
