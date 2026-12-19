package com.ginka.explainstone.media;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 只读**前 8 KB**、手写解析第一个 Ogg 页，判断里面装的是 Vorbis 还是 Opus。
 *
 * <p><b>为什么不用 jogg</b>：专用服不保证有 jorbis（那是客户端侧的库），而服务端现在也要给目录标 codec。
 * 这里只需要"第一页的第一个包开头是什么"，手写 30 行比拖一个解码库进来划算得多，也不会把
 * {@code audio/} 那一层拉进服务端的类路径。
 *
 * <p><b>为什么不搜字符串</b>：在字节里搜 {@code OpusHead} 会把"某个 Vorbis Comment 里恰好写了这几个字"
 * 的文件认错。所以走页结构：{@code OggS} → 段表 → 第一个包的起点，再比对标识头。
 * 首页还要校验 Ogg 页 CRC（与解码端 jogg 同口径）；OpusHead 的长度 / 版本 / 声道 / mapping family
 * 用 {@link OpusHeadInfo} 统一校验，Vorbis 标识头的完整 30 字节用 {@link VorbisHeadInfo} 统一校验
 * （与 {@code OggDuration}、客户端解码器同一份规则）。
 *
 * <p>读不全、页结构不成立、CRC 不对或认不出标识头，一律返回 {@link Codec#UNKNOWN}——**这不是错误**，
 * 只表示"这个文件我不认识"，调用方照老样子处理（不隐藏、不谎报是 Opus）。
 */
public final class OggCodec {

    /** 探测读多少字节：第一页（含标识头）远小于这个数，8KB 够几十个页头了。 */
    public static final int PROBE_BYTES = 8192;

    private static final byte[] OGG_MAGIC = {'O', 'g', 'g', 'S'};
    private static final byte[] OPUS_MAGIC = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'};

    private OggCodec() {
    }

    /**
     * 一次页头探测的结论。
     *
     * <p><b>为什么要单独一个类型</b>：{@link #detect(File)} 把"文件读不到"与"页头里没有
     * Vorbis / Opus"都压成 {@link Codec#UNKNOWN}。可这两件事对调用方的意义正好相反：
     * 前者**判不了**（磁盘抖动、杀软锁文件），后者是**确定不合格**。
     * 投放口登记要拿这条结论拒收文件，就必须分得清这两者——否则一次读盘失败就会把好歌踢出曲库。
     */
    public static final class Head {

        /** 按页结构判出的编码；认不出 = {@link Codec#UNKNOWN}。 */
        public final Codec codec;

        /** 文件读到了没有：{@code false} = 文件不在 / 读不动，**不能据此说它不是音频**。 */
        public final boolean readable;

        Head(Codec codec, boolean readable) {
            this.codec = codec == null ? Codec.UNKNOWN : codec;
            this.readable = readable;
        }

        /** 读不到文件时的结论：既没有编码，也说不了"是不是音频"。 */
        static Head unreadable() {
            return new Head(Codec.UNKNOWN, false);
        }
    }

    /** 读文件头判定编码；读不到、文件不存在都返回 {@link Codec#UNKNOWN}。 */
    public static Codec detect(File file) {
        return probe(file).codec;
    }

    /**
     * 探一份文件的页头：既要判编码，也要说清**是不是读到了**。
     *
     * <p>与 {@link #detect(File)} 的判定完全同一套规则，区别只在"读不到"时多给一句话：
     * {@link Head#readable} 为 {@code false}，调用方据此**不下结论**。
     */
    public static Head probe(File file) {
        if (file == null || !file.isFile()) {
            return Head.unreadable();
        }
        byte[] head = new byte[PROBE_BYTES];
        int length = 0;
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            while (length < head.length) {
                int got = in.read(head, length, head.length - length);
                if (got <= 0) {
                    break;
                }
                length += got;
            }
        } catch (IOException e) {
            // 读不动 ≠ 不是音频：这一条交给调用方"判不了"那条路
            return Head.unreadable();
        } finally {
            closeQuietly(in);
        }
        return new Head(detect(head, length), true);
    }

    /**
     * 从一段字节里判定编码。纯函数，可单测。
     *
     * @param data   缓冲区
     * @param length 有效长度（可以小于 {@code data.length}）
     */
    public static Codec detect(byte[] data, int length) {
        if (data == null || length < 28) {
            return Codec.UNKNOWN;
        }
        int pageStart = indexOfMagic(data, length);
        if (pageStart < 0) {
            return Codec.UNKNOWN;
        }
        // 页头 27 字节必须整段落在缓冲区内：indexOfMagic 只保证魔数那 4 字节在，
        // 文件开头带垃圾、把页头推到缓冲区末尾时，下面按页头取字节就会越界。
        if (pageStart + 27 > length) {
            return Codec.UNKNOWN;
        }
        // 页头 27 字节 + 段表。version 必须是 0（RFC 3533），别的值说明这不是我们认识的 Ogg
        if (data[pageStart + 4] != 0) {
            return Codec.UNKNOWN;
        }
        // **这一页若标着 "continued"（header type 的 0x01 位），页内第一个"包"其实是上一页
        // 续下来的片段**：按段表算出来的长度只是那半截，从它切出来的字节不是标识头。
        // 头部包（BOS 页）按规范不会被拆页，所以这种页不必猜——直接判认不出。
        if ((data[pageStart + 5] & 0x01) != 0) {
            return Codec.UNKNOWN;
        }
        int segments = data[pageStart + 26] & 0xFF;
        int tableStart = pageStart + 27;
        if (segments == 0 || tableStart + segments > length) {
            return Codec.UNKNOWN;
        }
        int bodyBytes = 0;
        for (int i = 0; i < segments; i++) {
            bodyBytes += data[tableStart + i] & 0xFF;
        }
        int pageLength = 27 + segments + bodyBytes;
        if (pageStart + pageLength > length) {
            // 首页都没读全（含 CRC 字段）：没法验 CRC，也不能拿半页去认标识头
            return Codec.UNKNOWN;
        }
        if (!crcMatches(data, pageStart, pageLength)) {
            // 与解码端 jogg 同口径：CRC 不对的页不是有效页
            return Codec.UNKNOWN;
        }
        int packetLength = 0;
        for (int i = 0; i < segments; i++) {
            int lacing = data[tableStart + i] & 0xFF;
            packetLength += lacing;
            if (lacing < 255) {
                // 第一个包在本页内结束：标识头必然是完整的一个包（头部包不会被拆页）
                int bodyStart = tableStart + segments;
                return identify(data, bodyStart, packetLength);
            }
        }
        // 整页的段全是 255：第一个包跨页了，要么是畸形文件，要么不是我们关心的容器
        return Codec.UNKNOWN;
    }

    private static Codec identify(byte[] data, int offset, int length) {
        if (matches(data, offset, length, OPUS_MAGIC)) {
            // 与时长解析、解码器共用同一套 OpusHead 校验（长度、版本、声道、mapping family）
            return OpusHeadInfo.parse(data, offset, length).isValid()
                ? Codec.OPUS : Codec.UNKNOWN;
        }
        // Vorbis 标识头：与时长解析 / 解码入口共用完整 30 字节校验（版本 / 声道 / 采样率 / 块大小 / framing）
        if (length >= 7 && data[offset] == 1
            && matches(data, offset + 1, length - 1, "vorbis")) {
            return VorbisHeadInfo.parse(data, offset, length).isValid()
                ? Codec.VORBIS : Codec.UNKNOWN;
        }
        return Codec.UNKNOWN;
    }

    /**
     * 校验一个完整 Ogg 页的 CRC（与时长解析、顺序回退共用 {@link OggCrc} 的查表实现）。
     *
     * <p>页数据必须完整落在 {@code data} 里；{@code pageStart + pageLength} 不越界。
     */
    static boolean crcMatches(byte[] data, int pageStart, int pageLength) {
        return OggCrc.matches(data, pageStart, pageLength);
    }

    /** 找第一个 {@code OggS}：允许前面有垃圾（与解码层的容忍度一致），但只在前 4 字节之后找。 */
    private static int indexOfMagic(byte[] data, int length) {
        for (int i = 0; i + OGG_MAGIC.length <= length; i++) {
            if (data[i] == OGG_MAGIC[0] && data[i + 1] == OGG_MAGIC[1]
                && data[i + 2] == OGG_MAGIC[2] && data[i + 3] == OGG_MAGIC[3]) {
                return i;
            }
        }
        return -1;
    }

    private static boolean matches(byte[] data, int offset, int length, byte[] signature) {
        return matches(data, offset, length, signature, signature.length);
    }

    private static boolean matches(byte[] data, int offset, int length, String signature) {
        return matches(data, offset, length, signature.getBytes(java.nio.charset.StandardCharsets.US_ASCII),
            signature.length());
    }

    private static boolean matches(byte[] data, int offset, int length, byte[] signature, int count) {
        if (length < count || offset + count > data.length) {
            return false;
        }
        for (int i = 0; i < count; i++) {
            if (data[offset + i] != signature[i]) {
                return false;
            }
        }
        return true;
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // 只读探测，关不掉也不影响结论
            }
        }
    }
}
