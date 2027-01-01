package com.ginka.explainstone.audio.openal;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayDeque;

import org.lwjgl.BufferUtils;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.AL11;

import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.PcmPlaybackScale;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.playback.SkipBudget;

/**
 * 一路自建的 OpenAL 流式音源：解码在 {@link ChunkProducer} 里跑，这里只做"把块塞进 AL"。
 *
 * <p><b>为什么自己建声源</b>：1.12.2 的 {@code ISound} 做不到两件必需的事——
 * <b>暂停保留进度</b>与<b>按位置起播</b>，只能自己拿 AL 流式音源实现。
 *
 * <p><b>位置怎么算</b>：AL 的 {@code AL_SAMPLE_OFFSET} 只给"当前 buffer 内的偏移"，
 * 所以自己维护 {@code playedFrames}：每个被回收的 buffer 把它含的帧数累加进去。
 * 位置 = (playedFrames + 当前偏移) / 采样率。**为了对齐而解码丢弃的那些帧也算进去**——
 * 那是听众在这首歌里真实走过的距离，少报一段就会让对账一直认为本机落后。
 *
 * <p><b>坐标</b>：绝对坐标 + {@code AL_ROLLOFF_FACTOR=0}。距离衰减由上层自己算（要乘方块音量
 * 与增益预算，AL 那套曲线对不上），这里只借 AL 的听者坐标系做左右/前后定位。
 *
 * <p>线程：除构造函数与 {@link #close()} 外，都必须在客户端主线程调用。
 */
public final class OpenAlTrack implements AudioTrack {

    /**
     * 8 个 buffer 轮转：主线程负责 {@link #pump()}，一帧停顿超过
     * "已入队的音频时长"就会饿死声源，听感是"卡一下再恢复"。8 块 ≈ 740ms（44.1k 立体声），
     * 足够吸收一次开界面 / GC / 区块重建的停顿。暂停走 AL 的 pause，立即生效，
     * 所以深缓冲不会让暂停拖泥带水。
     */
    private static final int BUFFER_COUNT = 8;
    /** 逻辑增益的兜底上限，防止预算算错把耳朵炸掉；写入 AL 前再乘回解码余量（{@link PcmPlaybackScale}）。 */
    private static final float MAX_GAIN = 8.0F;

    private final int source;
    private final int[] bufferIds = new int[BUFFER_COUNT];
    private final boolean[] inUse = new boolean[BUFFER_COUNT];
    /** 入队/出队用的单元素缓冲：每块都 new 一个会不停产生短命对象。 */
    private final IntBuffer scratchId = BufferUtils.createIntBuffer(1);
    /** 复用的直接缓冲：{@code alBufferData} 会立刻拷走数据，所以可以重复使用。 */
    private ByteBuffer payloadScratch;

    /** 每个已入队 buffer 的帧数，按入队顺序；回收时同步丢弃。 */
    private final ArrayDeque<Integer> queuedFrames = new ArrayDeque<Integer>();
    private final ChunkProducer producer;

    private final int channels;
    private final int sampleRate;
    private final int bytesPerFrame;
    private final int format;

    /** 已经"走过"的帧数：回收的 buffer + 解码丢弃的部分。 */
    private long playedFrames;
    /** 解码侧写 PCM 时使用的余量系数（未实现 {@link PcmPlaybackScale} 的源为 1.0）。 */
    private final float pcmScale;
    private float gain = Float.NaN;
    private boolean paused;
    private boolean disposed;

