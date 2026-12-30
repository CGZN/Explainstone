package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Field;

import org.junit.Test;

import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.testutil.TestAudioSamples;

import org.concentus.OpusDecoder;
import org.concentus.OpusException;

/**
 * {@code OpusPcmSource} 要把 Concentus 的 {@code AssertionError}（{@code Inlines.OpusAssert} 抛的是
 * Error）以及 {@code decodeFloat} 的 {@code IllegalArgumentException} 转成统一的“流损坏”运行时异常：
 * 播放与曲目分析（只 catch Exception）都靠这层兜住。下载校验不调用 {@code PcmSource.read}（只算哈希 / 探针）。
 */
public class OpusPcmSourceAssertionTest {

    @Test
    public void assertionErrorFromDecoderBecomesCorruptStreamRuntimeException() throws Exception {
        PcmSource pcm = OggFile.open(TestAudioSamples.opus()).newStream();
        assertTrue("Opus 夹具应开出 OpusPcmSource", pcm instanceof OpusPcmSource);

        OpusDecoder exploding = new OpusDecoder(48000, pcm.channels()) {
            @Override
            public int decodeFloat(byte[] in_data, int in_data_offset, int len, float[] out_pcm,
                    int out_pcm_offset, int frame_size, boolean decode_fec) throws OpusException {
                throw new AssertionError("模拟 Concentus OpusAssert 失败");
            }
        };
        injectDecoder(pcm, exploding);

        try {
            pcm.read(new byte[4096]);
            fail("解码器抛 AssertionError 时应转成 RuntimeException，而不是向外漏 Error");
        } catch (IllegalStateException expected) {
            assertTrue("应保留断言失败为 cause",
                expected.getCause() instanceof AssertionError);
            assertTrue("消息应说明是 Opus 解码器内部断言失败",
                expected.getMessage().contains("断言"));
        } finally {
            pcm.close();
        }
    }

    @Test
    public void illegalArgumentFromDecoderBecomesCorruptStreamRuntimeException() throws Exception {
        PcmSource pcm = OggFile.open(TestAudioSamples.opus()).newStream();
        assertTrue("Opus 夹具应开出 OpusPcmSource", pcm instanceof OpusPcmSource);

        OpusDecoder exploding = new OpusDecoder(48000, pcm.channels()) {
            @Override
            public int decodeFloat(byte[] in_data, int in_data_offset, int len, float[] out_pcm,
                    int out_pcm_offset, int frame_size, boolean decode_fec) throws OpusException {
                throw new IllegalArgumentException("OPUS_BAD_ARG while decoding");
            }
        };
        injectDecoder(pcm, exploding);

        try {
            pcm.read(new byte[4096]);
            fail("decodeFloat 抛 IllegalArgumentException 时应转成统一的流损坏运行时异常");
        } catch (IllegalStateException expected) {
            assertTrue("应保留 IllegalArgumentException 为 cause",
                expected.getCause() instanceof IllegalArgumentException);
            assertTrue("消息应说明是 Opus 解码参数错误",
                expected.getMessage().contains("参数"));
        } finally {
            pcm.close();
        }
    }

    private static void injectDecoder(PcmSource pcm, OpusDecoder decoder) throws Exception {
        Field decoderField = OpusPcmSource.class.getDeclaredField("decoder");
        decoderField.setAccessible(true);
        decoderField.set(pcm, decoder);
    }
}
