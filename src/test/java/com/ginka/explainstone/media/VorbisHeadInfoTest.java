package com.ginka.explainstone.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link VorbisHeadInfo}：完整 30 字节 Vorbis 标识头的字段校验（与 {@link OpusHeadInfo} 同口径）。
 */
public class VorbisHeadInfoTest {

    @Test
    public void parsesValidHeader() {
        byte[] head = TestOggPages.vorbisHead(2, 48000);
        VorbisHeadInfo info = VorbisHeadInfo.parse(head, 0, head.length);
        assertTrue(info.isValid());
        assertEquals(VorbisHeadInfo.Problem.OK, info.problem());
        assertEquals(2, info.channels());
        assertEquals(48000, info.sampleRate());
        assertEquals(8, info.blockSize0());
        assertEquals(11, info.blockSize1());
    }

    @Test
    public void acceptsBlockSizeBoundaries() {
        byte[] lower = TestOggPages.vorbisHead(1, 8000);
        lower[28] = (byte) 0x66; // 6..6
        assertEquals(VorbisHeadInfo.Problem.OK, VorbisHeadInfo.parse(lower, 0, lower.length).problem());

        byte[] upper = TestOggPages.vorbisHead(2, 96000);
        upper[28] = (byte) 0xDD; // 13..13
        assertEquals(VorbisHeadInfo.Problem.OK, VorbisHeadInfo.parse(upper, 0, upper.length).problem());
    }

    @Test
    public void rejectsShortOrInvalidSpan() {
        byte[] head = TestOggPages.vorbisHead();
        assertEquals(VorbisHeadInfo.Problem.TOO_SHORT,
            VorbisHeadInfo.parse(null, 0, 30).problem());
        assertEquals(VorbisHeadInfo.Problem.TOO_SHORT,
            VorbisHeadInfo.parse(head, -1, 30).problem());
        assertEquals(VorbisHeadInfo.Problem.TOO_SHORT,
            VorbisHeadInfo.parse(head, 0, 29).problem());
        assertEquals(VorbisHeadInfo.Problem.TOO_SHORT,
            VorbisHeadInfo.parse(head, 1, 30).problem());
    }

    @Test
    public void rejectsNotVorbis() {
        byte[] wrongType = TestOggPages.vorbisHead();
        wrongType[0] = 3;
        assertEquals(VorbisHeadInfo.Problem.NOT_VORBIS,
            VorbisHeadInfo.parse(wrongType, 0, wrongType.length).problem());

        byte[] wrongMagic = TestOggPages.vorbisHead();
        wrongMagic[1] = 'V';
        assertEquals(VorbisHeadInfo.Problem.NOT_VORBIS,
            VorbisHeadInfo.parse(wrongMagic, 0, wrongMagic.length).problem());
    }

    @Test
    public void rejectsBadFields() {
        byte[] head = TestOggPages.vorbisHead();

        byte[] version = head.clone();
        version[7] = 1;
        assertEquals(VorbisHeadInfo.Problem.VERSION_TOO_NEW,
            VorbisHeadInfo.parse(version, 0, version.length).problem());

        byte[] channels = head.clone();
        channels[11] = 0;
        assertEquals(VorbisHeadInfo.Problem.ZERO_CHANNELS,
            VorbisHeadInfo.parse(channels, 0, channels.length).problem());

        byte[] rate = head.clone();
        rate[12] = 0;
        rate[13] = 0;
        rate[14] = 0;
        rate[15] = 0;
        assertEquals(VorbisHeadInfo.Problem.BAD_SAMPLE_RATE,
            VorbisHeadInfo.parse(rate, 0, rate.length).problem());

        byte[] negativeRate = head.clone();
        negativeRate[15] = (byte) 0x80;
        assertEquals(VorbisHeadInfo.Problem.BAD_SAMPLE_RATE,
            VorbisHeadInfo.parse(negativeRate, 0, negativeRate.length).problem());

        byte[] tooSmallBlock = head.clone();
        tooSmallBlock[28] = 0x05; // blocksize_0 = 5 (< 6)
        assertEquals(VorbisHeadInfo.Problem.BAD_BLOCKSIZE,
            VorbisHeadInfo.parse(tooSmallBlock, 0, tooSmallBlock.length).problem());

        byte[] tooLargeBlock = head.clone();
        tooLargeBlock[28] = (byte) 0xEE; // blocksize_1 = 14 (> 13)
        assertEquals(VorbisHeadInfo.Problem.BAD_BLOCKSIZE,
            VorbisHeadInfo.parse(tooLargeBlock, 0, tooLargeBlock.length).problem());

        byte[] reversed = head.clone();
        reversed[28] = 0x78; // blocksize_0 = 8 > blocksize_1 = 7
        assertEquals(VorbisHeadInfo.Problem.BAD_BLOCKSIZE,
            VorbisHeadInfo.parse(reversed, 0, reversed.length).problem());

        byte[] framing = head.clone();
        framing[29] = 0;
        assertEquals(VorbisHeadInfo.Problem.BAD_FRAMING,
            VorbisHeadInfo.parse(framing, 0, framing.length).problem());
        assertFalse(VorbisHeadInfo.parse(framing, 0, framing.length).isValid());
    }
}