    OpenAlTrack(PcmSource pcm, long startMs) throws AudioException {
        int sourceChannels = pcm.channels();
        if (sourceChannels != 1 && sourceChannels != 2) {
            pcm.close();
            throw new AudioException(AudioException.Kind.UNSUPPORTED,
                "只支持单声道或立体声，收到 " + sourceChannels + " 声道");
        }
        this.channels = sourceChannels;
        this.pcmScale = playbackScaleOf(pcm);
        this.sampleRate = Math.max(1, pcm.sampleRate());
        this.bytesPerFrame = channels * 2;
        this.format = channels == 1 ? AL10.AL_FORMAT_MONO16 : AL10.AL_FORMAT_STEREO16;

        int sourceId = 0;
        IntBuffer ids = null;
        ChunkProducer producer = null;
        try {
            // 先清掉之前遗留的错误状态：下面只认这两次分配产生的错误
            AL10.alGetError();
            sourceId = AL10.alGenSources();
            ids = BufferUtils.createIntBuffer(BUFFER_COUNT);
            AL10.alGenBuffers(ids);
            int[] generated = new int[BUFFER_COUNT];
            for (int i = 0; i < BUFFER_COUNT; i++) {
                generated[i] = ids.get(i);
            }
            // AL 分配失败不抛异常而是返回 / 留下 0：不拦住的话后续播放会静默失效（A-3）
            requireAllocated(sourceId, generated, AL10.alGetError());
            for (int i = 0; i < BUFFER_COUNT; i++) {
                bufferIds[i] = generated[i];
            }
            AL10.alSourcei(sourceId, AL10.AL_SOURCE_RELATIVE, AL10.AL_FALSE);
            // 距离衰减归上层自己算：这里把引擎的衰减关掉，只保留方位
            AL10.alSourcef(sourceId, AL10.AL_ROLLOFF_FACTOR, 0.0F);
            AL10.alSourcef(sourceId, AL10.AL_GAIN, 0.0F);
            // 解码线程也在这里起：起不来（线程创建失败等）与 AL 失败走同一个出口，
            // 否则 AL source / buffer 会漏，pcm 也没人关。
            // ChunkProducer 构造器只在最后一步启动线程：构造抛异常（含 Thread.start 抛的
            // OutOfMemoryError 等 Error）时没有已启动的线程，由这里统一释放 AL 对象与 pcm。
            producer = new ChunkProducer(pcm, startMs);
        } catch (RuntimeException e) {
            // 生成到一半失败：source 与已生成的 buffer 都要还回去。AL 对象不归 GC 管，
            // 每失败一次泄漏一份，攒够就是"打着打着没声音"。
            releaseQuietly(sourceId, ids);
            closeQuietly(pcm);
            throw new AudioException(AudioException.Kind.UNAVAILABLE, "创建 OpenAL 声源失败：" + e, e);
        } catch (Error e) {
            // Thread.start / 内存分配抛的是 Error（不是 Exception）：只捕 RuntimeException 的话
            // source 与 8 个 buffer 不回池、pcm 不关，也不转 UNAVAILABLE（AUD-M-4）。
            // 释放干净后原样重抛：不把 Error 包成 AudioException（不吞掉 Error 语义）。
            releaseQuietly(sourceId, ids);
            closeQuietly(pcm);
            throw e;
        }
        this.source = sourceId;
        this.producer = producer;
    }

    /**
     * 校验 AL 对象确实分配成功：分配失败时 AL 不抛异常，而是返回 / 留下 0。
     *
     * <p>零 ID 继续传给 {@code alSourcei} / {@code alBufferData} 不会立刻报错，
     * 但后续播放会静默失效；这里统一按创建失败处理，交给构造函数的
     * {@code catch (RuntimeException)} 释放并转成 {@code UNAVAILABLE}。
     * 包级可见：单测直接核对零 ID 与错误码判定。
     */
    static void requireAllocated(int sourceId, int[] bufferIds, int alError) {
        if (alError != AL10.AL_NO_ERROR) {
            throw new IllegalStateException("OpenAL 分配对象时出错：" + alError);
        }
        if (sourceId == 0) {
            throw new IllegalStateException("OpenAL 未分配声源（ID 为 0）");
        }
        if (bufferIds == null) {
            throw new IllegalStateException("OpenAL 缓冲区列表为空");
        }
        for (int i = 0; i < bufferIds.length; i++) {
            if (bufferIds[i] == 0) {
                throw new IllegalStateException("OpenAL 未分配第 " + i + " 个缓冲区（ID 为 0）");
            }
        }
    }

