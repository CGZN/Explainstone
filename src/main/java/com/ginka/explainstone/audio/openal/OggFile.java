package com.ginka.explainstone.audio.openal;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggDuration;
import com.ginka.explainstone.media.OpusHeadInfo;
import com.ginka.explainstone.media.VorbisHeadInfo;
import com.ginka.explainstone.audio.jcraft.jogg.Packet;
import com.ginka.explainstone.audio.jcraft.jogg.Page;
import com.ginka.explainstone.audio.jcraft.jogg.StreamState;
import com.ginka.explainstone.audio.jcraft.jogg.SyncState;

/**
 * 一个 Ogg 文件：读进内存，认出编码，并能反复开出解码流。
 *
 * <p><b>为什么整个读进内存</b>：Ogg 本来就是顺序读的流，少了随机读盘的抖动；
 * 一首约 3–6MB，而真正致命的是 PCM（0.7.x 的 53MB/首），这个取舍写在 5.6。
 *
 * <p><b>只做容器与分派，不做解码</b>：这样加一种编码只是多一个 {@link PcmSource} 实现，
 * 播放与"量时长"两条路都不用改。
 *
 * <p><b>线程</b>：{@link #open} 会整文件读盘、解容器并在 Opus 时扫一次末页 granule；播放路径
 * 把它放在后台（{@code AsyncAudioBackend#prepareTrack}），只在主线程用
 * {@link #newStream()} 建解码器，不在主线程重读文件或重扫 granule。
 */
public final class OggFile {

    /** 判定编码时要喂进去的字节数；够读过头几页。 */
    private static final int PROBE_CHUNK = 4096;

    private final byte[] bytes;
    private final Codec codec;
    private final int channels;
    private final int sampleRate;
    /**
     * Opus 的末页 granule（打开时算一次，之后每次开流复用）；非 Opus / 读不出为 {@code -1}。
     * 算一次就够：每开一路 Opus 解码流都整文件扫 granule 会在起播前多读一遍盘。
     */
    private final long opusGranule;

    private OggFile(byte[] bytes, Codec codec, int channels, int sampleRate, long opusGranule) {
        this.bytes = bytes;
        this.codec = codec;
        this.channels = channels;
        this.sampleRate = sampleRate;
        this.opusGranule = opusGranule;
    }

