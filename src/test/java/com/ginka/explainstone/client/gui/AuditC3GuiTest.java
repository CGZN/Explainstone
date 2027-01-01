package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * 6.7.4 审计主界面（AUD-C3-1 / C3-2 / C3-5 / C3-7 / C3-9）的纯判据单测。
 */
public class AuditC3GuiTest {

    // ---- AUD-C3-1: 空串 / 非法输入不回落默认值发包 ----

    @Test
    public void fieldParseRejectsEmptyAndInvalidInsteadOfDefault() {
        assertNull(SpeakerScreen.parseFieldValue("", 0, 100));
        assertNull(SpeakerScreen.parseFieldValue("   ", 0, 100));
        assertNull(SpeakerScreen.parseFieldValue("abc", 0, 100));
        assertNull(SpeakerScreen.parseFieldValue(null, 0, 100));
        assertEquals(Integer.valueOf(42), SpeakerScreen.parseFieldValue(" 42 ", 0, 100));
        assertEquals(Integer.valueOf(0), SpeakerScreen.parseFieldValue("-5", 0, 100));
        assertEquals(Integer.valueOf(100), SpeakerScreen.parseFieldValue("150", 0, 100));
        assertEquals(Integer.valueOf(32), SpeakerScreen.parseFieldValue("32", 8, 48));
        assertEquals(Integer.valueOf(8), SpeakerScreen.parseFieldValue("1", 8, 48));
        assertEquals(Integer.valueOf(48), SpeakerScreen.parseFieldValue("99", 8, 48));
    }

    // ---- AUD-C3-2: 未编辑时按新快照重种，编辑后不覆盖 ----

    @Test
    public void snapshotReseedsOnlyWhileDraftIsUntouched() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b", "c"));

        assertTrue(selection.seedFromSnapshot(names("a", "b")));
        assertTrue(selection.seeded());
        assertEquals(names("a", "b"), selection.list());
        assertFalse("内容一致不重排", selection.seedFromSnapshot(names("a", "b")));

        // 跨出广播范围期间别人改了列表：新快照到达、草稿没动过 → 重种
        assertTrue("未编辑时新快照应重种", selection.seedFromSnapshot(names("b", "c")));
        assertEquals(names("b", "c"), selection.list());

        // 玩家动过草稿后，快照不再覆盖
        selection.toggle("a");
        assertFalse(selection.seedFromSnapshot(names("b")));
        assertTrue(selection.isChecked("a"));

        // 全局同步 resetDraft 后恢复可重种
        selection.resetDraft();
        assertFalse(selection.seeded());
        assertTrue(selection.seedFromSnapshot(names("c")));
        assertEquals(names("c"), selection.list());

        assertFalse("null 快照不动草稿", selection.seedFromSnapshot(null));
        assertEquals(names("c"), selection.list());
    }

    // ---- AUD-C3-7: 目录不可信时取消勾选不留幽灵行 ----

    @Test
    public void uncheckingUnknownRowRemovesItFromRows() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(Collections.<String>emptyList(), false);
        assertTrue(selection.seed(names("a")));
        assertEquals(names("a"), selection.rows());

        selection.toggle("a");
        assertFalse(selection.isChecked("a"));
        assertFalse("取消勾选后不在目录里的行不该还留在 rows", selection.rows().contains("a"));
        assertTrue(selection.rows().isEmpty());
    }

    @Test
    public void checkingUnknownNameStillShowsItsRow() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(Collections.<String>emptyList(), false);
        selection.toggle("ghost");
        assertTrue(selection.isChecked("ghost"));
        assertEquals(names("ghost"), selection.rows());
        assertFalse("目录不可信时不标缺失", selection.isMissing("ghost"));
    }

    // ---- AUD-C3-5: 可见行变多时 scroll 夹回 ----

    @Test
    public void scrollClampsWhenVisibleRowsGrow() {
        assertEquals(0, RowList.clampScroll(3, 10, 10));
        assertEquals(1, RowList.clampScroll(3, 10, 9));
        assertEquals(2, RowList.clampScroll(2, 12, 10));
    }

    // ---- AUD-C3-9: 鼠标在 listTop 上方（含紧邻的 listTop-1）不命中任何行 ----

    @Test
    public void indexAtAboveListTopReturnsMinusOne() {
        assertEquals(-1, RowList.indexAt(95, 100, 0, 5));
        assertEquals(-1, RowList.indexAt(99, 100, 0, 5));
        assertEquals("scroll 非零时更不能把上方像素算成 scroll 那一行",
            -1, RowList.indexAt(99, 100, 2, 5));
        assertEquals(2, RowList.indexAt(100, 100, 2, 5));
        assertEquals(-1, RowList.indexAt(100, 100, 0, 0));
    }

    private static List<String> names(String... values) {
        return Arrays.asList(values);
    }
}
