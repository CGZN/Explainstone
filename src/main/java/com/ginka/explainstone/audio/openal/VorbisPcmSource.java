package com.ginka.explainstone.audio.openal;

import java.io.IOException;

import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.PcmPlaybackScale;
import com.ginka.explainstone.audio.PcmSoftClip;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.audio.TruePeakSource;
import com.ginka.explainstone.audio.jcraft.jogg.Packet;
import com.ginka.explainstone.audio.jcraft.jogg.Page;
import com.ginka.explainstone.audio.jcraft.jogg.StreamState;
import com.ginka.explainstone.audio.jcraft.jogg.SyncState;
import com.ginka.explainstone.audio.jcraft.jorbis.Block;
import com.ginka.explainstone.audio.jcraft.jorbis.Comment;
import com.ginka.explainstone.audio.jcraft.jorbis.DspState;
import com.ginka.explainstone.audio.jcraft.jorbis.Info;

/**
 * 增量式 Ogg Vorbis 解码：一次只产出一块 PCM，不在内存里留整首歌。
 *
 * <p>解码不能交给 MC 的 SoundManager（它只会整文件解码）：一首 5 分钟的曲子要约 53MB，
 * 三个方块三首歌就是 159MB，堆直接见底。
 *
 * <p>线程安全：**不是**线程安全的。只在一个流自己的解码线程（或分析线程）里用。
 */
final class VorbisPcmSource implements PcmSource, TruePeakSource, PcmPlaybackScale {

    /**
     * 量化前的固定余量：原始浮点先除以它再写成 16 位 PCM，{@link OpenAlTrack} 在 AL 增益上乘回它。
     *
     * <p>与 Opus 侧共用 {@link PcmPlaybackScale#HEADROOM_SCALE}（4.0）：3 倍过幅素材在 16 位里保持线性，
     * 超过 3.8 的极端样本由 {@link PcmSoftClip} 的 tanh 拐点兜底。
     */
    static final float PLAYBACK_SCALE = PcmPlaybackScale.HEADROOM_SCALE;

    /** 一次向解码器要的输入字节数。 */
    private static final int INPUT_CHUNK = 4096;
    /**
     * 已解出但还没被取走的样本缓冲。
     *
     * <p>上限依据：JOrbis 单次合成最多 8192 帧，立体声 16bit 就是 32KB；给 128KB 是四倍余量，
     * 不会出现"写不下只好丢样本"（那会造成听感上的爆音，比多占几十 KB 糟得多）。
     */
    private static final int PENDING_CAPACITY = 128 * 1024;

    /**
     * setup 头里单个 codebook 条目数上限。
     *
     * <p>JOrbis 0.0.17 会直接按 24 位字段分配 \u0060new int[entries]\u0060：畸形 setup 头写 0xFFFFFF
     * 就能诱导它一次申请 64MB；多本 codebook 叠加会拖死堆。这里在交给 JOrbis 之前先做边界校验。
     */
    private static final int MAX_CODEBOOK_ENTRIES = 1 << 20;
    /** 全部 codebook 声明条目总数上限（正常素材的实测值在 5 千以内）。 */
    private static final long MAX_TOTAL_CODEBOOK_ENTRIES = 1L << 22;
    /** codebook 维度上限（规范字段是 16 位；0 会让 maptype1_quantvals 失控，过大只是浪费循环）。 */
    private static final int MAX_CODEBOOK_DIM = 1 << 10;
    /** 全部 codebook lookup 量化值总数上限（quantlist 数组元素数）。 */
    private static final long MAX_TOTAL_QUANT_VALUES = 1L << 22;

    /**
     * 注释头里的评论条数上限。
     *
     * <p>0.0.17 的 Comment.unpack 先按声明的条数分配 String[]，再逐条按长度分配数组；畸形注释头
     * 可以把每条长度写成 0、条数写成约 (包长 - 16) / 4（1 MiB 的包就是 26 万条），仅按包长比例
     * 预检挡不住。正常素材只有几条到几十条评论（内嵌大封面也算一条），这里用常数卡住。
     */
    static final int MAX_COMMENT_COUNT = 1024;

    /**
     * 注释头里 vendor 与全部评论内容的总字节上限（按头里声明的字符串字节数累计，不含 4 字节长度字段）。
     *
     * <p>整首曲目上限 32 MiB，8 MiB 足够容纳常见的内嵌大封面（METADATA_BLOCK_PICTURE 的 base64
     * 通常为 1–4 MiB），同时把 JOrbis 逐条 new byte[] / String 的拷贝总量封在常数内。
     */
    static final long MAX_COMMENT_TOTAL_BYTES = 8L * 1024 * 1024;

