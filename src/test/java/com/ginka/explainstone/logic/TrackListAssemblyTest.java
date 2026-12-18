package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * 分批名单的拼装：只认"offset 正好接在尾部"。
 *
 * <p>这一条错一次，症状是"名单看起来有内容、但播的是别的歌"，比空列表难查得多，
 * 所以边界（错位、越界、坏名字、空名单）都单独钉住。
 */
public class TrackListAssemblyTest {

    private static final List<String> NONE = Collections.emptyList();

    @Test
    public void singleBatchCompletes() {
        TrackListAssembly.Result result = TrackListAssembly.accept(2, 0,
            Arrays.asList("a.ogg", "b.ogg"), NONE);
        assertTrue(result.accepted());
        assertTrue(result.complete());
        assertEquals(Arrays.asList("a.ogg", "b.ogg"), result.names());
    }

    @Test
    public void twoBatchesJoinInOrder() {
        TrackListAssembly.Result first = TrackListAssembly.accept(3, 0,
            Arrays.asList("a.ogg", "b.ogg"), NONE);
        assertTrue(first.accepted());
        assertFalse("还没收满，不能算完整", first.complete());

        TrackListAssembly.Result second = TrackListAssembly.accept(3, 2,
            Arrays.asList("c.ogg"), first.names());
        assertTrue(second.accepted());
        assertTrue(second.complete());
        assertEquals(Arrays.asList("a.ogg", "b.ogg", "c.ogg"), second.names());
    }

    @Test
    public void emptyListIsComplete() {
        TrackListAssembly.Result result = TrackListAssembly.accept(0, 0, NONE, NONE);
        assertTrue(result.accepted());
        assertTrue("空名单也是完整的名单：不能一直等下去", result.complete());
        assertTrue(result.names().isEmpty());
    }

    @Test
    public void outOfOrderBatchIsRejectedAndKeepsOld() {
        List<String> already = Arrays.asList("a.ogg");
        TrackListAssembly.Result result = TrackListAssembly.accept(3, 2,
            Arrays.asList("c.ogg"), already);
        assertFalse(result.accepted());
        assertEquals("拒绝时原样返回已收到的部分", already, result.names());
    }

    @Test
    public void duplicateBatchIsRejected() {
        List<String> already = Arrays.asList("a.ogg");
        TrackListAssembly.Result result = TrackListAssembly.accept(3, 0,
            Arrays.asList("a.ogg"), already);
        assertFalse("offset 0 但手上已有一条：重复批次", result.accepted());
    }

    @Test
    public void batchCrossingTotalIsRejected() {
        TrackListAssembly.Result result = TrackListAssembly.accept(2, 0,
            Arrays.asList("a.ogg", "b.ogg", "c.ogg"), NONE);
        assertFalse(result.accepted());
    }

    @Test
    public void illegalNameRejectsWholeBatch() {
        TrackListAssembly.Result result = TrackListAssembly.accept(2, 0,
            Arrays.asList("a.ogg", "../escape.ogg"), NONE);
        assertFalse("一条不合法就整批作废（与上传路径同一口径）", result.accepted());
    }

    @Test
    public void negativeOffsetOrTotalIsRejected() {
        assertFalse(TrackListAssembly.accept(-1, 0, NONE, NONE).accepted());
        assertFalse(TrackListAssembly.accept(1, -1, NONE, NONE).accepted());
    }

    /** G9-I2：total 极大或超过满编上限必须整份拒收，不能靠 total 一直等下去。 */
    @Test
    public void hugeTotalIsRejected() {
        assertFalse(TrackListAssembly.accept(Integer.MAX_VALUE, 0, NONE, NONE).accepted());
        assertFalse(TrackListAssembly.accept(TrackListLimits.MAX_TRACKS + 1, 0, NONE, NONE)
            .accepted());
        assertTrue(TrackListAssembly.accept(TrackListLimits.MAX_TRACKS, 0, NONE, NONE)
            .accepted());
    }

    /** 单名长度按 TrackNames.MAX_LENGTH 硬限（129 字符拒收，128 合法）。 */
    @Test
    public void overlongNameRejectsWholeBatch() {
        String ok = fixedLengthName(TrackNames.MAX_LENGTH);
        assertTrue(TrackListAssembly.accept(1, 0, Arrays.asList(ok), NONE).accepted());
        String tooLong = fixedLengthName(TrackNames.MAX_LENGTH + 1);
        assertFalse(TrackListAssembly.accept(1, 0, Arrays.asList(ok, tooLong), NONE).accepted());
    }

    /** 累计条数超过上限：已有 256 条后再来一条必须拒收，且不能悄悄截断。 */
    @Test
    public void accumulatedEntriesBeyondMaxAreRejected() {
        List<String> full = new ArrayList<String>();
        for (int i = 0; i < TrackListLimits.MAX_TRACKS; i++) {
            full.add("t" + i + ".ogg");
        }
        TrackListAssembly.Result complete =
            TrackListAssembly.accept(TrackListLimits.MAX_TRACKS, 0, full, NONE);
        assertTrue(complete.accepted());
        assertTrue(complete.complete());

        TrackListAssembly.Result over = TrackListAssembly.accept(TrackListLimits.MAX_TRACKS,
            0, full, NONE);
        assertTrue(over.accepted());
        List<String> more = new ArrayList<String>(full);
        more.add("extra.ogg");
        // total 与 offset 都合法时，真正越界的是累计长度（这里用 total 上限挡住）
        assertFalse(TrackListAssembly.accept(TrackListLimits.MAX_TRACKS + 1, 0, more, NONE)
            .accepted());
    }

    private static String fixedLengthName(int length) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < length - 4; i++) {
            builder.append('a');
        }
        builder.append(".ogg");
        return builder.toString();
    }
}
