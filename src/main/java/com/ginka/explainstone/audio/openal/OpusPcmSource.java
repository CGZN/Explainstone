package com.ginka.explainstone.audio.openal;

import java.io.IOException;

import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.PcmPlaybackScale;
import com.ginka.explainstone.audio.PcmSoftClip;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.audio.TruePeakSource;
import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.media.OggDuration;
import com.ginka.explainstone.audio.jcraft.jogg.Packet;
import com.ginka.explainstone.audio.jcraft.jogg.Page;
import com.ginka.explainstone.audio.jcraft.jogg.StreamState;
import com.ginka.explainstone.audio.jcraft.jogg.SyncState;

import org.concentus.OpusDecoder;
import org.concentus.OpusException;

/**
 * 增量式 Ogg Opus 解码：一次只产出一块 PCM，和 {@link VorbisPcmSource} 同一副骨架。
 *
 * <p>容器仍归 jogg（页 / 包），包交给 Concentus（纯 Java，无 JNI）。两边各管一半：
 * jogg 只负责"把包取出来"，Concentus 只负责"把包解成样本"。
 *
 * <p>三个必须算对的地方（算错了听感才暴露，见 PLAN §4.6 的音频约定）：
 * <ul>
 *   <li><b>pre_skip</b>——OpusHead 声明开头要丢多少个样本，那是编码器的预热，不是音乐。</li>
 *   <li><b>末页 granulepos</b>——它才是总样本数。解码器会把最后一包解满（往往多出几十毫秒的静音），
 *       不按 granule 裁掉，曲末就会"咔"一声或者拖一条尾巴。</li>
 *   <li><b>输出率恒为 48k</b>——Opus 的解码输出与源文件采样率无关，一律 48 kHz；
 *       OpusHead 里那个 input sample rate 只是"当初录/编码时是多少"，别拿去用。</li>
 * </ul>
 *
 * <p>线程安全：**不是**。一个实例只在一个解码线程（或分析线程）里用。
 */
final class OpusPcmSource implements PcmSource, TruePeakSource, PcmPlaybackScale {

    /** Opus 解码的固定输出率。 */
    static final int SAMPLE_RATE = 48000;

    /**
     * 量化前的固定余量：原始浮点先除以它再写成 16 位 PCM，{@link OpenAlTrack} 在 AL 增益上乘回它。
     *
     * <p>与 Vorbis 侧共用 {@link PcmPlaybackScale#HEADROOM_SCALE}（4.0）：3 倍过幅素材在 16 位里保持线性，
     * 超过 3.8 的极端样本由 {@link PcmSoftClip} 的 tanh 拐点兜底。
     */
    static final float PLAYBACK_SCALE = PcmPlaybackScale.HEADROOM_SCALE;

    /** 一包最长 120ms，即 {@code 0.12 * 48000 = 5760} 帧。Concentus 要求这个上限。 */
    static final int MAX_FRAME_SAMPLES = 5760;

    /** 一次向解码线程要的输入字节数。 */
    private static final int INPUT_CHUNK = 4096;

    /** 已解出但还没被取走的样本缓冲：单包上限（5760 帧立体声 16bit = 23KB）的两倍多。 */
    private static final int PENDING_CAPACITY = 64 * 1024;

    /**
     * OpusTags 包的长度上限：与整文件单曲上限同源（{@link TransferLimits#MAX_TRACK_BYTES}）。
     *
     * <p>合法的大标签（内嵌大封面等）可以让 OpusTags 远大于 4 MiB，只要整份文件仍在单曲上限内；
     * 给 OpusTags 单独定一个更小的阈值会把这类文件在分析与播放两条路上都判成 CORRUPT。
     *
     * <p>这个检查发生在 jogg 已经把整包拼好之后（包缓冲已经按页大小分配），这里只作与整文件
     * 上限同口径的兜底，不承担“防畸形文件分配巨量内存”的职责——那由 {@code OggFile.open}
     * 读盘前的文件长度检查负责。
     */
    private static final long MAX_TAGS_BYTES = TransferLimits.MAX_TRACK_BYTES;