    private final byte[] ogg;
    private final SyncState syncState = new SyncState();
    private final StreamState streamState = new StreamState();
    private final Page page = new Page();
    private final Packet packet = new Packet();
    private final Info info = new Info();
    private final Comment comment = new Comment();
    private final DspState dspState;
    private final Block block;

    private final byte[] pending = new byte[PENDING_CAPACITY];
    /** 量化前真实浮点峰值（按输出帧累计，允许 > 1）。 */
    private float truePeak;
    private int pendingLength;
    private int pendingRead;

    private int offset;
    private int headerPackets;
    private boolean streamInited;
    private boolean eos;

    private final int channels;
    private final int sampleRate;

    VorbisPcmSource(byte[] ogg) throws IOException {
        if (ogg == null || ogg.length == 0) {
            throw new AudioException(AudioException.Kind.CORRUPT, "空的音频文件");
        }
        this.ogg = ogg;
        this.syncState.init();

        // 先把三个头部包读完，拿到声道数与采样率；之后才能 synthesis_init
        while (headerPackets < 3) {
            if (syncState.pageout(page) == 1) {
                if (!streamInited) {
                    // 必须用首页的 serialno 初始化，否则 pagein 直接返回 -1，一个包都出不来
                    streamState.init(page.serialno());
                    streamInited = true;
                }
                streamState.pagein(page);
                // 内层只取到"三个头都拿到"为止：第 3 个头很可能与首个音频包同页，
                // 继续 packetout 会把那个音频包读出来又丢掉（开头少一个 block，约 46ms）。
                // 剩下的包留给 decodeMore 的 packetout 取。
                while (headerPackets < 3) {
                    int result = streamState.packetout(packet);
                    if (result == 0) {
                        break;
                    }
                    if (result < 0) {
                        throw new AudioException(AudioException.Kind.CORRUPT,
                            "Vorbis 头部包不完整");
                    }
                    checkHeaderPacket(headerPackets);
                    try {
                        if (info.synthesis_headerin(comment, packet) < 0) {
                            throw new AudioException(AudioException.Kind.CORRUPT,
                                "Vorbis 头部包不成立");
                        }
                    } catch (RuntimeException e) {
                        throw new AudioException(AudioException.Kind.CORRUPT,
                            "Vorbis 头部包不成立", e);
                    }
                    headerPackets++;
                }
            } else if (!readMoreInput()) {
                throw new AudioException(AudioException.Kind.CORRUPT,
                    "不是有效的 Ogg Vorbis 文件（头部包不足 3 个）");
            }
        }

        this.dspState = new DspState();
        this.block = new Block(dspState);
        try {
            dspState.synthesis_init(info);
            block.init(dspState);
        } catch (RuntimeException e) {
            throw new AudioException(AudioException.Kind.CORRUPT,
                "Vorbis 解码器初始化失败", e);
        }
        this.channels = info.channels;
        this.sampleRate = info.rate;
        if (channels <= 0 || sampleRate <= 0) {
            throw new AudioException(AudioException.Kind.CORRUPT, "Vorbis 头里的格式不成立");
        }
    }

    @Override
    public int channels() {
        return channels;
    }

    @Override
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * 读一块交错 16bit PCM。
     *
     * @return 实际写入的字节数；{@code -1} 表示流结束
     */
    @Override
    public int read(byte[] out) {
        int written = 0;
        while (written < out.length) {
            if (pendingRead >= pendingLength) {
                pendingRead = 0;
                pendingLength = 0;
                if (!decodeMore()) {
                    break;
                }
            }
            int available = pendingLength - pendingRead;
            int wanted = Math.min(available, out.length - written);
            System.arraycopy(pending, pendingRead, out, written, wanted);
            pendingRead += wanted;
            written += wanted;
        }
        return written == 0 ? -1 : written;
    }

