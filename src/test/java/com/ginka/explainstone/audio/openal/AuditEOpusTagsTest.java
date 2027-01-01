package com.ginka.explainstone.audio.openal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggDuration;
import com.ginka.explainstone.testutil.TestAudioSamples;

/**
 * AUD-M-1：整文件≤32 MiB 的合法 Opus 文件，OpusTags 可以超过旧的 4 MiB 自定阈值
 * （例如内嵌大封面）。把夹具重封成 tags > 4 MiB 后仍应能打开、声道 / 采样率 / 时长正确，
 * 且解出的字节数与原始夹具一致。
 */
public class AuditEOpusTagsTest {

    /** 旧的自定上限是 4 MiB；这里取 4 MiB + 4 KiB，跨过 4 MiB 边界。 */
    private static final int LARGE_TAGS_BYTES = 4 * 1024 * 1024 + 4096;

    @Test
    public void opusTagsOverOldFourMiBCapStillOpensAndDecodes() throws Exception {
        byte[] original = Files.readAllBytes(TestAudioSamples.opus().toPath());
        List<byte[]> pages = AuditEOggPages.splitPages(original);
        assertTrue("夹具至少应有 page0=OpusHead、page1=OpusTags 与音频页", pages.size() >= 3);

        // page0 = OpusHead（BOS），page1 = OpusTags，page2.. = 音频页
        int serial = AuditEOggPages.serialOf(pages.get(0));
        byte[] largeTags = new byte[LARGE_TAGS_BYTES];
        byte[] magic = "OpusTags".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, largeTags, 0, magic.length);
        // vendor_length = 0、comment_count = 0，其后全 0 填充；解码入口只校验前 8 字节

        List<byte[]> rebuilt = new ArrayList<byte[]>();
        rebuilt.add(pages.get(0));
        List<byte[]> tagPages = AuditEOggPages.packetPages(largeTags, serial, 1, 0, 0L);
        assertTrue("大 OpusTags 必然跨页", tagPages.size() > 1);
        rebuilt.addAll(tagPages);
        int shift = tagPages.size() - 1;
        for (int i = 2; i < pages.size(); i++) {
            rebuilt.add(AuditEOggPages.withSequence(pages.get(i),
                AuditEOggPages.sequenceOf(pages.get(i)) + shift));
        }
        byte[] content = AuditEOggPages.concat(rebuilt);
        assertTrue("重封后的文件应在单曲 32 MiB 上限内",
            content.length < TransferLimits.MAX_TRACK_BYTES);

        File file = File.createTempFile("explainstone-opus-large-tags-", ".ogg");
        try {
            Files.write(file.toPath(), content);
            OggFile opened = OggFile.open(file);
            assertEquals(Codec.OPUS, opened.codec());
            OggFile reference = OggFile.open(TestAudioSamples.opus());
            assertEquals("声道数应与原夹具一致", reference.channels(), opened.channels());
            assertEquals("Opus 输出率恒为 48k", 48000, opened.sampleRate());
            assertEquals("重封只改 OpusTags 页，时长应与原夹具一致",
                TestAudioSamples.BUNDLED_OPUS_MS, OggDuration.durationMsOf(file), 100L);
            assertEquals("音频页未动，解出的字节数应与原夹具一致",
                drain(reference), drain(opened));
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
