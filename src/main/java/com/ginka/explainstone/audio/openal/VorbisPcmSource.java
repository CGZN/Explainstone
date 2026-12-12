package com.ginka.explainstone.audio.openal;

import java.io.IOException;

import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.PcmSource;
import com.jcraft.jogg.Packet;
import com.jcraft.jogg.Page;
import com.jcraft.jogg.StreamState;
import com.jcraft.jogg.SyncState;
import com.jcraft.jorbis.Block;
import com.jcraft.jorbis.Comment;
import com.jcraft.jorbis.DspState;
import com.jcraft.jorbis.Info;

/**
 * 增量式 Ogg Vorbis 解码：一次只产出一块 PCM，不在内存里留整首歌。
 *
 * <p>解码不能交给 MC 的 SoundManager（它只会整文件解码）：一首 5 分钟的曲子要约 53MB，
 * 三个方块三首歌就是 159MB，堆直接见底。
 *
 * <p>线程安全：**不是**线程安全的。只在一个流自己的解码线程（或分析线程）里用。
 */
final class VorbisPcmSource implements PcmSource {

    /** 一次向解码器要的输入字节数。 */
    private static final int INPUT_CHUNK = 4096;
    /**
     * 已解出但还没被取走的样本缓冲。
     *
     * <p>上限依据：JOrbis 单次合成最多 8192 帧，立体声 16bit 就是 32KB；给 128KB 是四倍余量，
     * 不会出现"写不下只好丢样本"（那会造成听感上的爆音，比多占几十 KB 糟得多）。
     */
    private static final int PENDING_CAPACITY = 128 * 1024;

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
                    if (streamState.packetout(packet) == 0) {
                        break;
                    }
                    if (info.synthesis_headerin(comment, packet) < 0) {
                        throw new AudioException(AudioException.Kind.CORRUPT,
                            "Vorbis 头部包不成立");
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
        dspState.synthesis_init(info);
        block.init(dspState);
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
                    int scaled = (int) (sample * 32767f);
                    if (scaled > 32767) {
                        scaled = 32767;
                    } else if (scaled < -32768) {
                        scaled = -32768;
                    }
                    pending[pendingLength++] = (byte) (scaled & 0xFF);
                    pending[pendingLength++] = (byte) ((scaled >> 8) & 0xFF);
                }
            }
            dspState.synthesis_read(samples);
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
}
