package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.util.math.BlockPos;

import org.junit.Test;

/**
 * {@code SourceRegistry.reconcile} 的三条不变量：一块一个组、曲目没变不重建、名字查不到不丢组。
 *
 * <p>为什么这几条要钉住：拆 {@code SpeakerPlayback} 的时候，最先被"顺手优化"掉的就是它们——
 * 比如把同曲的两块合成一个组（进度互相拽）、或者每 tick 重建一次组（听着像每隔几 tick 从头来一下）。
 * 这些 bug 都不会崩、也不会打日志，只有听感上偶尔不对，事后极难查。
 */
public class SourceRegistryTest {

    private static BlockPos p(int x, int y, int z) {
        return new BlockPos(x, y, z);
    }

    private static Map<BlockPos, String> existing(Object... pairs) {
        Map<BlockPos, String> map = new LinkedHashMap<BlockPos, String>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((BlockPos) pairs[i], (String) pairs[i + 1]);
        }
        return map;
    }

    private static List<SourceRegistry.Live> live(Object... pairs) {
        List<SourceRegistry.Live> list = new ArrayList<SourceRegistry.Live>();
        for (int i = 0; i < pairs.length; i += 2) {
            list.add(new SourceRegistry.Live((BlockPos) pairs[i], (String) pairs[i + 1]));
        }
        return list;
    }

    @Test
    public void twoSpeakersOnSameTrackAreTwoSources() {
        // 同一首在两块方块上 = 两个组，**不能合并**
        BlockPos a = p(0, 64, 0);
        BlockPos b = p(5, 64, 0);
        SourceRegistry.Plan plan = SourceRegistry.reconcile(
            live(a, "song", b, "song"), Collections.<BlockPos, String>emptyMap());
        assertEquals(2, plan.create.size());
        assertEquals(a, plan.create.get(0).pos);
        assertEquals(b, plan.create.get(1).pos);
        assertTrue(plan.replace.isEmpty());
        assertTrue(plan.drop.isEmpty());
    }

    @Test
    public void unchangedTrackIsNotRebuilt() {
        // 曲目没变：一个动作都不该有（重建会丢掉已播位置）
        BlockPos a = p(0, 64, 0);
        SourceRegistry.Plan plan = SourceRegistry.reconcile(
            live(a, "song"), existing(a, "song"));
        assertTrue(plan.isEmpty());
    }

    @Test
    public void changedTrackIsReplaced() {
        BlockPos a = p(0, 64, 0);
        SourceRegistry.Plan plan = SourceRegistry.reconcile(
            live(a, "next"), existing(a, "song"));
        assertEquals(1, plan.replace.size());
        assertEquals("next", plan.replace.get(0).track);
        assertTrue(plan.create.isEmpty());
        assertTrue(plan.drop.isEmpty());
    }

    @Test
    public void missingFromLiveIsDropped() {
        // 暂停 / 走出范围 / 方块被挖掉：这一 tick 不在 live 里就是丢
        BlockPos a = p(0, 64, 0);
        SourceRegistry.Plan plan = SourceRegistry.reconcile(
            Collections.<SourceRegistry.Live>emptyList(), existing(a, "song"));
        assertEquals(1, plan.drop.size());
        assertEquals(a, plan.drop.get(0));
        assertTrue(plan.create.isEmpty());
        assertTrue(plan.replace.isEmpty());
    }

    @Test
    public void unknownTrackKeepsExistingGroup() {
        // 名字一时查不到（名单重拉 / TE 被重置）：保留旧组，**不换也不丢**
        BlockPos a = p(0, 64, 0);
        SourceRegistry.Plan plan = SourceRegistry.reconcile(
            live(a, null), existing(a, "song"));
        assertTrue(plan.isEmpty());
    }

    @Test
    public void duplicatePosCountsOnce() {
        BlockPos a = p(0, 64, 0);
        SourceRegistry.Plan plan = SourceRegistry.reconcile(
            live(a, "song", a, "song"), Collections.<BlockPos, String>emptyMap());
        assertEquals(1, plan.create.size());
        assertSame(a, plan.create.get(0).pos);
    }

    @Test
    public void mixedTickFillsAllThreeLists() {
        // 一块换歌、一块照旧、一块消失、一块新增：四个位置各进一个列表
        BlockPos kept = p(0, 64, 0);
        BlockPos changed = p(1, 64, 0);
        BlockPos gone = p(2, 64, 0);
        BlockPos added = p(3, 64, 0);
        SourceRegistry.Plan plan = SourceRegistry.reconcile(
            live(kept, "a", changed, "c", added, "d"),
            existing(kept, "a", changed, "b", gone, "x"));
        assertEquals(1, plan.create.size());
        assertEquals(added, plan.create.get(0).pos);
        assertEquals(1, plan.replace.size());
        assertEquals(changed, plan.replace.get(0).pos);
        assertEquals(1, plan.drop.size());
        assertEquals(gone, plan.drop.get(0));
        assertFalse(plan.isEmpty());
    }
}
