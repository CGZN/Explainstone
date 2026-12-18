package com.ginka.explainstone.media;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 分批列表的重组（列表分批接收，条目带 id）。这里的错都是**静默**的：拼错偏移只会得到"少一首"。
 */
public class CatalogAssemblerTest {

    @Test
    public void singleBatchCompletes() {
        CatalogAssembler assembler = new CatalogAssembler();
        List<TrackEntry> done = assembler.accept(3, 2, 0, entries("a", "b"));
        assertNotNull(done);
        assertEquals(2, done.size());
        assertEquals("a", done.get(0).name());
        assertEquals(idOf("a"), done.get(0).id());
    }

    @Test
    public void twoBatchesCompleteInOrder() {
        CatalogAssembler assembler = new CatalogAssembler();
        assertNull(assembler.accept(1, 3, 0, entries("a", "b")));
        assertEquals(2, assembler.received());
        List<TrackEntry> done = assembler.accept(1, 3, 2, entries("c"));
        assertNotNull(done);
        assertEquals(3, done.size());
        assertEquals("c", done.get(2).name());
    }

    @Test
    public void emptyCatalogCompletesImmediately() {
        // total=0 是合法的"列表为空"，不是畸形包
        CatalogAssembler assembler = new CatalogAssembler();
        List<TrackEntry> done = assembler.accept(1, 0, 0, Collections.<TrackEntry>emptyList());
        assertNotNull(done);
        assertEquals(0, done.size());
    }

    @Test
    public void gapDropsPartialDataAndWaitsForFullList() {
        CatalogAssembler assembler = new CatalogAssembler();
        assembler.accept(1, 5, 0, entries("a", "b"));
        // 中间丢了一批，直接来了 offset=4 的批：不能把它拼在已有的 2 条后面
        assertNull(assembler.accept(1, 5, 4, entries("e")));
        assertEquals("丢批后必须清空，不能拼出半截列表", 0, assembler.received());
        // 重新从 0 开始的那份要能正常收完
        List<TrackEntry> done = assembler.accept(1, 2, 0, entries("x", "y"));
        assertNotNull(done);
        assertEquals(2, done.size());
        assertEquals("x", done.get(0).name());
    }

    @Test
    public void versionChangeDiscardsOldData() {
        CatalogAssembler assembler = new CatalogAssembler();
        assembler.accept(1, 5, 0, entries("a", "b"));
        // 版本变成 2：旧的两条必须丢掉，否则新列表会带着旧尾巴
        assertNull(assembler.accept(2, 2, 0, entries("c")));
        List<TrackEntry> done = assembler.accept(2, 2, 1, entries("d"));
        assertNotNull(done);
        assertEquals(2, done.size());
        assertEquals("c", done.get(0).name());
        assertEquals("d", done.get(1).name());
    }

    @Test
    public void batchLargerThanTotalStillCompletes() {
        CatalogAssembler assembler = new CatalogAssembler();
        List<TrackEntry> done = assembler.accept(1, 1, 0, entries("a", "b"));
        assertNotNull(done);
        assertEquals(2, done.size());
    }

    @Test
    public void negativeTotalIsIgnored() {
        CatalogAssembler assembler = new CatalogAssembler();
        assertNull(assembler.accept(1, -2, 0, null));
        assertEquals(0, assembler.received());
    }

    @Test
    public void resetAllowsAFreshList() {
        CatalogAssembler assembler = new CatalogAssembler();
        assembler.accept(1, 3, 0, entries("a"));
        assembler.reset();
        assertEquals(-1, assembler.version());
        assertEquals(0, assembler.received());
    }

    /** id 必须原样带过来：b2 之后客户端全靠它去要文件，掉了 id 就等于列表没同步。 */
    @Test
    public void keepsIdsAcrossBatches() {
        CatalogAssembler assembler = new CatalogAssembler();
        assembler.accept(7, 2, 0, entries("intro"));
        List<TrackEntry> done = assembler.accept(7, 2, 1, entries("outro"));
        assertNotNull(done);
        assertTrue(done.get(0).id().equals(idOf("intro")));
        assertTrue(done.get(1).id().equals(idOf("outro")));
    }

    /** G9-I2：total 极大或超过曲库上限时整份作废，并清掉正在拼的旧数据。 */
    @Test
    public void totalAboveLimitIsRejectedAndPartialDataDiscarded() {
        CatalogAssembler assembler = new CatalogAssembler();
        assembler.accept(1, 5, 0, entries("a"));
        assertEquals(1, assembler.received());
        assertNull("total 极大必须拒收",
            assembler.accept(1, Integer.MAX_VALUE, 0, entries("b")));
        assertEquals("超限后旧半份必须清掉", 0, assembler.received());
        assertNull("超过曲库上限必须拒收",
            assembler.accept(1, CatalogAssembler.MAX_ENTRIES + 1, 0, entries("c")));
        assertEquals(0, assembler.received());
    }

    /** G9-I2：累计条数超过曲库上限同样整份作废，不能只靠单包 512 条上限。 */
    @Test
    public void accumulatedEntriesAboveLimitAreDiscarded() {
        CatalogAssembler assembler = new CatalogAssembler();
        List<TrackEntry> huge = new ArrayList<TrackEntry>();
        for (int i = 0; i < CatalogAssembler.MAX_ENTRIES + 1; i++) {
            huge.add(new TrackEntry(idOf("t" + i), "t" + i + ".ogg", 1L, 0L));
        }
        assertNull(assembler.accept(1, CatalogAssembler.MAX_ENTRIES, 0, huge));
        assertEquals(0, assembler.received());
    }

    @Test
    public void limitStillAllowsOversizedBatchWithinCap() {
        CatalogAssembler assembler = new CatalogAssembler();
        List<TrackEntry> done = assembler.accept(1, 1, 0, entries("a", "b"));
        assertNotNull("既有超发契约不能因为上限被破坏", done);
        assertEquals(2, done.size());
    }

    /** 按名字造一个稳定的 40 位十六进制 id：测试只关心"同名字同 id"，不关心它像不像真 sha1。 */
    static TrackId idOf(String name) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            char c = name.charAt(i % name.length());
            builder.append(Character.forDigit((c + i) & 0xF, 16));
        }
        return TrackId.of(builder.toString());
    }

    private static List<TrackEntry> entries(String... names) {
        List<TrackEntry> list = new ArrayList<TrackEntry>();
        for (String name : names) {
            list.add(new TrackEntry(idOf(name), name, 100L, 0L));
        }
        return list;
    }

}