    private final byte[] ogg;
    private final SyncState syncState = new SyncState();
    private final StreamState streamState = new StreamState();
    private final Page page = new Page();
    private final Packet packet = new Packet();

    private final OpusDecoder decoder;
    private final int channels;
    private final int preSkip;

    /** 总样本数（每声道），由末页 granulepos 减去 pre_skip 得来；{@code -1} = 不知道，不裁尾。 */
    private final long totalSamples;

    private final float[] frameFloat;
    private final byte[] pending = new byte[PENDING_CAPACITY];
    /** 量化前真实浮点峰值（按输出帧累计，允许 > 1）。 */
    private float truePeak;
    private int pendingLength;
    private int pendingRead;

    private int offset;
    private int headerPackets;
    private int preSkipRemaining;
    private long emittedFrames;
    private boolean streamInited;
    private boolean eos;

    /**
     * @param totalGranule 先算好的末页 granule（由 {@code OggFile.open} 在后台经
     *                     {@link OggDuration#lastGranuleOf(byte[])} 算一次并传进来，不再每次开流全文件扫描）
     */
    OpusPcmSource(byte[] ogg, long totalGranule) throws IOException {
        if (ogg == null || ogg.length == 0) {
            throw new AudioException(AudioException.Kind.CORRUPT, "空的音频文件");
        }
        this.ogg = ogg;
        this.syncState.init();

        OpusHead head = readHeaders();

        this.channels = head.channels();
        this.preSkip = head.preSkip();
        this.preSkipRemaining = head.preSkip();
        this.frameFloat = new float[MAX_FRAME_SAMPLES * channels];
        try {
            this.decoder = new OpusDecoder(SAMPLE_RATE, channels);
        } catch (OpusException e) {
            // 声道数不成立才会到这里（1/2 已在 OpusHead 里卡过），文件层面的问题
            throw new AudioException(AudioException.Kind.CORRUPT,
                "Opus 解码器起不来（" + channels + " 声道）：" + e, e);
        }

        // 与登记 / 时长解析共用 OggDuration 的算式（granule - pre_skip）；读不出保持 -1（不裁尾）
        this.totalSamples = OggDuration.opusAudibleSamples(totalGranule, preSkip);
    }

    /** 读出 OpusHead 与 OpusTags 两个头部包，返回头里的格式信息。 */
    private OpusHead readHeaders() throws IOException {
        OpusHead head = null;
        while (headerPackets < 2) {
            if (syncState.pageout(page) == 1) {
                if (!streamInited) {
                    // 必须用首页的 serialno 初始化，否则 pagein 直接返回 -1，一个包都出不来
                    streamState.init(page.serialno());
                    streamInited = true;
                }
                streamState.pagein(page);
                while (headerPackets < 2) {
                    int result = streamState.packetout(packet);
                    if (result == 0) {
                        break;
                    }
                    if (result < 0) {
                        continue;
                    }
                    if (headerPackets == 0) {
                        head = OpusHead.parse(packet.packet_base, packet.packet, packet.bytes);
                    } else {
                        checkTags();
                    }
                    headerPackets++;
                }
            } else if (!readMoreInput()) {
                throw new AudioException(AudioException.Kind.CORRUPT,
                    "不是有效的 Ogg Opus 文件（头部包不足 2 个）");
            }
        }
        return head;
    }

    /** 第二个包按规范必须是 {@code OpusTags}。不解析它的内容，只确认它不是音频包。 */
    private void checkTags() throws AudioException {
        byte[] base = packet.packet_base;
        int start = packet.packet;
        int length = packet.bytes;
        if (base == null || start < 0 || length < 8 || start + length > base.length
            || length > MAX_TAGS_BYTES) {
            throw new AudioException(AudioException.Kind.CORRUPT, "Opus 的第二个包不是 OpusTags");
        }
        for (int i = 0; i < 8; i++) {
            if (base[start + i] != "OpusTags".charAt(i)) {
                throw new AudioException(AudioException.Kind.CORRUPT, "Opus 的第二个包不是 OpusTags");
            }
        }
    }

