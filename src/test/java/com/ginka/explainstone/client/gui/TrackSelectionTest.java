package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * {@link TrackSelection}：勾选、缺失项、全选 / 清除 / 反选。
 *
 * <p>这里是主界面最容易出"静默改玩家设置"的地方，所以覆盖三类边界：勾着的歌在下一次目录
 * 刷新里消失了怎么处理、反选时缺失项算不算一行、回执带回目录里没有的名字之后列表还看得见吗。
 */
public class TrackSelectionTest {

    private static List<String> names(String... values) {
        return Arrays.asList(values);
    }

    @Test
    public void rowsFollowCatalogOrder() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("b", "a", "c"));
        assertEquals(names("b", "a", "c"), selection.rows());
        assertTrue(selection.isEmpty());
    }

    @Test
    public void toggleChecksAndUnchecks() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.toggle("a");
        assertTrue(selection.isChecked("a"));
        assertEquals(1, selection.size());
        selection.toggle("a");
        assertFalse(selection.isChecked("a"));
        assertEquals(0, selection.size());
    }

    @Test
    public void missingSelectionStaysVisibleButMarked() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.toggle("a");
        // 服务端把 a 删了：勾选不静默丢，而是补在末尾并标成缺失
        selection.updateCatalog(names("b"));
        assertEquals(names("b", "a"), selection.rows());
        assertTrue(selection.isMissing("a"));
        assertTrue(selection.isChecked("a"));
    }

    @Test
    public void uncheckingMissingRowDropsItFromList() {
        TrackSelection selection = new TrackSelection();
        // 缺失项来自方块的列表：打开界面时它被 seed 进来（和现场一样），不是玩家手点的
        selection.updateCatalog(names("a", "b"));
        selection.seed(names("a", "b"));
        selection.updateCatalog(names("b"));
        assertEquals(2, selection.rows().size());
        selection.toggle("a");
        assertEquals(names("b"), selection.rows());
        assertFalse(selection.isMissing("a"));
        // 界面点这一下之后发出去的就是这份（缺失项已不在里面，其余勾选一个不丢）
        assertEquals(names("b"), selection.list());
    }

    /**
     * 点掉一个缺失项是"本地先删行、再发整份提交"；回执不来（拒收 / 超时）时界面按方块快照
     * 还原，这一行要能回到列表里。
     *
     * <p>{@code seed} 只种一次，重开界面才会重新拿到方块的列表——所以还原这一步没做的话，
     * 那一行会一直隐身，玩家看到的是"点了一下，歌没了，方块里其实还在"。
     */
    @Test
    public void rollbackAfterRejectedRemovalBringsTheRowBack() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.seed(names("a", "b"));
        selection.updateCatalog(names("b"));
        // 点掉缺失项：本地立刻没这一行了（整份提交已经发出去）
        selection.toggle("a");
        assertEquals(names("b"), selection.rows());
        // 服务端拒收 / 超时：界面拿快照填回去（SpeakerScreen#rollbackRemovedMissing）
        selection.replaceWith(names("a", "b"));
        assertEquals(names("b", "a"), selection.rows());
        assertTrue(selection.isMissing("a"));
        assertTrue(selection.isChecked("a"));
    }

    @Test
    public void selectAllTakesEveryVisibleRow() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b", "c"));
        selection.selectAll();
        assertEquals(3, selection.size());
        assertEquals(names("a", "b", "c"), selection.list());
        // 再点一次不会重复
        selection.selectAll();
        assertEquals(3, selection.size());
    }

    @Test
    public void clearDropsEverythingIncludingMissingRows() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.selectAll();
        selection.updateCatalog(names("b"));
        assertEquals(2, selection.rows().size());
        selection.clear();
        assertTrue(selection.isEmpty());
        assertEquals(names("b"), selection.rows());
    }

    @Test
    public void invertTurnsTheWholeListAround() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b", "c", "d"));
        selection.toggle("b");
        selection.invert();
        assertEquals(names("a", "c", "d"), selection.list());
        // 再反选一次回到原样
        selection.invert();
        assertEquals(names("b"), selection.list());
    }

    @Test
    public void invertUnchecksMissingRowsToo() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.toggle("a");
        selection.updateCatalog(names("b"));
        // 可见行 = [b, a(缺失)]；a 勾着 → 反选后只剩 b
        selection.invert();
        assertEquals(names("b"), selection.list());
        assertEquals(names("b"), selection.rows());
    }

    @Test
    public void seedOnlyFillsOnceAndOnlyWhenEmpty() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        assertTrue(selection.seed(names("a")));
        assertTrue(selection.seeded());
        // 已经种过：快照再来一份也不覆盖（玩家可能刚改过）
        assertFalse(selection.seed(names("b")));
        assertEquals(names("a"), selection.list());
    }

    @Test
    public void seedDoesNothingWhenPlayerAlreadyTickedSomething() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"));
        selection.toggle("b");
        assertFalse(selection.seed(names("a")));
        assertEquals(names("b"), selection.list());
    }

    @Test
    public void seedKeepsTracksThatAreNotInTheCatalog() {
        // 方块的列表可以包含目录里没有的名字（服务端保留缺失项）：打开界面时要看得见
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a"));
        selection.seed(names("a", "gone"));
        assertEquals(names("a", "gone"), selection.rows());
        assertTrue(selection.isMissing("gone"));
    }

    @Test
    public void replaceWithReceiptWins() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b", "c"));
        selection.selectAll();
        selection.replaceWith(names("c", "x"));
        assertEquals(names("c", "x"), selection.list());
        assertTrue(selection.isMissing("x"));
        assertTrue(selection.seeded());
    }

    @Test
    public void duplicateCatalogEntriesAreIgnored() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "a", "b"));
        assertEquals(names("a", "b"), selection.rows());
    }

    @Test
    public void nullCatalogMeansEmptyList() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(null);
        assertEquals(Collections.emptyList(), selection.rows());
    }

    /**
     * 4.3.12：目录**不可信**时（还没拿到列表 / 服务端说索引不可用）空名字集合不能当成
     * "一首都不在目录里"——否则界面会把方块列表里的每一首标成「已不在目录」，
     * 而这正是用户实测报的"隔一段时间全部变为已删除"。
     */
    @Test
    public void unknownCatalogDoesNotMarkRowsMissing() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b"), true);
        selection.seed(names("a"));
        // 服务端暂时给不了目录：名字集合空，但这一首只是"不知道"，不是"没有了"
        selection.updateCatalog(Collections.<String>emptyList(), false);
        assertEquals(names("a"), selection.rows());
        assertFalse(selection.isMissing("a"));
        // 目录真的到了、里面没有它：这时才判缺失
        selection.updateCatalog(Collections.<String>emptyList(), true);
        assertEquals(names("a"), selection.rows());
        assertTrue(selection.isMissing("a"));
    }

    /** 同一份目录，只把"可信"翻成 true 也要重算（界面靠它从"未知"切到"已判定"）。 */
    @Test
    public void trustFlipRecomputesRows() {
        TrackSelection selection = new TrackSelection();
        selection.seed(names("x", "y"));
        assertFalse(selection.isMissing("x"));
        selection.updateCatalog(Collections.<String>emptyList(), true);
        assertTrue(selection.isMissing("x"));
        assertTrue(selection.isMissing("y"));
    }

    /**
     * 全局同步之后，**已提交的列表要能回到界面上**。
     *
     * <p>只调 {@link TrackSelection#clear()} 的话 `seeded` 仍是 true，{@code seed} 从此再也不填——
     * 用户看到的就是"按一下全局同步，列表清成 0 首，只有关掉重开才回来"。
     * {@code resetDraft} 丢掉未提交的勾选、但把"可以再种一次"放出来。
     */
    @Test
    public void resetDraftDropsEditsButLetsSnapshotSeedCommittedListBack() {
        TrackSelection selection = new TrackSelection();
        selection.updateCatalog(names("a", "b", "c"));
        // 打开界面：快照把方块已提交的列表种进来
        assertTrue(selection.seed(names("a", "b")));
        // 玩家勾了一个还没提交的
        selection.toggle("c");
        assertEquals(names("a", "b", "c"), selection.list());

        selection.resetDraft();
        assertTrue("未提交的草稿要丢掉", selection.isEmpty());
        assertFalse("必须允许下一份快照重新填", selection.seeded());
        // 全局同步会立刻请求一份方块快照：到了就填回"已提交"的那一份
        assertTrue(selection.seed(names("a", "b")));
        assertEquals(names("a", "b"), selection.list());
        assertTrue(selection.seeded());
        // 之后仍然遵守"只填一次"：玩家改过就不再被快照覆盖
        selection.toggle("c");
        assertFalse(selection.seed(names("a", "b")));
        assertEquals(names("a", "b", "c"), selection.list());
    }
}