    // ------------------------------------------------------------------ 播放

    @Override
    public void pump() {
        if (disposed) {
            return;
        }
        // recycle 会读 AL 状态：context 被销毁时（退出游戏、换音频设备）这里同样会抛，
        // 而调用方是客户端 tick，没有任何一层接得住——必须在入口处挡掉。
        if (!recycle()) {
            return;
        }
        while (true) {
            int slot = freeSlot();
            if (slot < 0) {
                return;
            }
            // 解码队列空着就先算了，下一 tick 再来；不要在这里等，客户端主线不能停
            byte[] chunk = producer.poll();
            if (chunk == null) {
                return;
            }
            if (!upload(slot, chunk)) {
                return;
            }
            queuedFrames.add(Integer.valueOf(chunk.length / bytesPerFrame));
        }
    }

    @Override
    public void play() {
        if (disposed) {
            return;
        }
        paused = false;
        try {
            if (AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE) != AL10.AL_PLAYING) {
                AL10.alSourcePlay(source);
            }
        } catch (RuntimeException e) {
            loseContext();
        }
    }

    @Override
    public void pause() {
        if (disposed || paused) {
            return;
        }
        paused = true;
        // 用 AL 的 pause 而不是把增益设 0：后者只是静音，声源还在往前走，
        // 暂停十分钟回来就发现曲子已经播到一半了。
        try {
            AL10.alSourcePause(source);
        } catch (RuntimeException e) {
            loseContext();
        }
    }

    @Override
    public void setGain(float gain) {
        if (disposed) {
            return;
        }
        float safe = Math.max(0f, Math.min(MAX_GAIN, gain));
        if (!Float.isNaN(this.gain) && Math.abs(safe - this.gain) < 1.0E-4f) {
            return;
        }
        this.gain = safe;
        try {
            AL10.alSourcef(source, AL10.AL_GAIN, scaledAlGain(safe, pcmScale));
        } catch (RuntimeException e) {
            loseContext();
        }
    }

    @Override
    public void setPosition(double x, double y, double z) {
        if (disposed) {
            return;
        }
        try {
            AL10.alSource3f(source, AL10.AL_POSITION, (float) x, (float) y, (float) z);
        } catch (RuntimeException e) {
            loseContext();
        }
    }

    @Override
    public long positionMs() {
        if (disposed) {
            return 0L;
        }
        // AL_SAMPLE_OFFSET 在 AL11 里（AL10 只有字节偏移），队列源用样本偏移才准
        try {
            int offset = AL10.alGetSourcei(source, AL11.AL_SAMPLE_OFFSET);
            long frames = playedFrames + Math.max(0, offset);
            return frames * 1000L / sampleRate;
        } catch (RuntimeException e) {
            loseContext();
            return 0L;
        }
    }

    @Override
    public boolean isFinished() {
        return producer.isFinished() && queuedFrames.isEmpty() && isStopped();
    }

    @Override
    public long skipForward(long millis) {
        if (disposed) {
            return 0L;
        }
        // 先把已经播完的记账（它们确实走过），再把**已入队但还没播**的整批撤掉。
        //
        // 为什么必须撤：不撤的话，这最多 8 块（≈8×85 ms）会在跳完之后陆续播出来，
        // 位置继续往前涨——对账看到"又超前了"，下一轮再往前跳，越跳越偏。
        // 撤掉的块**不计入位置**：它们没播出，位置不该因为它们前进。
        if (!recycle()) {
            return 0L;
        }
        if (!drainQueued()) {
            return 0L;
        }
        long remaining = Math.max(0L, millis);
        while (remaining > 0L) {
            byte[] chunk = producer.poll();
            if (chunk == null) {
                // 文件已到尽头就没有可丢的了；否则是解码跟不上，下个 tick 接着丢
                return producer.isFinished() ? 0L : remaining;
            }
            long chunkMs = SkipBudget.millisOf(chunk.length, channels, sampleRate);
            // 丢掉的部分**算进位置**：听众确实走过了这段时间
            playedFrames += chunk.length / bytesPerFrame;
            remaining -= Math.max(1L, chunkMs);
        }
        return 0L;
    }

    @Override
    public void close() {
        if (disposed) {
            return;
        }
        disposed = true;
        producer.close();
        releaseAl();
        queuedFrames.clear();
    }

    /**
     * 把 source 与 {@code BUFFER_COUNT} 个 buffer 还给 AL。
     *
     * <p><b>失败路径也必须走这里</b>：AL 抛异常时若只把 {@code disposed} 置真就返回，
     * {@link #close()} 下次会因"已经 disposed"早退，source 与 buffer 就永远留在 AL 里
     * （8 组同时出错 = 8 个 source + 64 个 buffer，之后每重建一次再泄漏一份）。
     * context 已经销毁时这些调用本身会抛，这里吞掉——那时本来也没什么可还的。
     */
    private void releaseAl() {
        try {
            AL10.alSourceStop(source);
            AL10.alSourcei(source, AL10.AL_BUFFER, 0);
            IntBuffer ids = BufferUtils.createIntBuffer(BUFFER_COUNT);
            for (int id : bufferIds) {
                ids.put(id);
            }
            ids.flip();
            AL10.alDeleteBuffers(ids);
            AL10.alDeleteSources(source);
        } catch (RuntimeException e) {
            // context 已经被关掉（退出游戏）：没什么可还的了
        }
    }

    // ------------------------------------------------------------------ AL 细节

    private int freeSlot() {
        for (int i = 0; i < BUFFER_COUNT; i++) {
            if (!inUse[i]) {
                return i;
            }
        }
        return -1;
    }

    /** 把一块 PCM 传给 AL 并排进声源。 */
    private boolean upload(int slot, byte[] data) {
        try {
            if (payloadScratch == null || payloadScratch.capacity() < data.length) {
                payloadScratch = BufferUtils.createByteBuffer(Math.max(data.length, 64 * 1024));
            }
            payloadScratch.clear();
            payloadScratch.put(data, 0, data.length);
            payloadScratch.flip();
            AL10.alBufferData(bufferIds[slot], format, payloadScratch, sampleRate);

            scratchId.clear();
            scratchId.put(0, bufferIds[slot]);
            AL10.alSourceQueueBuffers(source, scratchId);
            inUse[slot] = true;
            return true;
        } catch (RuntimeException e) {
            // context 没了（退出游戏/换设备）：静默停下，下一 tick 由上层决定要不要重建。
            // 解码线程必须一起收掉：队列容量只有 8，`pump()` 之后不再 poll，它会永远卡在 put 上，
            // 连带那首文件的字节（最大 32 MiB）一起挂着。
            loseContext();
            return false;
        }
    }

    /**
     * AL context 没了（退出游戏 / 换音频设备）：静默收掉解码线程并标成已释放。
     *
     * <p>下面这些方法都在客户端 tick 上被调，没有任何一层接得住 AL 抛出的异常；
     * 不挡的话一次 context 销毁就是每 tick 一条异常。{@code disposed} 置真后各入口都会早退，
     * 收尾只做这一次。
     */
    private void loseContext() {
        if (disposed) {
            return;
        }
        disposed = true;
        queuedFrames.clear();
        disposeProducer();
        releaseAl();
    }

    /**
     * 回收已播完的 buffer，并把它们的帧数记账。
     *
     * @return false 表示 AL 已经不可用（context 没了），调用方应当停下
     */
    private boolean recycle() {
        int processed;
        try {
            processed = AL10.alGetSourcei(source, AL10.AL_BUFFERS_PROCESSED);
        } catch (RuntimeException e) {
            loseContext();
            return false;
        }
        while (processed-- > 0) {
            scratchId.clear();
            AL10.alSourceUnqueueBuffers(source, scratchId);
            int id = scratchId.get(0);
            for (int i = 0; i < BUFFER_COUNT; i++) {
                if (bufferIds[i] == id) {
                    inUse[i] = false;
                    break;
                }
            }
            Integer frames = queuedFrames.poll();
            if (frames != null) {
                playedFrames += frames.intValue();
            }
        }
        return true;
    }

    /**
     * 停掉声源并撤掉所有已入队、还没播完的 buffer（{@link #skipForward} 用）。
     *
     * <p>撤下的块**不记账**：它们没有播出，位置不该因为被撤而前进。调用方随后要丢的那段
     * 才计入 {@code playedFrames}——这样"跳"完之后位置是准的，不会再多漂一个队列的长度。
     *
     * @return false 表示 AL 已经不可用（context 没了），调用方应当停下
     */
    private boolean drainQueued() {
        try {
            AL10.alSourceStop(source);
            int queued = AL10.alGetSourcei(source, AL10.AL_BUFFERS_QUEUED);
            while (queued-- > 0) {
                scratchId.clear();
                AL10.alSourceUnqueueBuffers(source, scratchId);
                int id = scratchId.get(0);
                for (int i = 0; i < BUFFER_COUNT; i++) {
                    if (bufferIds[i] == id) {
                        inUse[i] = false;
                        break;
                    }
                }
                queuedFrames.poll();
            }
            return true;
        } catch (RuntimeException e) {
            loseContext();
            return false;
        }
    }

    /** 解码源的 PCM 余量系数：非有限或小于 1 的值按 1.0 兜底。 */
    static float playbackScaleOf(PcmSource pcm) {
        if (pcm instanceof PcmPlaybackScale) {
            float scale = ((PcmPlaybackScale) pcm).playbackScale();
            if (Float.isFinite(scale) && scale >= 1.0F) {
                return scale;
            }
        }
        return 1.0F;
    }

    /** 逻辑增益换算成 AL_GAIN：乘回解码余量，使线性幅度与原始浮点一致。 */
    static float scaledAlGain(float clampedGain, float scale) {
        return clampedGain * scale;
    }

    /** 失败出口关解码源：close() 自己再抛异常也不能盖住最初的失败原因。 */
    private static void closeQuietly(PcmSource pcm) {
        try {
            pcm.close();
        } catch (RuntimeException ignored) {
            // 收尾阶段的二次失败不覆盖主因
        }
    }

    /** 收掉解码线程；重复调用无害。 */
    private void disposeProducer() {        try {
            producer.close();
        } catch (RuntimeException e) {
            // 解码线程自己已经退出或正在退出，没什么可做的
        }
    }

    /** 构造失败时把已生成的 AL 对象还回去（context 没了就删不掉，忽略）。 */
    private static void releaseQuietly(int sourceId, IntBuffer ids) {
        try {
            if (ids != null) {
                // 分配失败的槽位是 0：把 0 传给 alDeleteBuffers 会报 AL_INVALID_NAME 且可能整批删不掉
                int count = 0;
                for (int i = 0; i < ids.capacity(); i++) {
                    if (ids.get(i) != 0) {
                        count++;
                    }
                }
                if (count > 0) {
                    IntBuffer live = BufferUtils.createIntBuffer(count);
                    for (int i = 0; i < ids.capacity(); i++) {
                        int id = ids.get(i);
                        if (id != 0) {
                            live.put(id);
                        }
                    }
                    live.rewind();
                    AL10.alDeleteBuffers(live);
                }
            }
        } catch (RuntimeException ignored) {
            // context 已销毁
        }
        try {
            if (sourceId != 0) {
                AL10.alDeleteSources(sourceId);
            }
        } catch (RuntimeException ignored) {
            // 同上
        }
    }

    private boolean isStopped() {
        if (disposed) {
            return true;
        }
        try {
            return AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE) == AL10.AL_STOPPED;
        } catch (RuntimeException e) {
            loseContext();
            return true;
        }
    }
}