    @Override
    public int channels() {
        return channels;
    }

    @Override
    public int sampleRate() {
        return SAMPLE_RATE;
    }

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

    /** 解到 pending 里至少有一个样本为止；返回 false 表示流结束（含已按 granule 裁完）。 */
    private boolean decodeMore() {
        while (pendingLength == 0) {
            if (isDrained()) {
                return false;
            }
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
            if (result < 0) {
                continue;
            }
            decodePacket();
        }
        return true;
    }

    /** 已经吐够了 granule 声明的样本数。 */
    private boolean isDrained() {
        return totalSamples >= 0L && emittedFrames >= totalSamples;
    }

    private void decodePacket() {
        int length = packet.bytes;
        if (length <= 0) {
            // 空包（DTX / 丢包占位）不是错误，跳过；解码器喂 0 字节会抛
            return;
        }
        int samples;
        try {
            samples = decoder.decodeFloat(packet.packet_base, packet.packet, length,
                frameFloat, 0, MAX_FRAME_SAMPLES, false);
        } catch (OpusException e) {
            // 中途撞到坏包：按接口约定抛 RuntimeException，上层当"这首播完了"处理
            throw new IllegalStateException("Opus 解码失败（第 " + emittedFrames + " 帧处）", e);
        } catch (IllegalArgumentException e) {
            // decodeFloat 对非法参数或库内 OPUS_BAD_ARG 抛 IAE：同样归为流损坏，
            // 让 ChunkProducer / DecodeAnalyzer 统一按 RuntimeException 兜住
            throw new IllegalStateException("Opus 解码参数错误（第 " + emittedFrames + " 帧处）", e);
        } catch (AssertionError e) {
            // Concentus 用的 Inlines.OpusAssert 抛 AssertionError（Error 不是 Exception）：畸形包
            // 触发内部断言时转成 RuntimeException，让播放线程、曲目分析（只 catch Exception）等
            // 所有调用方都按"文件损坏"处理，而不是漏出 Error 把各自线程打死/留下卡住的队列项。
            throw new IllegalStateException("Opus 解码器内部断言失败（第 " + emittedFrames + " 帧处）", e);
        }
        if (samples <= 0) {
            return;
        }

        int startFrame = 0;
        if (preSkipRemaining > 0) {
            int drop = Math.min(preSkipRemaining, samples);
            preSkipRemaining -= drop;
            startFrame = drop;
        }
        int frames = samples - startFrame;
        if (frames <= 0) {
            return;
        }
        if (totalSamples >= 0L) {
            long left = totalSamples - emittedFrames;
            if (left <= 0L) {
                return;
            }
            if (frames > left) {
                frames = (int) left;
            }
        }

        int frameBytes = channels * 2;
        int needed = frames * frameBytes;
        if (pendingLength + needed > pending.length) {
            // 只可能发生在畸形文件上（单包上限已经算过）；宁可少解几十毫秒，也不越界
            frames = (pending.length - pendingLength) / frameBytes;
            if (frames <= 0) {
                return;
            }
        }
        int sourceIndex = startFrame * channels;
        for (int i = 0; i < frames * channels; i++) {
            float raw = frameFloat[sourceIndex + i];
            float magnitude = Math.abs(raw);
            if (magnitude > truePeak) {
                truePeak = magnitude;
            }
            writeRawSample16(pending, pendingLength, raw);
            pendingLength += 2;
        }
        emittedFrames += frames;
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

    /** 解码器是纯 Java 对象，没有原生资源；字节数组跟着这个对象一起被回收。 */
    @Override
    public void close() {
        // 故意留空
    }

    /** 供测试断言用：totalSamples 是否算出来了（{@code -1} = 末页 granule 不可用）。 */
    long totalSamples() {
        return totalSamples;
    }

    int preSkip() {
        return preSkip;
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