    /**
     * 读文件、认编码、读出格式。
     *
     * @throws AudioException {@code CORRUPT}（不是 Ogg / 头部不成立）、{@code UNSUPPORTED}（认得出编码但解不了，
     *                        例如多声道 Opus、Vorbis 头版本过新）、{@code IO}（读不到盘）
     */
    public static OggFile open(File file) throws IOException {
        // **先看长度再读**：正常一首 3–6MB，但一份被换掉 / 手改 / 拷错的文件可能是几个 GB，
        // `readAllBytes` 会直接 OOM，而这条路在客户端主线程上——OOM 就是崩游戏。
        // 上限与上传同一个常量（{@link TransferLimits#MAX_TRACK_BYTES}），不要各写一份。
        long declared = file.length();
        if (declared > TransferLimits.MAX_TRACK_BYTES) {
            // 用 UNSUPPORTED 而不是 CORRUPT：前者上层"安静跳过、不删文件"，后者会让缓存校验
            // 删掉重下——对这种文件重下还是同一个超大文件。
            throw new AudioException(AudioException.Kind.UNSUPPORTED,
                "音频文件超过单曲上限（" + (TransferLimits.MAX_TRACK_BYTES >> 20) + " MiB）："
                    + file.getName() + "（" + declared + " 字节）");
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file.toPath());
        } catch (IOException e) {
            throw new AudioException(AudioException.Kind.IO,
                "读不到音频文件：" + file.getName(), e);
        }
        if (bytes.length == 0) {
            throw new AudioException(AudioException.Kind.CORRUPT, "空的音频文件：" + file.getName());
        }
        Codec codec = detect(bytes, file.getName());
        // Opus 的末页 granule 在这里（后台打开线程）只扫一次；之后探针与每次开流都复用，不在主线程重扫
        long granule = codec == Codec.OPUS ? OggDuration.lastGranuleOf(bytes) : -1L;
        // 开一路只为了问"什么格式"：Vorbis 读三个头部包，Opus 读两个，都只解头部
        PcmSource probe = newStream(bytes, codec, granule);
        try {
            return new OggFile(bytes, codec, probe.channels(), probe.sampleRate(), granule);
        } finally {
            probe.close();
        }
    }

    public Codec codec() {
        return codec;
    }

    public int channels() {
        return channels;
    }

    public int sampleRate() {
        return sampleRate;
    }

    /** 新开一路从头开始的解码流。每次播放、每次分析各开一路，互不影响。 */
    public PcmSource newStream() throws IOException {
        return newStream(bytes, codec, opusGranule);
    }

    /** 按编码分派解码器。加一种编码只动这里与 {@link Codec}。 */
    private static PcmSource newStream(byte[] bytes, Codec codec, long opusGranule) throws IOException {
        switch (codec) {
            case VORBIS:
                return new VorbisPcmSource(bytes);
            case OPUS:
                return new OpusPcmSource(bytes, opusGranule);
            default:
                throw new AudioException(AudioException.Kind.UNSUPPORTED,
                    "这一版还不支持 " + codec + " 解码");
        }
    }

    /**
     * 读第一个包（标识头）判断编码。
     *
     * <p>走 jogg 的页/包层而不是在字节里搜字符串：Ogg 允许前置垃圾、也允许流里混多条逻辑流，
     * 搜索法会在这些文件上认错。认不出就报 {@code CORRUPT}——那是真的坏了。
     */
    static Codec detect(byte[] ogg, String name) throws AudioException {
        SyncState sync = new SyncState();
        sync.init();
        StreamState stream = new StreamState();
        Page page = new Page();
        Packet packet = new Packet();
        boolean inited = false;
        int offset = 0;

        while (true) {
            int got = sync.pageout(page);
            if (got == 1) {
                if (!inited) {
                    // 必须用首页的 serialno 初始化，否则 pagein 直接返回 -1，一个包都出不来
                    stream.init(page.serialno());
                    inited = true;
                }
                stream.pagein(page);
                if (stream.packetout(packet) == 1) {
                    return codecOf(packet, name);
                }
                continue;
            }
            // 0 = 还需要更多字节；-1 = 这一页校验失败（空洞）。两种都继续往后喂，
            // 只要文件读完了还没有包，就是真的坏了——别因为一页坏了把整份文件判死。
            if (offset >= ogg.length) {
                throw new AudioException(AudioException.Kind.CORRUPT,
                    "不是有效的 Ogg 文件（找不到第一个数据包）：" + name);
            }
            int index = sync.buffer(PROBE_CHUNK);
            int length = Math.min(PROBE_CHUNK, ogg.length - offset);
            System.arraycopy(ogg, offset, sync.data, index, length);
            offset += length;
            sync.wrote(length);
        }
    }

    private static Codec codecOf(Packet packet, String name) throws AudioException {
        byte[] base = packet.packet_base;
        int start = packet.packet;
        int length = packet.bytes;
        if (base == null || start < 0 || length <= 0 || start + length > base.length) {
            throw new AudioException(AudioException.Kind.CORRUPT, "第一个数据包不成立：" + name);
        }
        if (matches(base, start, length, "OpusHead")) {
            // 与媒体层探针 / 时长解析共用同一套 OpusHead 校验（长度、版本、声道、family）；
            // 不合格的按解码异常类别抛出，不再先认成 OPUS 再在别处失败
            OpusHeadInfo info = OpusHeadInfo.parse(base, start, length);
            if (info.isValid()) {
                return Codec.OPUS;
            }
            throw OpusHead.errorOf(info);
        }
        // Vorbis 的标识头：与探针 / 时长解析共用完整 30 字节校验；不合格按解码异常类别抛出
        if (base[start] == 1
            && matches(base, start + 1, length - 1, "vorbis")) {
            VorbisHeadInfo info = VorbisHeadInfo.parse(base, start, length);
            if (info.isValid()) {
                return Codec.VORBIS;
            }
            throw errorOfVorbis(info);
        }
        throw new AudioException(AudioException.Kind.UNSUPPORTED,
            "认不出这种 Ogg 编码（不是 Vorbis，也不是 Opus）：" + name);
    }

    /** 把共用 Vorbis 校验的结论翻译成解码层的异常类别（{@code CORRUPT} / {@code UNSUPPORTED}）。 */
    private static AudioException errorOfVorbis(VorbisHeadInfo info) {
        switch (info.problem()) {
            case TOO_SHORT:
                return new AudioException(AudioException.Kind.CORRUPT, "Vorbis 标识头太短");
            case NOT_VORBIS:
                return new AudioException(AudioException.Kind.CORRUPT, "第一个包不是 Vorbis 标识头");
            case VERSION_TOO_NEW:
                return new AudioException(AudioException.Kind.UNSUPPORTED,
                    "这份 Vorbis 用的头版本本版不认识（只认 0）");
            case ZERO_CHANNELS:
                return new AudioException(AudioException.Kind.CORRUPT, "Vorbis 头里的声道数是 0");
            case BAD_SAMPLE_RATE:
                return new AudioException(AudioException.Kind.CORRUPT, "Vorbis 头里的采样率不是正数");
            case BAD_BLOCKSIZE:
                return new AudioException(AudioException.Kind.CORRUPT, "Vorbis 头里的块大小不成立");
            case BAD_FRAMING:
                return new AudioException(AudioException.Kind.CORRUPT, "Vorbis 标识头缺少 framing 位");
            default:
                return new AudioException(AudioException.Kind.CORRUPT, "Vorbis 标识头不成立");
        }
    }

    private static boolean matches(byte[] data, int offset, int length, String signature) {
        if (length < signature.length()) {
            return false;
        }
        for (int i = 0; i < signature.length(); i++) {
            if (data[offset + i] != signature.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
