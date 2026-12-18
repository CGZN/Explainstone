package com.ginka.explainstone.media;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * 服务端直接从 Ogg 页头算曲目时长——**不解码音频、不信任客户端上报**。
 *
 * <p>时长只需要两处头部信息：
 * <ul>
 *   <li>第一页的标识头：Vorbis 的采样率（{@code \x01vorbis} 标识头第 12–15 字节），
 *       或 Opus 的 pre-skip（{@code OpusHead} 第 10–11 字节，Opus granule 固定按 48 kHz 计）；</li>
 *   <li>同一逻辑流（serialno 相同）最后一页的 granulepos：Vorbis 是 PCM 样本总数，
 *       Opus 是 48 kHz 样本总数（减去 pre-skip 才是可听样本）。</li>
 * </ul>
 * 这些都是容器页头，不需要 JOrbis / Concentus；前 8 KB + 末尾 256 KB 各读一次即可。
 * 末尾窗口找不到首条流的末页（链式文件）时回退整文件顺序扫描，规则与播放端共用
 * {@link #lastGranuleOf(byte[])}；首页与识别的页都校验 CRC，OpusHead / Vorbis 标识头分别用
 * {@link OpusHeadInfo} / {@link VorbisHeadInfo} 与探针 / 解码器同一套校验。
 * 读不出、页结构不成立或 granule 缺失时返回 0（时长保持未知；客户端上报只在方块自己的
 * 时间轴上兜底，不写全局索引），不抛异常。
 *
 * <p>为什么要它：`REPORT_DURATION` 来自客户端，任何站在 48 格内的玩家都能把任意曲目
 * 持久写成 30 分钟；服务端既然手上就有 `store/&lt;id&gt;.ogg`，时长就该由磁盘上的字节决定。
 *
 * <p>纯 `java.io`，不引用 Minecraft，可直接单测。
 */
public final class OggDuration {

    /** Ogg 页头固定部分：capture(4) + version(1) + type(1) + granule(8) + serial(4) + seq(4) + crc(4) + segments(1)。 */
    private static final int HEADER_BYTES = 27;
    /** 第一页（含标识头）不会超过 8 KB，与 {@link OggCodec#PROBE_BYTES} 一致。 */
    private static final int HEAD_BYTES = OggCodec.PROBE_BYTES;
    /** 末尾读取窗口：Ogg 单页最大 27 + 255 + 255×255 = 65307 字节，256 KB 足以覆盖最后一页及回退页。 */
    private static final int TAIL_BYTES = 256 * 1024;
    /** Opus 的 granule 一律按 48 kHz 计（RFC 7845），与 OpusHead 里的输入采样率无关。 */
    private static final long OPUS_GRANULE_RATE = 48000L;

    private static final byte[] OGG_MAGIC = {'O', 'g', 'g', 'S'};
    private static final byte[] OPUS_MAGIC = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'};

    /** 第一页解析出的、算时长需要的字段。 */
    private static final class FirstPage {
        final Codec codec;
        final int serial;
        final int sampleRate;
        final int preSkip;

        FirstPage(Codec codec, int serial, int sampleRate, int preSkip) {
            this.codec = codec;
            this.serial = serial;
            this.sampleRate = sampleRate;
            this.preSkip = preSkip;
        }
    }

    private OggDuration() {
    }

    /**
     * 文件对应的曲目时长（毫秒，已按 {@link TrackEntry#clampDuration} 夹进 1 秒–30 分钟）。
     *
     * @return 0 = 读不出 / 不是能识别时长信息的 Vorbis 或 Opus 文件
     */
    public static long durationMsOf(File file) {
        if (file == null || !file.isFile()) {
            return 0L;
        }
        long length = file.length();
        if (length < HEADER_BYTES + 1L) {
            return 0L;
        }
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            byte[] head = new byte[(int) Math.min(length, HEAD_BYTES)];
            raf.seek(0L);
            raf.readFully(head);
            FirstPage first = parseFirstPage(head, head.length);
            if (first == null) {
                return 0L;
            }
            byte[] tail = new byte[(int) Math.min(length, TAIL_BYTES)];
            raf.seek(length - tail.length);
            raf.readFully(tail);
            long granule = lastGranule(tail, tail.length, first.serial);
            if (granule < 0L) {
                // 末尾窗口里没有首条流的末页（链式文件的首流在 256 KB 前就结束了，窗口里只有第二流）：
                // 顺序回退到整文件扫描，规则与播放端 OpusPcmSource 的 lastGranule 一致。
                granule = lastGranuleOfFile(raf, length);
            }
            if (granule <= 0L) {
                return 0L;
            }
            if (first.codec == Codec.OPUS) {
                long samples = opusAudibleSamples(granule, first.preSkip);
                if (samples <= 0L) {
                    return 0L;
                }
                return clamp(scaleByRate(samples, OPUS_GRANULE_RATE));
            }
            if (first.codec == Codec.VORBIS) {
                if (first.sampleRate <= 0) {
                    return 0L;
                }
                return clamp(scaleByRate(granule, first.sampleRate));
            }
            return 0L;
        } catch (IOException e) {
            // 读不了就当未知（返回 0）：调用方不得把客户端上报写进全局索引；探测失败不该让上传/扫描失败
            return 0L;
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                    // 只读探测，关不掉不影响结论
                }
            }
        }
    }

    /**
     * Opus 可听样本数（每声道，48 kHz granule）：末页 granule 减 pre-skip。
     *
     * <p>**服务端时长解析与客户端 {@code OpusPcmSource} 的曲末裁剪共用这一条算式**，
     * 免得两边对"有效样本总数"各写一份（读不出 / 非正数返回 -1）。
     */
    public static long opusAudibleSamples(long granule, int preSkip) {
        if (granule <= 0L) {
            return -1L;
        }
        long samples = granule - preSkip;
        return samples > 0L ? samples : -1L;
    }

    /**
     * 整份字节里**首条逻辑流**最后一个有效页的 granule（客户端播放端 / 服务端回退共用）。
     *
     * <p>规则：从第一个 {@code OggS} 确定 serial，
     * 只认这条流；granule 为 -1 的页跳过；跳过别的 serial（chained 文件）；页体超出数据的截断页
     * 不采信（它的 granule 可能是"解码器声称的总数"，但没有对应音频）。
     *
     * @return 找不到返回 {@code -1}
     */
    public static long lastGranuleOf(byte[] data) {
        if (data == null || data.length < HEADER_BYTES) {
            return -1L;
        }
        int position = 0;
        int streamSerial = 0;
        boolean serialKnown = false;
        long granule = -1L;
        while (position + HEADER_BYTES <= data.length) {
            int start = indexOfMagic(data, position);
            if (start < 0 || start + HEADER_BYTES > data.length) {
                break;
            }
            if (data[start + 4] != 0) {
                // 版本字节不是 0 的页不是本格式的有效页（与尾窗路径同口径）：它的 granule 不采信
                position = start + OGG_MAGIC.length;
                continue;
            }
            int segments = data[start + 26] & 0xFF;
            int lacingStart = start + HEADER_BYTES;
            int bodyStart = lacingStart + segments;
            if (bodyStart > data.length) {
                break;
            }
            int bodyBytes = 0;
            for (int i = 0; i < segments; i++) {
                bodyBytes += data[lacingStart + i] & 0xFF;
            }
            if (bodyStart + bodyBytes > data.length) {
                break;
            }
            int next = bodyStart + bodyBytes;
            if (next <= start) {
                break;
            }
            if (!OggCodec.crcMatches(data, start, HEADER_BYTES + segments + bodyBytes)) {
                // 与解码端同口径：CRC 不对的页跳过，它的 granule 也不采信
                position = next;
                continue;
            }
            int serial = readIntLe(data, start + 14);
            if (!serialKnown) {
                streamSerial = serial;
                serialKnown = true;
            }
            long pageGranule = readLongLe(data, start + 6);
            if (serial == streamSerial && pageGranule >= 0L) {
                granule = pageGranule;
            }
            position = next;
        }
        return granule;
    }

    private static int indexOfMagic(byte[] data, int from) {
        for (int i = Math.max(0, from); i + OGG_MAGIC.length <= data.length; i++) {
            if (matches(data, i, OGG_MAGIC.length, OGG_MAGIC)) {
                return i;
            }
        }
        return -1;
    }

    /** 顺序扫描文件末尾窗口找不到时用：与 {@link #lastGranuleOf(byte[])} 同一规则，不整份读进内存。 */
    private static long lastGranuleOfFile(RandomAccessFile raf, long length) throws IOException {
        raf.seek(0L);
        Reader reader = new Reader(raf);
        int streamSerial = 0;
        boolean serialKnown = false;
        long granule = -1L;
        long position = 0L;
        while (position + HEADER_BYTES <= length) {
            long start = reader.findMagic();
            if (start < 0L || start + HEADER_BYTES > length) {
                break;
            }
            byte[] header = new byte[23];
            if (!reader.readFully(header, 23)) {
                break;
            }
            // header[0]=version, [1]=type, [2..9]=granule,
            // [10..13]=serial, [14..17]=seq, [18..21]=crc, [22]=segments
            int segments = header[22] & 0xFF;
            byte[] lacing = new byte[segments];
            if (!reader.readFully(lacing, segments)) {
                break;
            }
            int crc = OggCrc.update(0, OGG_MAGIC, 0, OGG_MAGIC.length);
            for (int i = 0; i < header.length; i++) {
                // 校验和字段（页内 22..25 = header[18..21]）按 0 参与
                crc = OggCrc.update(crc, i >= 18 && i < 22 ? 0 : header[i]);
            }
            crc = OggCrc.update(crc, lacing, 0, lacing.length);
            int bodyBytes = 0;
            for (int i = 0; i < segments; i++) {
                bodyBytes += lacing[i] & 0xFF;
            }
            if (header[0] != 0) {
                // 版本字节不是 0 的页不是本格式的有效页（与尾窗路径同口径）：跳过页体、不采信 granule
                int[] ignoredCrc = new int[1];
                long skippedBytes = reader.skipAndCrc(bodyBytes, 0, ignoredCrc);
                if (skippedBytes < bodyBytes) {
                    break;
                }
                position = start + HEADER_BYTES + (long) segments + bodyBytes;
                continue;
            }
            int[] crcOut = new int[1];
            long skipped = reader.skipAndCrc(bodyBytes, crc, crcOut);
            long next = start + HEADER_BYTES + (long) segments + bodyBytes;
            if (skipped < bodyBytes) {
                // 最后一页被截断：不采信它的 granule
                break;
            }
            int storedCrc = (header[18] & 0xFF)
                | ((header[19] & 0xFF) << 8)
                | ((header[20] & 0xFF) << 16)
                | ((header[21] & 0xFF) << 24);
            if (crcOut[0] != storedCrc) {
                position = next;
                continue;
            }
            int serial = (header[10] & 0xFF)
                | ((header[11] & 0xFF) << 8)
                | ((header[12] & 0xFF) << 16)
                | ((header[13] & 0xFF) << 24);
            if (!serialKnown) {
                streamSerial = serial;
                serialKnown = true;
            }
            long pageGranule = 0L;
            for (int i = 9; i >= 2; i--) {
                pageGranule = (pageGranule << 8) | (header[i] & 0xFFL);
            }
            if (serial == streamSerial && pageGranule >= 0L) {
                granule = pageGranule;
            }
            position = next;
        }
        return granule;
    }

    /** 顺序读文件的 64KB 缓冲器（只在 {@link #lastGranuleOfFile} 里用）。 */
    private static final class Reader {
        private final RandomAccessFile raf;
        private final byte[] buf = new byte[64 * 1024];
        private int index;
        private int length;
        private long cursor;

        Reader(RandomAccessFile raf) {
            this.raf = raf;
        }

        private boolean fill() throws IOException {
            if (index < length) {
                return true;
            }
            length = 0;
            index = 0;
            int got = raf.read(buf, 0, buf.length);
            if (got <= 0) {
                return false;
            }
            length = got;
            return true;
        }

        int readUnsignedByte() throws IOException {
            if (!fill()) {
                return -1;
            }
            int value = buf[index++] & 0xFF;
            cursor++;
            return value;
        }

        boolean readFully(byte[] dst, int count) throws IOException {
            int done = 0;
            while (done < count) {
                if (!fill()) {
                    return false;
                }
                int take = Math.min(count - done, length - index);
                System.arraycopy(buf, index, dst, done, take);
                index += take;
                cursor += take;
                done += take;
            }
            return true;
        }

        long skipAndCrc(long count, int crc, int[] outCrc) throws IOException {
            long remaining = count;
            while (remaining > 0L) {
                if (!fill()) {
                    break;
                }
                int take = (int) Math.min(remaining, (long) (length - index));
                crc = OggCrc.update(crc, buf, index, take);
                index += take;
                cursor += take;
                remaining -= take;
            }
            outCrc[0] = crc;
            return count - remaining;
        }

        /** 从当前游标起找下一个 OggS 魔数，返回页起始偏移（当前游标停在魔数之后）。 */
        long findMagic() throws IOException {
            int matched = 0;
            while (true) {
                int b = readUnsignedByte();
                if (b < 0) {
                    return -1L;
                }
                if (matched == 0) {
                    if (b == 'O') {
                        matched = 1;
                    }
                } else if (matched == 1 || matched == 2) {
                    if (b == 'g') {
                        matched++;
                    } else if (b == 'O') {
                        matched = 1;
                    } else {
                        matched = 0;
                    }
                } else {
                    if (b == 'S') {
                        return cursor - 4L;
                    }
                    if (b == 'O') {
                        matched = 1;
                    } else {
                        matched = 0;
                    }
                }
            }
        }
    }

    private static long clamp(long ms) {
        if (ms <= 0L) {
            return 0L;
        }
        return TrackEntry.clampDuration(ms);
    }

    /** 样本数 → 毫秒，先做整除避免 `samples * 1000` 在 64 位上溢出。 */
    private static long scaleByRate(long samples, long rate) {
        if (samples <= 0L || rate <= 0L) {
            return 0L;
        }
        long wholeSeconds = samples / rate;
        long remainder = samples % rate;
        if (wholeSeconds > TrackEntry.MAX_DURATION_MS / 1000L + 1L) {
            // 明显超过上限：交给 clamp 截到 30 分钟，不必继续算乘法
            return TrackEntry.MAX_DURATION_MS;
        }
        return wholeSeconds * 1000L + remainder * 1000L / rate;
    }

    /** 解析第一页：与 {@link OggCodec#detect} 同一套页结构校验，并取出 serial / 采样率或 pre-skip。 */
    private static FirstPage parseFirstPage(byte[] data, int length) {
        if (data == null || length < HEADER_BYTES + 1) {
            return null;
        }
        int pageStart = -1;
        int limit = Math.min(length, data.length);
        for (int i = 0; i + OGG_MAGIC.length <= limit; i++) {
            if (matches(data, i, OGG_MAGIC.length, OGG_MAGIC)) {
                pageStart = i;
                break;
            }
        }
        if (pageStart < 0 || pageStart + HEADER_BYTES > limit) {
            return null;
        }
        if (data[pageStart + 4] != 0) {
            return null;
        }
        // 与 OggCodec 一致：头部包（BOS 页）不会跨页；标了 continued 的第一页不算有效标识头
        if ((data[pageStart + 5] & 0x01) != 0) {
            return null;
        }
        int segments = data[pageStart + 26] & 0xFF;
        if (segments == 0) {
            return null;
        }
        int tableStart = pageStart + HEADER_BYTES;
        if (tableStart + segments > limit) {
            return null;
        }
        int bodyBytes = 0;
        int packetLength = 0;
        boolean packetEnded = false;
        for (int i = 0; i < segments; i++) {
            int lacing = data[tableStart + i] & 0xFF;
            bodyBytes += lacing;
            if (!packetEnded) {
                packetLength += lacing;
                if (lacing < 255) {
                    packetEnded = true;
                }
            }
        }
        if (!packetEnded) {
            return null;
        }
        int pageLength = HEADER_BYTES + segments + bodyBytes;
        if (pageStart + pageLength > limit) {
            return null;
        }
        if (!OggCodec.crcMatches(data, pageStart, pageLength)) {
            // 与探针 / 解码端同口径：首页 CRC 不对不是有效页
            return null;
        }
        int bodyStart = tableStart + segments;
        if (bodyStart + packetLength > limit) {
            return null;
        }
        int serial = readIntLe(data, pageStart + 14);
        if (packetLength >= OPUS_MAGIC.length
            && matches(data, bodyStart, OPUS_MAGIC.length, OPUS_MAGIC)) {
            // 与 OggCodec / 解码器共用同一套 OpusHead 校验（长度、版本、声道、family）
            OpusHeadInfo info = OpusHeadInfo.parse(data, bodyStart, packetLength);
            if (info.isValid()) {
                return new FirstPage(Codec.OPUS, serial, 0, info.preSkip());
            }
        }
        // 与 OggCodec / 解码器共用完整 30 字节 Vorbis 标识头校验（版本 / 声道 / 采样率 / 块大小 / framing）
        VorbisHeadInfo vorbis = VorbisHeadInfo.parse(data, bodyStart, packetLength);
        if (vorbis.isValid()) {
            return new FirstPage(Codec.VORBIS, serial, vorbis.sampleRate(), 0);
        }
        return null;
    }

    /**
     * 末尾窗口里最后一个**完整**页（同一 serial、granule ≥ 0）的 granulepos。
     *
     * <p>从后往前找候选 `OggS` 并验证页结构：截断的尾页（包体超出文件）跳过、granule 为 -1
     * （"还没定"）跳过、别的逻辑流（chained 文件）跳过，只认第一条流。
     */
    private static long lastGranule(byte[] data, int length, int serial) {
        int from = Math.min(length, data.length) - OGG_MAGIC.length;
        while (from >= 0) {
            int start = lastIndexOfMagic(data, from);
            if (start < 0) {
                return -1L;
            }
            from = start - 1;
            if (start + HEADER_BYTES > length) {
                continue;
            }
            if (data[start + 4] != 0) {
                continue;
            }
            int segments = data[start + 26] & 0xFF;
            int lacingStart = start + HEADER_BYTES;
            int bodyStart = lacingStart + segments;
            if (bodyStart > length) {
                continue;
            }
            int bodyBytes = 0;
            for (int i = 0; i < segments; i++) {
                bodyBytes += data[lacingStart + i] & 0xFF;
            }
            if (bodyStart + bodyBytes > length) {
                // 最后一页被截断：它的 granule 可能是"解码器声称的总数"，但包里没有对应音频
                continue;
            }
            if (!OggCodec.crcMatches(data, start, HEADER_BYTES + segments + bodyBytes)) {
                // 与解码端 jogg 同口径：CRC 不对的页不是有效页，往前找
                continue;
            }
            if (readIntLe(data, start + 14) != serial) {
                continue;
            }
            long granule = readLongLe(data, start + 6);
            if (granule >= 0L) {
                return granule;
            }
        }
        return -1L;
    }

    private static int lastIndexOfMagic(byte[] data, int from) {
        int i = Math.min(from, data.length - OGG_MAGIC.length);
        for (; i >= 0; i--) {
            if (matches(data, i, OGG_MAGIC.length, OGG_MAGIC)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean matches(byte[] data, int offset, int count, byte[] signature) {
        if (count < 0 || offset < 0 || offset + count > data.length) {
            return false;
        }
        for (int i = 0; i < count; i++) {
            if (data[offset + i] != signature[i]) {
                return false;
            }
        }
        return true;
    }

    private static int readIntLe(byte[] data, int offset) {
        if (offset < 0 || offset + 4 > data.length) {
            return 0;
        }
        return (data[offset] & 0xFF)
            | ((data[offset + 1] & 0xFF) << 8)
            | ((data[offset + 2] & 0xFF) << 16)
            | ((data[offset + 3] & 0xFF) << 24);
    }

    private static long readLongLe(byte[] data, int offset) {
        if (offset < 0 || offset + 8 > data.length) {
            return -1L;
        }
        long value = 0L;
        for (int i = 7; i >= 0; i--) {
            value = (value << 8) | (data[offset + i] & 0xFFL);
        }
        return value;
    }
}
