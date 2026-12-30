package com.ginka.explainstone.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link PcmSoftClip} 的曲线、量化边界与小端字节口径。
 *
 * <p>钉住的约定：tanh 型软拐点在 0.95；|x| <= 0.95 原样通过；曲线连续、单调、不超过满幅；
 * 量化 +1.0→32767、-1.0→-32768，16 位小端输出；原始 ±1.0 经软限幅后约为 ±0.988
 * （量化到 ±32377），原始 ±3.048 压到满幅两端。
 */
public class PcmSoftClipTest {

    @Test
    public void identityBelowKnee() {
        assertEquals(0.0, PcmSoftClip.softClip(0.0), 0.0);
        assertEquals(0.5, PcmSoftClip.softClip(0.5), 0.0);
        assertEquals(-0.5, PcmSoftClip.softClip(-0.5), 0.0);
        assertEquals(0.95, PcmSoftClip.softClip(0.95), 0.0);
        assertEquals(-0.95, PcmSoftClip.softClip(-0.95), 0.0);
    }

    @Test
    public void tanhKneeCompressesOversWithoutExceedingFullScale() {
        double expectedAtOne = 0.95 + 0.05 * Math.tanh(1.0);
        assertEquals(expectedAtOne, PcmSoftClip.softClip(1.0), 1.0e-15);
        assertEquals(-expectedAtOne, PcmSoftClip.softClip(-1.0), 1.0e-15);
        assertTrue("超过拐点后应小于原值", PcmSoftClip.softClip(1.2) < 1.2);
        assertTrue("输出不超过满幅", PcmSoftClip.softClip(3.048) <= 1.0);
        assertTrue("输出不小于负满幅", PcmSoftClip.softClip(-3.048) >= -1.0);
        assertEquals(1.0, PcmSoftClip.softClip(3.048), 1.0e-7);
        assertEquals(-1.0, PcmSoftClip.softClip(-3.048), 1.0e-7);
    }

    @Test
    public void quantizeBoundaries() {
        assertEquals(0, PcmSoftClip.quantize16(0.0));
        assertEquals(16384, PcmSoftClip.quantize16(16384.0 / 32768.0));
        assertEquals(-16384, PcmSoftClip.quantize16(-16384.0 / 32768.0));
        assertEquals("+1.0 落到 32767", 32767, PcmSoftClip.quantize16(1.0));
        assertEquals("-1.0 落到 -32768", -32768, PcmSoftClip.quantize16(-1.0));
        assertEquals("上越界钳到 32767", 32767, PcmSoftClip.quantize16(1.5));
        assertEquals("下越界钳到 -32768", -32768, PcmSoftClip.quantize16(-1.5));
        assertEquals("舍入到 32768 时钳回 32767", 32767, PcmSoftClip.quantize16(0.99999));
    }

    @Test
    public void encodeAppliesSoftClipThenQuantizes() {
        assertEquals(0, PcmSoftClip.encode16(0.0));
        assertEquals(16384, PcmSoftClip.encode16(0.5));
        assertEquals(-16384, PcmSoftClip.encode16(-0.5));
        assertEquals("原始 +1.0 先软限幅到约 0.988", 32377, PcmSoftClip.encode16(1.0));
        assertEquals("原始 -1.0 先软限幅到约 -0.988", -32377, PcmSoftClip.encode16(-1.0));
        assertEquals("+3.048 压到满幅正端", 32767, PcmSoftClip.encode16(3.048));
        assertEquals("-3.048 压到满幅负端", -32768, PcmSoftClip.encode16(-3.048));
    }

    @Test
    public void tinyNegativeQuantizesAsExpected() {
        assertEquals("负一个 LSB 应保留为 -1", -1, PcmSoftClip.encode16(-1.0 / 32768.0));
        assertEquals("极小负值舍入到 0", 0, PcmSoftClip.encode16(-1.0e-9));
    }

    @Test
    public void curveAndEncodingAreMonotonic() {
        double previous = PcmSoftClip.softClip(-4.0);
        int previousPcm = PcmSoftClip.encode16(-4.0);
        for (int i = -3999; i <= 4000; i++) {
            double sample = i * 0.001;
            double clipped = PcmSoftClip.softClip(sample);
            int pcm = PcmSoftClip.encode16(sample);
            assertTrue("软限幅曲线应单调不减", clipped >= previous);
            assertTrue("量化结果应单调不减", pcm >= previousPcm);
            previous = clipped;
            previousPcm = pcm;
        }
    }

    @Test
    public void writesLittleEndianBytes() {
        byte[] out = new byte[2];
        PcmSoftClip.writeSample16(out, 0, 0.5);
        assertEquals("0x4000 小端低字节", (byte) 0x00, out[0]);
        assertEquals("0x4000 小端高字节", (byte) 0x40, out[1]);

        PcmSoftClip.writeSample16(out, 0, -0.5);
        assertEquals("0xC000 小端低字节", (byte) 0x00, out[0]);
        assertEquals("0xC000 小端高字节", (byte) 0xC0, out[1]);

        PcmSoftClip.writeSample16(out, 0, 3.048);
        assertEquals("32767 小端低字节", (byte) 0xFF, out[0]);
        assertEquals("32767 小端高字节", (byte) 0x7F, out[1]);

        PcmSoftClip.writeSample16(out, 0, -3.048);
        assertEquals("-32768 小端低字节", (byte) 0x00, out[0]);
        assertEquals("-32768 小端高字节", (byte) 0x80, out[1]);
    }
}