    /** 解到 pending 里至少有一个样本为止；返回 false 表示流结束。 */
    private boolean decodeMore() {
        while (pendingLength == 0) {
            int result = streamState.packetout(packet);
            if (result == 0) {
                if (syncState.pageout(page) == 1) {
                    if (!streamInited) {
                        streamState.init(page.serialno());
                        streamInited = true;
                    }
                    if (page.eos() != 0) {
                        eos = true;
                    }
                    streamState.pagein(page);
                    continue;
                }
                if (eos) {
                    return false;
                }
                if (!readMoreInput()) {
                    return false;
                }
                continue;
            }
            if (result == -1) {
                continue;
            }
            synthesize(packet);
        }
        return true;
    }

    /** 把当前包合成进 pending。写不下就直接停——容量按"单包上限的四倍"给的，正常不会发生。 */
    private void synthesize(Packet dataPacket) {
        try {
            if (block.synthesis(dataPacket) != 0) {
                return;
            }
            // 这个版本的 jorbis 里 Block.synthesis 不负责送进 DspState，必须显式 blockin，
            // 否则 pcmout 永远返回 0（解出 0 字节）
            dspState.synthesis_blockin(block);
            float[][][] pcm = new float[1][][];
            int[] index = new int[channels];
            int samples;
            while ((samples = dspState.synthesis_pcmout(pcm, index)) > 0) {
                int needed = samples * channels * 2;
                if (pendingLength + needed > pending.length) {
                    // 理论上到不了这里；到了也只可能发生在畸形文件上，宁可少解一包也不越界
                    dspState.synthesis_read(samples);
                    break;
                }
                for (int i = 0; i < samples; i++) {
                    for (int channelIndex = 0; channelIndex < channels; channelIndex++) {
                        float sample = pcm[0][channelIndex][index[channelIndex] + i];
                        float magnitude = Math.abs(sample);
                        if (magnitude > truePeak) {
                            truePeak = magnitude;
                        }
                        writeRawSample16(pending, pendingLength, sample);
                        pendingLength += 2;
                    }
                }
                dspState.synthesis_read(samples);
            }
        } catch (RuntimeException e) {
            // 中途撞到坏包：按 PcmSource 约定抛 RuntimeException，上层（ChunkProducer / DecodeAnalyzer）
            // 统一按"这首播完了 / 文件损坏"处理；与 OpusPcmSource 的 IllegalStateException 同口径
            throw new IllegalStateException("Vorbis 解码失败", e);
        }
    }

    // ------------------------------------------------------------------ 头部边界校验

    /**
     * 在把头部包交给 JOrbis 之前先校验结构。
     *
     * <p>0.0.17 的 Comment.unpack / StaticCodeBook.unpack 直接相信头里的 32 位长度与 24 位条目数，
     * 畸形头（几十字节）就能让它按声明去分配 GB 级数组或长时间循环。这里只做边界拒绝，不替代 JOrbis
     * 的解析：合法文件照旧交给它，越界 / 结构不成立的直接按 CORRUPT 拒绝。
     *
     * @param headerIndex 0 = 标识头（type 1）、1 = 注释头（type 3）、2 = setup 头（type 5）
     */
    private void checkHeaderPacket(int headerIndex) throws AudioException {
        byte[] base = packet.packet_base;
        int start = packet.packet;
        int length = packet.bytes;
        if (base == null || start < 0 || length < 0 || start > base.length - length) {
            throw corruptHeader("Vorbis 头部包越界");
        }
        int expectedType = headerIndex * 2 + 1;
        if (length < 7 || (base[start] & 0xFF) != expectedType || !isVorbisMagic(base, start + 1)) {
            throw corruptHeader("Vorbis 头部包类型不成立");
        }
        if (headerIndex == 0 && length < 30) {
            throw corruptHeader("Vorbis 标识头太短");
        }
        if (headerIndex == 1) {
            checkCommentHeader(base, start + 7, start + length);
        } else if (headerIndex == 2) {
            checkSetupHeader(base, start + 7, start + length);
        }
    }

