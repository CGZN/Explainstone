package com.ginka.explainstone.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

import com.ginka.explainstone.download.FetchPlanner.Demand;
import com.ginka.explainstone.download.FetchPlanner.Kind;
import com.ginka.explainstone.download.FetchPlanner.Playlist;
import com.ginka.explainstone.download.FetchPlanner.State;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.speaker.PlayMode;

/** 取回需求规划：播放列表顺序、去重、别名与手动优先级。 */
public class FetchPlannerTest {

    @Test
    public void sequencePlaylistOrdersCurrentThenFollowing() {
        List<Demand> plan = FetchPlanner.plan(input(
            Collections.singletonList(pl(1, PlayMode.SEQUENCE, State.PLAYING, "A", "B", "C", "D")),
            Collections.<String>emptyList(), Collections.<TrackId>emptySet(), "A", "B", "C", "D"),
            null);

        assertEquals(Arrays.asList("B", "C", "D"), names(plan));
        assertEquals(Kind.CURRENT, plan.get(0).kind());
        assertEquals(0, plan.get(0).distance());
        assertEquals(Kind.UPCOMING, plan.get(1).kind());
        assertEquals(1, plan.get(1).distance());
        assertEquals(2, plan.get(2).distance());
        assertTrue(plan.get(0).playing());
    }

    @Test
    public void tracksBeforeCurrentAreNotPrefetched() {
        List<Demand> plan = FetchPlanner.plan(input(
            Collections.singletonList(pl(1, PlayMode.SEQUENCE, State.PLAYING, "A", "B", "C")),
            Collections.<String>emptyList(), Collections.<TrackId>emptySet(), "A", "B", "C"),
            null);

        assertEquals(Arrays.asList("B", "C"), names(plan));
        for (Demand demand : plan) {
            assertTrue(!demand.name().equals("A"));
        }
    }

    @Test
    public void repeatOneCurrentFirstThenFollowingAsLowPrefetch() {
        List<Demand> plan = FetchPlanner.plan(input(
            Collections.singletonList(pl(1, PlayMode.REPEAT_ONE, State.PLAYING, "A", "B", "C")),
            Collections.<String>emptyList(), Collections.<TrackId>emptySet(), "A", "B", "C"),
            null);

        assertEquals(Arrays.asList("B", "C"), names(plan));
        assertEquals(Kind.CURRENT, plan.get(0).kind());
        assertEquals(Kind.LOW_PREFETCH, plan.get(1).kind());
        assertEquals(1, plan.get(1).distance());
    }

    @Test
    public void sequenceUpcomingBeatsRepeatOneLowPrefetch() {
        List<Playlist> lists = new ArrayList<Playlist>();
        lists.add(pl(0, PlayMode.REPEAT_ONE, State.PLAYING, "A", "B"));
        lists.add(pl(0, PlayMode.SEQUENCE, State.PLAYING, "X", "Y"));
        List<Demand> plan = FetchPlanner.plan(input(lists, Collections.<String>emptyList(),
            Collections.<TrackId>emptySet(), "A", "B", "X", "Y"), null);

        assertEquals(Arrays.asList("A", "X", "Y", "B"), names(plan));
        assertEquals(Kind.UPCOMING, demand(plan, "Y").kind());
        assertEquals(Kind.LOW_PREFETCH, demand(plan, "B").kind());
    }

    @Test
    public void sameIdAcrossSnapshotsKeepsBestPosition() {
        List<Playlist> lists = new ArrayList<Playlist>();
        lists.add(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A", "B"));
        lists.add(pl(0, PlayMode.SEQUENCE, State.PLAYING, "B", "C"));
        List<Demand> plan = FetchPlanner.plan(input(lists, Collections.<String>emptyList(),
            Collections.<TrackId>emptySet(), "A", "B", "C"), null);

        assertEquals(Arrays.asList("A", "B", "C"), names(plan));
        assertEquals(Kind.CURRENT, demand(plan, "B").kind());
        assertEquals(0, demand(plan, "B").distance());
        int count = 0;
        for (Demand demand : plan) {
            if (demand.name().equals("B")) {
                count++;
            }
        }
        assertEquals(1, count);
    }

    @Test
    public void playingSortsBeforePausedAtSameDistance() {
        List<Playlist> lists = new ArrayList<Playlist>();
        lists.add(pl(0, PlayMode.SEQUENCE, State.PLAYING, "P1", "P2"));
        lists.add(pl(0, PlayMode.SEQUENCE, State.PAUSED, "Q1", "Q2"));
        List<Demand> plan = FetchPlanner.plan(input(lists, Collections.<String>emptyList(),
            Collections.<TrackId>emptySet(), "P1", "P2", "Q1", "Q2"), null);

        assertEquals(Arrays.asList("P1", "Q1", "P2", "Q2"), names(plan));
        assertTrue(demand(plan, "Q1").playing() == false);
    }

    @Test
    public void distanceComesBeforePlayingStateForUpcoming() {
        List<Playlist> lists = new ArrayList<Playlist>();
        lists.add(pl(0, PlayMode.SEQUENCE, State.PLAYING, "X", "Y", "Z"));
        lists.add(pl(0, PlayMode.SEQUENCE, State.PAUSED, "A", "B"));
        List<Demand> plan = FetchPlanner.plan(input(lists, Collections.<String>emptyList(),
            Collections.<TrackId>emptySet(), "X", "Y", "Z", "A", "B"), null);

        // 当前曲目先按 playing 排序；即将播放先按距离，再按 playing，再按名字。
        List<String> upcoming = new ArrayList<String>();
        for (Demand demand : plan) {
            if (demand.kind() == Kind.UPCOMING) {
                upcoming.add(demand.name());
            }
        }
        assertEquals(Arrays.asList("Y", "B", "Z"), upcoming);
    }

    @Test
    public void stoppedAndEmptySnapshotsProduceNothing() {
        List<Playlist> lists = new ArrayList<Playlist>();
        lists.add(pl(0, PlayMode.SEQUENCE, State.STOPPED, "A", "B"));
        lists.add(pl(0, PlayMode.SEQUENCE, State.PLAYING));
        List<Demand> plan = FetchPlanner.plan(input(lists, Collections.<String>emptyList(),
            Collections.<TrackId>emptySet(), "A", "B"), null);

        assertTrue(plan.isEmpty());
    }

    @Test
    public void currentReportWithoutSnapshotIsIncluded() {
        List<Demand> plan = FetchPlanner.plan(input(Collections.<Playlist>emptyList(),
            Collections.singletonList("A"), Collections.<TrackId>emptySet(), "A"), null);

        assertEquals(Collections.singletonList("A"), names(plan));
        assertEquals(Kind.CURRENT, plan.get(0).kind());
    }

    @Test
    public void unknownCatalogNamesAreSkippedWithoutLosingLaterDistance() {
        List<Demand> plan = FetchPlanner.plan(input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A", "B", "C")),
            Collections.<String>emptyList(), Collections.<TrackId>emptySet(), "A", "C"), null);

        assertEquals(Arrays.asList("A", "C"), names(plan));
        assertEquals(2, demand(plan, "C").distance());
    }

