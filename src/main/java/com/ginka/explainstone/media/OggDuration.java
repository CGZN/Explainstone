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
            if (granule <= 0L) {
                return 0L;
            }
            if (first.codec == Codec.OPUS) {
                long samples = granule - first.preSkip;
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
        int packetLength = 0;
        boolean packetEnded = false;
        for (int i = 0; i < segments; i++) {
            int lacing = data[tableStart + i] & 0xFF;
            packetLength += lacing;
            if (lacing < 255) {
                packetEnded = true;
                break;
            }
        }
        if (!packetEnded) {
            return null;
        }
        int bodyStart = tableStart + segments;
        if (bodyStart + packetLength > limit) {
            return null;
        }
        int serial = readIntLe(data, pageStart + 14);
        if (packetLength >= 12 && matches(data, bodyStart, OPUS_MAGIC.length, OPUS_MAGIC)) {
            int preSkip = (data[bodyStart + 10] & 0xFF) | ((data[bodyStart + 11] & 0xFF) << 8);
            return new FirstPage(Codec.OPUS, serial, 0, preSkip);
        }
        if (packetLength >= 16 && data[bodyStart] == 1
            && matches(data, bodyStart + 1, 6, "vorbis".getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
            int rate = readIntLe(data, bodyStart + 12);
            return new FirstPage(Codec.VORBIS, serial, rate, 0);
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
