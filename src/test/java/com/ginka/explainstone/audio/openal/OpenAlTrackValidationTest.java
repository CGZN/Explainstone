package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.PcmSource;

/**
 * {@link OpenAlTrack} 在创建任何 AL 对象之前的通道校验：多声道源按 UNSUPPORTED 拒绝并关掉解码源。
 */
public class OpenAlTrackValidationTest {

    @Test
    public void multichannelSourceIsRejectedAndClosedBeforeOpenAl() {
        final boolean[] closed = {false};
        PcmSource threeChannels = new PcmSource() {
            @Override
            public int channels() {
                return 3;
            }

            @Override
            public int sampleRate() {
                return 44100;
            }

            @Override
            public int read(byte[] out) {
                return -1;
            }

            @Override
            public void close() {
                closed[0] = true;
            }
        };
        try {
            new OpenAlTrack(threeChannels, 0L);
            fail("3 声道源应当被拒");
        } catch (AudioException e) {
            assertEquals(AudioException.Kind.UNSUPPORTED, e.kind());
        }
        assertTrue("被拒的解码源必须关闭", closed[0]);
    }

    @Test
    public void zeroIdsAndAlErrorAreRejectedByAllocationCheck() {
        // AL_NO_ERROR == 0；分配成功时非零声源与非零缓冲应全部通过
        OpenAlTrack.requireAllocated(5, new int[] {1, 2, 3}, 0);
        expectRejected("声源 ID 为 0 应按创建失败处理", 0, new int[] {1, 2}, 0);
        expectRejected("任一缓冲 ID 为 0 应按创建失败处理", 5, new int[] {1, 0, 3}, 0);
        expectRejected("AL 分配返回错误码应按创建失败处理", 5, new int[] {1, 2}, 0xA003);
    }

    private static void expectRejected(String message, int sourceId, int[] bufferIds, int alError) {
        try {
            OpenAlTrack.requireAllocated(sourceId, bufferIds, alError);
            fail(message);
        } catch (IllegalStateException expected) {
            // 期望：交给构造函数的 catch (RuntimeException) 释放并转成 UNAVAILABLE
        }
    }
}
