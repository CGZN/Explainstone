package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Field;

import org.junit.Test;

import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.testutil.TestAudioSamples;

import io.github.jaredmdobson.concentus.OpusDecoder;
import io.github.jaredmdobson.concentus.OpusException;

/**
 * {@code OpusPcmSource} 要把 Concentus 的 {@code AssertionError}（{@code Inlines.OpusAssert} 抛的是
 * Error）转成统一的“流损坏”运行时异常：播放与曲目分析（只 catch Exception）都靠这层兜住。
 * 下载校验不调用 {@code PcmSource.read}（只算哈希 / 探针）。
 */
public class OpusPcmSourceAssertionTest {

    @Test
    public void assertionErrorFromDecoderBecomesCorruptStreamRuntimeException() throws Exception {
        PcmSource pcm = OggFile.open(TestAudioSamples.opus()).newStream();
        assertTrue("Opus 夹具应开出 OpusPcmSource", pcm instanceof OpusPcmSource);

        int channels = pcm.channels();
        OpusDecoder exploding = new OpusDecoder(48000, channels) {
            @Override
            public int decode(byte[] in_data, int in_data_offset, int len, short[] out_pcm,
                    int out_pcm_offset, int frame_size, boolean decode_fec) throws OpusException {
                throw new AssertionError("模拟 Concentus OpusAssert 失败");
            }
        };
        Field decoderField = OpusPcmSource.class.getDeclaredField("decoder");
        decoderField.setAccessible(true);
        decoderField.set(pcm, exploding);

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
}
