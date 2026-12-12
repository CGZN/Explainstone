package com.ginka.explainstone.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * 目录过滤：**只有 Opus 会被藏**，而且只对"不会解 Opus"的客户端藏。
 *
 * <p>这组用例钉的是安全边界：判断错了，不会解 Opus 的玩家会看到"点了没声"的歌（V15 判据明令禁止），
 * 或者反过来——能播的玩家却看不到。
 */
public class CatalogFilterTest {

    private static TrackEntry entry(char digit, Codec codec) {
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < TrackId.HEX_LENGTH; i++) {
            hex.append(digit);
        }
        return new TrackEntry(TrackId.parseOrNull(hex.toString()), "t-" + digit + ".ogg", 1000L, 60_000L, codec);
    }

    private static List<TrackEntry> sample() {
        List<TrackEntry> list = new ArrayList<TrackEntry>();
        list.add(entry('a', Codec.VORBIS));
        list.add(entry('b', Codec.OPUS));
        list.add(entry('c', Codec.UNKNOWN));
        list.add(entry('d', Codec.OPUS));
        return list;
    }

    @Test
    public void opusCapabilitySeesEverything() {
        List<TrackEntry> visible = CatalogFilter.visible(sample(), Capability.OPUS);
        assertEquals(4, visible.size());
        assertEquals(0, CatalogFilter.hiddenCount(sample(), Capability.OPUS));
    }

    @Test
    public void noCapabilityHidesOnlyOpus() {
        List<TrackEntry> visible = CatalogFilter.visible(sample(), Capability.NONE);
        assertEquals(2, visible.size());
        for (TrackEntry entry : visible) {
            assertFalse("Opus 不该出现在老客户端的列表里", entry.needsOpus());
        }
        assertEquals(2, CatalogFilter.hiddenCount(sample(), Capability.NONE));
    }

    @Test
    public void unknownCodecStaysVisible() {
        // 认不出的编码照旧显示：藏起来会让"文件坏了"变成"歌消失了"
        List<TrackEntry> visible = CatalogFilter.visible(sample(), Capability.NONE);
        boolean hasUnknown = false;
        for (TrackEntry entry : visible) {
            if (entry.codec() == Codec.UNKNOWN) {
                hasUnknown = true;
            }
        }
        assertTrue(hasUnknown);
    }

    @Test
    public void unknownBitsDoNotGrantOpus() {
        // 未来客户端可能报别的位；没报 OPUS 位就是不会解——不能因为"有别的位"就放行
        assertEquals(2, CatalogFilter.visible(sample(), 0x80).size());
        assertFalse(Capability.hasOpus(0x80));
    }

    @Test
    public void emptyAndNullAreSafe() {
        assertEquals(0, CatalogFilter.visible(null, Capability.NONE).size());
        assertEquals(0, CatalogFilter.visible(new ArrayList<TrackEntry>(), Capability.NONE).size());
        assertEquals(0, CatalogFilter.hiddenCount(null, Capability.NONE));
        assertEquals(0, CatalogFilter.opusCount(null));
    }

    @Test
    public void opusCount() {
        assertEquals(2, CatalogFilter.opusCount(sample()));
    }

    @Test
    public void withDurationKeepsCodec() {
        TrackEntry opus = entry('b', Codec.OPUS);
        TrackEntry updated = opus.withDuration(123_456L);
        assertEquals(Codec.OPUS, updated.codec());
        assertEquals(123_456L, updated.durationMs());
        assertEquals(opus.id(), updated.id());
    }

    @Test
    public void defaultConstructorIsVorbis() {
        TrackEntry plain = new TrackEntry(entry('a', Codec.VORBIS).id(), "x.ogg", 1L, 1000L);
        assertEquals(Codec.VORBIS, plain.codec());
        assertFalse(plain.needsOpus());
    }

    @Test
    public void parseIsLenientAndDefaultsToVorbis() {
        assertEquals(Codec.OPUS, Codec.parse("opus"));
        assertEquals(Codec.OPUS, Codec.parse("OPUS"));
        assertEquals(Codec.VORBIS, Codec.parse("vorbis"));
        assertEquals(Codec.VORBIS, Codec.parse(null));
        // 认不出的字符串按 Vorbis：宁可让老曲目对所有人可见，也不要把它们误标成 Opus 藏起来
        assertEquals(Codec.VORBIS, Codec.parse("flac"));
    }

    @Test
    public void describeReadsLikeLog() {
        assertEquals("none", Capability.describe(Capability.NONE));
        assertEquals("opus", Capability.describe(Capability.OPUS));
        assertEquals("opus+0x80", Capability.describe(Capability.OPUS | 0x80));
    }

    @Test
    public void orderIsPreserved() {
        List<TrackEntry> visible = CatalogFilter.visible(sample(), Capability.NONE);
        assertEquals(Arrays.asList("t-a.ogg", "t-c.ogg"),
            Arrays.asList(visible.get(0).name(), visible.get(1).name()));
    }
}
