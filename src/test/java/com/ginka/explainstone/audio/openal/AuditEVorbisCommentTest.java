package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.testutil.TestAudioSamples;

/**
 * AUD-M-3：Vorbis 注释头除了包内结构边界外，还必须受条数与总字节的常数上限约束。
 *
 * <p>畸形注释头可以把每条评论长度写成 0、条数写成约 (包长 - 16) / 4（1 MiB 的包就是 26 万条），
 * 仅按包长比例预检挡不住 JOrbis Comment.unpack 按条数 / 逐条分配。这里用真实 Vorbis 夹具
 * 只替换注释头包（标识头、setup 头与音频页原样），验证上限内仍能正常打开解码、越限按 CORRUPT 拒绝。
 */
public class AuditEVorbisCommentTest {

    @Test
    public void zeroLengthCommentFloodInOneMiBCommentPacketIsRejected() throws Exception {
        int packetLength = 1024 * 1024;
        int count = (packetLength - 16) / 4;
        byte[] comment = commentPacketWithEntries(count, 0);
        assertEquals("构造的 1 MiB 注释包长度", packetLength, comment.length);
        AudioException error = expectCorrupt(comment);
        assertTrue("应命中条数上限，而不是其他结构错误：" + error.getMessage(),
            error.getMessage().contains("评论条数超过上限"));
    }

    @Test
    public void commentCountJustOverCapIsRejected() throws Exception {
        byte[] comment = commentPacketWithEntries(VorbisPcmSource.MAX_COMMENT_COUNT + 1, 0);
        AudioException error = expectCorrupt(comment);
        assertTrue("应命中条数上限：" + error.getMessage(),
            error.getMessage().contains("评论条数超过上限"));
    }

    @Test
    public void commentCountAtCapIsAcceptedAndDecodes() throws Exception {
        byte[] comment = commentPacketWithEntries(VorbisPcmSource.MAX_COMMENT_COUNT, 3);
        File file = rebuiltVorbisFile(comment);
        try {
            OggFile opened = OggFile.open(file);
            assertEquals(Codec.VORBIS, opened.codec());
            assertTrue("上限内的注释头应能正常解码", drain(opened) > 0L);
        } finally {
            file.delete();
        }
    }

    @Test
    public void commentTotalBytesOverCapIsRejected() throws Exception {
        byte[] comment = commentPacketWithEntries(1, (int) VorbisPcmSource.MAX_COMMENT_TOTAL_BYTES + 1);
        AudioException error = expectCorrupt(comment);
        assertTrue("应命中注释总字节上限：" + error.getMessage(),
            error.getMessage().contains("注释总字节超过上限"));
    }

    // ------------------------------------------------------------------ helpers

    /** 注释头包：\x03vorbis + vendor(空) + count 条 entryLength 字节的评论 + framing=1。 */
    private static byte[] commentPacketWithEntries(int count, int entryLength) {
        byte[] packet = new byte[16 + count * (4 + entryLength)];
        packet[0] = 3;
        System.arraycopy("vorbis".getBytes(StandardCharsets.US_ASCII), 0, packet, 1, 6);
        // vendor_length = 0（7..10）
        writeLe32(packet, 11, count);
        int pos = 15;
        for (int i = 0; i < count; i++) {
            writeLe32(packet, pos, entryLength);
            pos += 4;
            for (int j = 0; j < entryLength; j++) {
                packet[pos + j] = (byte) ('A' + (j % 26));
            }
            pos += entryLength;
        }
        packet[pos] = 1;
        return packet;
    }

    private static void writeLe32(byte[] data, int offset, int value) {
        data[offset] = (byte) (value & 0xFF);
        data[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        data[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        data[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }

    /**
     * 用真实 Vorbis 夹具重封：page0（标识头）原样；page1 原本是「注释头包 + setup 头包」，
     * 这里把注释头换成给定包（跨页自动切页），setup 头与后续音频页原样保留、页序号重排后重封 CRC。
     */
    private static File rebuiltVorbisFile(byte[] commentPacket) throws Exception {
        byte[] original = Files.readAllBytes(TestAudioSamples.vorbis().toPath());
        List<byte[]> pages = AuditEOggPages.splitPages(original);
        assertTrue("夹具应至少有标识头页与注释 / setup 页", pages.size() >= 3);
        byte[] page0 = pages.get(0);
        byte[] page1 = pages.get(1);
        int serial = AuditEOggPages.serialOf(page0);
        int segCount = page1[26] & 0xFF;
        int lacingStart = 27;
        int commentSegments = 0;
        int commentBytes = 0;
        while (commentSegments < segCount) {
            int lacing = page1[lacingStart + commentSegments] & 0xFF;
            commentBytes += lacing;
            commentSegments++;
            if (lacing < 255) {
                break;
            }
        }
        int setupLacingCount = segCount - commentSegments;
        assertTrue("夹具 page1 应同时装着注释头与 setup 头，实际注释段数=" + commentSegments,
            setupLacingCount > 0);
        byte[] setupLacing = new byte[setupLacingCount];
        System.arraycopy(page1, lacingStart + commentSegments, setupLacing, 0, setupLacingCount);
        int setupBodyBytes = 0;
        for (int i = 0; i < setupLacingCount; i++) {
            setupBodyBytes += setupLacing[i] & 0xFF;
        }
        byte[] setupBody = new byte[setupBodyBytes];
        System.arraycopy(page1, 27 + segCount + commentBytes, setupBody, 0, setupBodyBytes);

        List<byte[]> rebuilt = new ArrayList<byte[]>();
        rebuilt.add(page0);
        List<byte[]> commentPages = AuditEOggPages.packetPages(commentPacket, serial, 1, 0, 0L);
        rebuilt.addAll(commentPages);
        int setupSeq = 1 + commentPages.size();
        rebuilt.add(AuditEOggPages.page(0, 0L, serial, setupSeq, setupBody, 0, setupBodyBytes,
            setupLacing, 0, setupLacingCount));
        for (int i = 2; i < pages.size(); i++) {
            rebuilt.add(AuditEOggPages.withSequence(pages.get(i),
                AuditEOggPages.sequenceOf(pages.get(i)) + commentPages.size()));
        }
        File file = File.createTempFile("explainstone-vorbis-comment-limit-", ".ogg");
        Files.write(file.toPath(), AuditEOggPages.concat(rebuilt));
        return file;
    }

    private static AudioException expectCorrupt(byte[] commentPacket) throws Exception {
        File file = rebuiltVorbisFile(commentPacket);
        try {
            try {
                OggFile.open(file);
            } catch (AudioException e) {
                assertEquals("应按 CORRUPT 拒绝", AudioException.Kind.CORRUPT, e.kind());
                return e;
            }
            fail("越限的 Vorbis 注释头应当被预检拒为 CORRUPT");
            return null;
        } finally {
            file.delete();
        }
    }

    private static long drain(OggFile ogg) throws Exception {
        PcmSource source = ogg.newStream();
        try {
            byte[] buffer = new byte[16 * 1024];
            long bytes = 0L;
            while (true) {
                int read = source.read(buffer);
                if (read < 0) {
                    return bytes;
                }
                bytes += read;
            }
        } finally {
            source.close();
        }
    }
}