    @Test
    public void availableTracksAreSkipped() {
        Set<TrackId> available = new HashSet<TrackId>();
        available.add(id("B"));
        available.add(id("C"));
        List<Demand> plan = FetchPlanner.plan(input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "B", "C", "D")),
            Collections.<String>emptyList(), available, "B", "C", "D"), null);

        assertEquals(Collections.singletonList("D"), names(plan));
        assertEquals(2, plan.get(0).distance());
    }

    @Test
    public void manualQueueIsFifoDedupedAndSkipsAvailable() {
        Set<TrackId> available = new HashSet<TrackId>();
        available.add(id("M2"));
        List<Demand> manual = new ArrayList<Demand>();
        manual.add(Demand.manual(id("M1"), "M1"));
        manual.add(Demand.manual(id("M2"), "M2"));
        manual.add(Demand.manual(id("M1"), "M1-again"));
        List<Demand> plan = FetchPlanner.plan(input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "C")),
            Collections.<String>emptyList(), available, "C"), manual);

        assertEquals(Arrays.asList("M1", "C"), names(plan));
        assertEquals(Kind.MANUAL, plan.get(0).kind());
        assertEquals(1, plan.get(0).id().equals(id("M1")) ? 1 : 0);
    }

    @Test
    public void manualWinsOverAutomaticSameId() {
        List<Demand> manual = Collections.singletonList(Demand.manual(id("B"), "B-手动"));
        List<Demand> plan = FetchPlanner.plan(input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A", "B")),
            Collections.<String>emptyList(), Collections.<TrackId>emptySet(), "A", "B"), manual);

        assertEquals(Arrays.asList("B-手动", "A"), names(plan));
        assertEquals(Kind.MANUAL, demand(plan, "B-手动").kind());
        for (Demand demand : plan) {
            assertTrue(demand.kind() != Kind.UPCOMING);
        }
    }

    @Test
    public void knownRemainingTimeBreaksTieAndUnknownComesLast() {
        List<Playlist> lists = new ArrayList<Playlist>();
        lists.add(new Playlist(Collections.singletonList("P"), 0, PlayMode.SEQUENCE, State.PLAYING,
            0L, 10000L));
        lists.add(new Playlist(Collections.singletonList("Q"), 0, PlayMode.SEQUENCE, State.PLAYING,
            9000L, 10000L));
        lists.add(new Playlist(Collections.singletonList("R"), 0, PlayMode.SEQUENCE, State.PLAYING,
            0L, 0L));
        List<Demand> plan = FetchPlanner.plan(input(lists, Collections.<String>emptyList(),
            Collections.<TrackId>emptySet(), "P", "Q", "R"), null);

        assertEquals(Arrays.asList("Q", "P", "R"), names(plan));
        assertEquals(1000L, demand(plan, "Q").waitMs());
        assertEquals(Long.MAX_VALUE, demand(plan, "R").waitMs());
    }

    private static FetchPlanner.Input input(List<Playlist> playlists, List<String> currentTracks,
                                           Set<TrackId> available, String... catalogNames) {
        Map<String, TrackId> catalog = new HashMap<String, TrackId>();
        for (String name : catalogNames) {
            catalog.put(name, id(name));
        }
        return new FetchPlanner.Input(playlists, currentTracks, catalog, available);
    }

    private static Playlist pl(int current, PlayMode mode, State state, String... tracks) {
        return new Playlist(Arrays.asList(tracks), current, mode, state, 0L, 0L);
    }

    private static Demand demand(List<Demand> plan, String name) {
        for (Demand demand : plan) {
            if (demand.name().equals(name)) {
                return demand;
            }
        }
        throw new AssertionError("没有需求: " + name + " in " + names(plan));
    }

    private static List<String> names(List<Demand> plan) {
        List<String> names = new ArrayList<String>();
        for (Demand demand : plan) {
            names.add(demand.name());
        }
        return names;
    }

    private static TrackId id(String name) {
        long hash = ((long) name.hashCode()) & 0xffffffffL;
        return TrackId.of(String.format(Locale.ROOT, "%040x", hash));
    }
}