    /**
     * 注释头：vendor / 每条评论的长度都必须落在包内，评论条数不能脱离剩余字节；
     * 条数与总字节还有常数上限（见 {@link #MAX_COMMENT_COUNT} / {@link #MAX_COMMENT_TOTAL_BYTES}），
     * 不让畸形包把 JOrbis 的逐条分配放大到不可控。
     */
    private static void checkCommentHeader(byte[] data, int offset, int end) throws AudioException {
        int pos = offset;
        requireRemaining(pos, 4, end);
        long vendorLength = readU32(data, pos);
        pos += 4;
        if (vendorLength > MAX_COMMENT_TOTAL_BYTES) {
            throw corruptHeader("Vorbis 注释头的注释总字节超过上限");
        }
        if (vendorLength > (long) (end - pos) - 5L) {
            throw corruptHeader("Vorbis 注释头的 vendor 长度越界");
        }
        pos += (int) vendorLength;
        requireRemaining(pos, 5, end);
        long comments = readU32(data, pos);
        pos += 4;
        if (comments > MAX_COMMENT_COUNT) {
            throw corruptHeader("Vorbis 注释头的评论条数超过上限");
        }
        if (comments > (long) (end - pos - 1) / 4L) {
            throw corruptHeader("Vorbis 注释头的评论条数越界");
        }
        long totalBytes = vendorLength;
        for (long i = 0; i < comments; i++) {
            requireRemaining(pos, 4, end);
            long commentLength = readU32(data, pos);
            pos += 4;
            if (commentLength > (long) (end - pos) - 1L) {
                throw corruptHeader("Vorbis 注释头的评论长度越界");
            }
            totalBytes += commentLength;
            if (totalBytes > MAX_COMMENT_TOTAL_BYTES) {
                throw corruptHeader("Vorbis 注释头的注释总字节超过上限");
            }
            pos += (int) commentLength;
        }
        requireRemaining(pos, 1, end);
        if ((data[pos] & 0x01) == 0) {
            throw corruptHeader("Vorbis 注释头缺少 framing 位");
        }
    }

    /**
     * setup 头：先只读 codebook 段（分配全发生在那里），校验 sync、维度、条目数、lookup 类型与
     * 量化表规模；总量超过上限就拒绝。后续 floor / residue / mapping / mode 的字段都不驱动大数组分配，
     * 留给 JOrbis 自己解析。
     */
    private static void checkSetupHeader(byte[] data, int offset, int end) throws AudioException {
        BitCursor bits = new BitCursor(data, offset, end);
        int bookCount = bits.read(8) + 1;
        long totalEntries = 0L;
        long totalQuantValues = 0L;
        for (int book = 0; book < bookCount; book++) {
            if (bits.read(24) != 0x564342) {
                throw corruptHeader("Vorbis setup 头的 codebook 同步字不成立");
            }
            int dim = bits.read(16);
            int entries = bits.read(24);
            if (dim <= 0 || dim > MAX_CODEBOOK_DIM || entries <= 0 || entries > MAX_CODEBOOK_ENTRIES) {
                throw corruptHeader("Vorbis setup 头的 codebook 规模越界");
            }
            totalEntries += entries;
            if (totalEntries > MAX_TOTAL_CODEBOOK_ENTRIES) {
                throw corruptHeader("Vorbis setup 头的 codebook 条目总数越界");
            }
            int ordered = bits.read(1);
            if (ordered == 0) {
                int sparse = bits.read(1);
                for (int i = 0; i < entries; i++) {
                    if (sparse != 0) {
                        int present = bits.read(1);
                        if (present != 0) {
                            bits.read(5);
                        }
                    } else {
                        bits.read(5);
                    }
                }
            } else if (ordered == 1) {
                bits.read(5);
                int filled = 0;
                int iterations = 0;
                while (filled < entries) {
                    if (++iterations > entries + 64) {
                        throw corruptHeader("Vorbis setup 头存在异常长的定长码表");
                    }
                    int count = bits.read(ilog(entries - filled));
                    filled += count;
                    if (filled > entries) {
                        throw corruptHeader("Vorbis setup 头的定长码表越界");
                    }
                }
            } else {
                throw corruptHeader("Vorbis setup 头的 codebook 有序标志不成立");
            }
            int lookupType = bits.read(4);
            if (lookupType > 2) {
                throw corruptHeader("Vorbis setup 头的 codebook lookup 类型不成立");
            }
            if (lookupType != 0) {
                bits.read(32);
                bits.read(32);
                int valueBits = bits.read(4) + 1;
                bits.read(1);
                long quantValues = lookupType == 1
                    ? mapType1QuantValues(entries, dim) : (long) entries * (long) dim;
                if (quantValues <= 0L || quantValues > MAX_TOTAL_QUANT_VALUES) {
                    throw corruptHeader("Vorbis setup 头的量化表规模越界");
                }
                totalQuantValues += quantValues;
                if (totalQuantValues > MAX_TOTAL_QUANT_VALUES) {
                    throw corruptHeader("Vorbis setup 头的量化表总数越界");
                }
                if (!bits.skip(quantValues * (long) valueBits)) {
                    throw corruptHeader("Vorbis setup 头不完整");
                }
            }
        }
    }

    private static long mapType1QuantValues(int entries, int dim) throws AudioException {
        long vals = (long) Math.floor(Math.pow(entries, 1.0D / dim));
        if (vals < 1L) {
            vals = 1L;
        }
        for (int attempt = 0; attempt < 64; attempt++) {
            long low = powCapped(vals, dim);
            long high = powCapped(vals + 1L, dim);
            if (low <= entries && high > entries) {
                return vals;
            }
            if (low > entries) {
                vals--;
            } else {
                vals++;
            }
            if (vals <= 0L) {
                throw corruptHeader("Vorbis setup 头无法推出量化表大小");
            }
        }
        throw corruptHeader("Vorbis setup 头无法推出量化表大小");
    }

    private static long powCapped(long base, int exponent) {
        long result = 1L;
        for (int i = 0; i < exponent; i++) {
            if (base != 0L && result > Long.MAX_VALUE / base) {
                return Long.MAX_VALUE;
            }
            result *= base;
            if (result > (1L << 40)) {
                return 1L << 40;
            }
        }
        return result;
    }

    private static int ilog(int value) {
        int bits = 0;
        while (value > 0) {
            bits++;
            value >>>= 1;
        }
        return bits;
    }

    private static void requireRemaining(int pos, int needed, int end) throws AudioException {
        if (pos > end || needed < 0 || needed > end - pos) {
            throw corruptHeader("Vorbis 头部包不完整");
        }
    }

    private static long readU32(byte[] data, int offset) {
        return (data[offset] & 0xFFL)
            | ((data[offset + 1] & 0xFFL) << 8)
            | ((data[offset + 2] & 0xFFL) << 16)
            | ((data[offset + 3] & 0xFFL) << 24);
    }

    private static boolean isVorbisMagic(byte[] data, int offset) {
        return data[offset] == 'v' && data[offset + 1] == 'o' && data[offset + 2] == 'r'
            && data[offset + 3] == 'b' && data[offset + 4] == 'i' && data[offset + 5] == 's';
    }

    private static AudioException corruptHeader(String message) {
        return new AudioException(AudioException.Kind.CORRUPT, message);
    }

    /** Vorbis 位流（LSB-first）的最小只读游标，只用于头部边界预检。 */
    private static final class BitCursor {
        private final byte[] data;
        private final int endBit;
        private long bit;

        BitCursor(byte[] data, int startByte, int endByte) {
            this.data = data;
            this.endBit = endByte * 8;
            this.bit = (long) startByte * 8L;
        }

        /** 读 {@code bits} 位（最多 32 位，与 jogg Buffer.read 的上限一致）；越界直接按 CORRUPT 拒绝。 */
        int read(int bits) throws AudioException {
            if (bits < 0 || bits > 32 || bit + bits > endBit) {
                throw corruptHeader("Vorbis setup 头不完整");
            }
            int value = 0;
            for (int i = 0; i < bits; i++) {
                int b = (data[(int) (bit >> 3)] >> (int) (bit & 7)) & 1;
                value |= b << i;
                bit++;
            }
            return value;
        }

        /** 跳过 {@code count} 位；越界返回 false。 */
        boolean skip(long count) {
            if (count < 0L || bit + count > endBit) {
                return false;
            }
            bit += count;
            return true;
        }
    }

    /** 从输入数组里再喂一块给 SyncState。返回 false = 文件已读完。 */
    private boolean readMoreInput() {
        if (offset >= ogg.length) {
            return false;
        }
        int index = syncState.buffer(INPUT_CHUNK);
        int length = Math.min(INPUT_CHUNK, ogg.length - offset);
        System.arraycopy(ogg, offset, syncState.data, index, length);
        offset += length;
        syncState.wrote(length);
        return true;
    }

    /** 没有原生资源要还；字节数组跟着这个对象一起被回收。 */
    @Override
    public void close() {
        // 故意留空
    }

    /** 把原始浮点样本经固定余量 + 软限幅 + 16 位量化写入（包内单测直接断言）。 */
    static void writeRawSample16(byte[] out, int offset, float raw) {
        PcmSoftClip.writeSample16(out, offset, raw / PLAYBACK_SCALE);
    }

    @Override
    public float truePeak() {
        return truePeak;
    }

    @Override
    public float playbackScale() {
        return PLAYBACK_SCALE;
    }
}
