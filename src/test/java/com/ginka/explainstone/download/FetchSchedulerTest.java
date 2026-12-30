package com.ginka.explainstone.download;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

import com.ginka.explainstone.download.FetchAction.Type;
import com.ginka.explainstone.download.FetchPlanner.Playlist;
import com.ginka.explainstone.download.FetchPlanner.State;
import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ChunkPlan;
import com.ginka.explainstone.speaker.PlayMode;

/** 取回调度：单活动任务、手动插队、超时挂起、缺席 / 退避、重连与 reset / clearState / refetch。 */
public class FetchSchedulerTest {

    private static final long CHUNK = ChunkPlan.CHUNK_BYTES;
    private static final long TWO = CHUNK * 2L;

    @Test
    public void startsTopPriorityWhenIdle() {
        FetchScheduler scheduler = new FetchScheduler();
        List<FetchAction> actions = scheduler.tick(0L, true, input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A", "B")),
            "A", "B"));

        assertEquals(1, actions.size());
        FetchAction send = actions.get(0);
        assertEquals(Type.SEND_CHUNK, send.type());
        assertEquals(id("A"), send.id());
        assertEquals(0, send.index());
        assertTrue(send.token() > 0L);
        assertTrue(scheduler.isActive(id("A")));
        assertEquals(0, scheduler.progressPercent(id("A")));
    }

    @Test
    public void emptyInputAndNoConnectionStartNothing() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input empty = input(Collections.<Playlist>emptyList(), "A");
        assertTrue(scheduler.tick(0L, true, empty).isEmpty());
        assertTrue(scheduler.tick(0L, false, input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A")), "A")).isEmpty());
        assertEquals(null, scheduler.activeTask());
    }

    @Test
    public void currentPlayingReportWithoutSnapshotStarts() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = new FetchPlanner.Input(Collections.<Playlist>emptyList(),
            Collections.singletonList("A"), catalog("A"), Collections.<TrackId>emptySet());
        List<FetchAction> actions = scheduler.tick(0L, true, in);

        assertEquals(1, actions.size());
        assertEquals(id("A"), actions.get(0).id());
    }

    @Test
    public void acceptsChunksSequentiallyThenWaitsForFinalize() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A")), "A");
        scheduler.tick(0L, true, in);
        long token = scheduler.activeTask().token();

        List<FetchAction> first = scheduler.onChunk(0L, id("A"), TWO, 0, (int) CHUNK);
        assertEquals(2, first.size());
        assertEquals(Type.WRITE_CHUNK, first.get(0).type());
        assertFalse(first.get(0).last());
        assertEquals(Type.SEND_CHUNK, first.get(1).type());
        assertEquals(1, first.get(1).index());
        assertEquals(50, scheduler.progressPercent(id("A")));

        List<FetchAction> last = scheduler.onChunk(1L, id("A"), TWO, 1, (int) CHUNK);
        assertEquals(1, last.size());
        assertEquals(Type.WRITE_CHUNK, last.get(0).type());
        assertTrue(last.get(0).last());
        assertTrue(scheduler.activeTask().finalizing());
        assertEquals(100, scheduler.progressPercent(id("A")));

        assertTrue("收齐后的迟到重复片忽略", scheduler.onChunk(2L, id("A"), TWO, 1, (int) CHUNK).isEmpty());
        assertTrue("错误令牌的收尾结果忽略", scheduler.onFinalizeResult(token + 1L, id("A"), true, "", 2L).isEmpty());
        assertTrue(scheduler.activeTask().finalizing());

        List<FetchAction> done = scheduler.onFinalizeResult(token, id("A"), true, "", 2L);
        assertEquals(1, done.size());
        assertEquals(Type.COMPLETE, done.get(0).type());
        assertEquals(TWO, done.get(0).totalBytes());
        assertEquals(null, scheduler.activeTask());
        assertEquals(-1, scheduler.progressPercent(id("A")));
    }

    @Test
    public void manualRequestDoesNotInterruptActiveAndStartsImmediatelyAfter() {
        FetchScheduler scheduler = new FetchScheduler();
        Set<TrackId> available = new HashSet<TrackId>();
        FetchPlanner.Input in = input(available,
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A", "C", "D")),
            "A", "C", "D");
        scheduler.tick(0L, true, in);
        assertEquals(id("A"), scheduler.activeTask().id());
        long activeToken = scheduler.activeTask().token();

        assertEquals(FetchScheduler.ManualResult.QUEUED, scheduler.enqueueManual(id("B"), "B"));
        assertTrue("手动不打断活动任务", scheduler.tick(1L, true, in).isEmpty());
        assertEquals(id("A"), scheduler.activeTask().id());
        assertEquals(activeToken, scheduler.activeTask().token());

        completeSingleChunk(scheduler, id("A"), 1L);
        available.add(id("A"));
        // 当前曲目 A 已可播，播放列表接下来会要 C；手动 B 必须排在 C 前面。
        List<FetchAction> next = scheduler.tick(2L, true, input(available,
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A", "C", "D")),
            "A", "C", "D"));
        assertEquals(1, next.size());
        assertEquals(id("B"), next.get(0).id());
        assertEquals(Type.SEND_CHUNK, next.get(0).type());
        assertTrue(scheduler.manualIds().isEmpty());
    }

    @Test
    public void multipleManualRequestsStayFifoAndActiveSameIdDoesNotDuplicate() {
        FetchScheduler scheduler = new FetchScheduler();
        Set<TrackId> available = new HashSet<TrackId>();
        FetchPlanner.Input in = input(available,
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A")), "A");
        scheduler.tick(0L, true, in);
        assertEquals(FetchScheduler.ManualResult.ACTIVE, scheduler.enqueueManual(id("A"), "A"));
        assertTrue(scheduler.manualIds().isEmpty());

        scheduler.enqueueManual(id("M1"), "M1");
        scheduler.enqueueManual(id("M2"), "M2");
        scheduler.enqueueManual(id("M1"), "M1-again");
        assertEquals(Arrays.asList(id("M1"), id("M2")), scheduler.manualIds());

        completeSingleChunk(scheduler, id("A"), 1L);
        available.add(id("A"));
        List<FetchAction> first = scheduler.tick(2L, true, input(available,
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A")), "A"));
        assertEquals(id("M1"), first.get(0).id());
        completeSingleChunk(scheduler, id("M1"), 2L);

        List<FetchAction> second = scheduler.tick(3L, true, input(available,
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A")), "A"));
        assertEquals(id("M2"), second.get(0).id());
    }

    @Test
    public void manualPromotesAutomaticWaitingDemand() {
        FetchScheduler scheduler = new FetchScheduler();
        Set<TrackId> available = new HashSet<TrackId>();
        FetchPlanner.Input in = input(available,
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A", "B", "C")),
            "A", "B", "C");
        scheduler.tick(0L, true, in);
        scheduler.enqueueManual(id("C"), "C");
        completeSingleChunk(scheduler, id("A"), 1L);
        available.add(id("A"));

        List<FetchAction> next = scheduler.tick(2L, true, input(available,
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A", "B", "C")),
            "A", "B", "C"));
        assertEquals(id("C"), next.get(0).id());
    }

    @Test
    public void serverAbsentCooldownBlocksAutomaticButNotManual() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "B", "C")), "B", "C");
        scheduler.tick(0L, true, in);
        List<FetchAction> absent = scheduler.onChunk(0L, id("B"), -1L, 0, 0);
        assertEquals(Type.ABSENT, absent.get(0).type());
        assertEquals(null, scheduler.activeTask());
        assertEquals(0, scheduler.failures(id("B")));
        assertTrue(scheduler.isAbsent(id("B"), 1199L));
        assertFalse(scheduler.isAbsent(id("B"), 1200L));

        FetchScheduler second = new FetchScheduler();
        second.tick(0L, true, in);
        second.onChunk(0L, id("B"), -1L, 0, 0);
        second.enqueueManual(id("B"), "B");
        assertFalse("手动清掉缺席冷却", second.isAbsent(id("B"), 1L));
        List<FetchAction> manual = second.tick(1L, true, in);
        assertEquals(id("B"), manual.get(0).id());
    }

    @Test
    public void failedTrackBacksOffAndNextTrackStartsDuringCooldown() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "B", "C")), "B", "C");
        scheduler.tick(0L, true, in);
        List<FetchAction> failed = scheduler.onChunk(0L, id("B"), 0L, 0, 1);
        assertEquals(Type.FAIL, failed.get(0).type());
        assertEquals(1, scheduler.failures(id("B")));
        assertTrue(scheduler.retryAtOf(id("B")) == 200L);

        List<FetchAction> next = scheduler.tick(1L, true, in);
        assertEquals("B 在退避期，先取下一首", id("C"), next.get(0).id());
    }

    @Test
    public void sixConsecutiveFailuresStopAutomaticUntilManual() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "B")), "B");
        long now = 0L;
        for (int i = 0; i < 6; i++) {
            List<FetchAction> start = scheduler.tick(now, true, in);
            assertEquals(Type.SEND_CHUNK, start.get(0).type());
            List<FetchAction> failed = scheduler.onChunk(now, id("B"), 0L, 0, 1);
            assertEquals(Type.FAIL, failed.get(0).type());
            now += 6000L;
        }
        assertEquals(6, scheduler.failures(id("B")));
        assertTrue("停手后自动通道不再起任务", scheduler.tick(now, true, in).isEmpty());

        assertEquals(FetchScheduler.ManualResult.QUEUED, scheduler.enqueueManual(id("B"), "B"));
        assertEquals(0, scheduler.failures(id("B")));
        List<FetchAction> manual = scheduler.tick(now + 1L, true, in);
        assertEquals(id("B"), manual.get(0).id());
    }

    @Test
    public void disconnectFreezesTimeoutAndReconnectResendsImmediately() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A")), "A");
        scheduler.tick(0L, true, in);
        long token = scheduler.activeTask().token();
        assertTrue(scheduler.tick(10L, false, in).isEmpty());
        assertEquals(10L, scheduler.activeTask().lastChunkTick());
        assertTrue(scheduler.tick(500L, false, in).isEmpty());
        assertEquals(500L, scheduler.activeTask().lastChunkTick());

        List<FetchAction> resumed = scheduler.tick(501L, true, in);
        assertEquals(1, resumed.size());
        assertEquals(Type.SEND_CHUNK, resumed.get(0).type());
        assertEquals(0, resumed.get(0).index());
        assertEquals(token, resumed.get(0).token());
        assertEquals(2, scheduler.activeTask().requests());
    }

    @Test
    public void timeoutStallsThenRetriesFromSameChunk() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A")), "A");
        scheduler.tick(0L, true, in);
        scheduler.onChunk(0L, id("A"), TWO, 0, (int) CHUNK);

        assertTrue("100 tick 整不判超时", scheduler.tick(100L, true, in).isEmpty());
        List<FetchAction> stall = scheduler.tick(101L, true, in);
        assertEquals(1, stall.size());
        assertEquals(Type.STALL, stall.get(0).type());
        assertEquals(1, stall.get(0).timeouts());
        assertEquals(301L, stall.get(0).untilTick());
        assertTrue(scheduler.activeTask().waiting());
        assertTrue("挂起期间迟到片忽略", scheduler.onChunk(150L, id("A"), TWO, 1, (int) CHUNK).isEmpty());
        assertEquals(50, scheduler.progressPercent(id("A")));

        assertTrue(scheduler.tick(300L, true, in).isEmpty());
        List<FetchAction> retry = scheduler.tick(301L, true, in);
        assertEquals(1, retry.size());
        assertEquals(Type.SEND_CHUNK, retry.get(0).type());
        assertEquals(1, retry.get(0).index());
        assertFalse(scheduler.activeTask().waiting());
        assertEquals(3, scheduler.activeTask().requests());
    }

    @Test
    public void fiveConsecutiveTimeoutsFailTheTask() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A")), "A");
        scheduler.tick(0L, true, in);
        scheduler.onChunk(0L, id("A"), TWO, 0, (int) CHUNK);
        long last = 0L;
        List<FetchAction> result = null;
        for (int i = 0; i < 5; i++) {
            long timeoutTick = last + 101L;
            result = scheduler.tick(timeoutTick, true, in);
            if (i < 4) {
                assertEquals(Type.STALL, result.get(0).type());
                long retryTick = result.get(0).untilTick();
                List<FetchAction> resend = scheduler.tick(retryTick, true, in);
                assertEquals(Type.SEND_CHUNK, resend.get(0).type());
                last = retryTick;
            }
        }
        assertEquals(Type.FAIL, result.get(0).type());
        assertTrue(result.get(0).reason().contains("连续 5 次没有响应"));
        assertEquals(1, scheduler.failures(id("A")));
        assertEquals(null, scheduler.activeTask());
    }

    @Test
    public void invalidOrMismatchedChunksFailWithoutWriteAction() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A")), "A");
        scheduler.tick(0L, true, in);
        List<FetchAction> invalid = scheduler.onChunk(0L, id("A"), 0L, 0, 1);
        assertEquals(1, invalid.size());
        assertEquals(Type.FAIL, invalid.get(0).type());
        assertTrue(invalid.get(0).reason().contains("非法"));
        assertEquals(null, scheduler.activeTask());
        assertEquals(1, scheduler.failures(id("A")));

        FetchScheduler tooBig = new FetchScheduler();
        tooBig.tick(0L, true, in);
        List<FetchAction> over = tooBig.onChunk(0L, id("A"), TransferLimits.MAX_TRACK_BYTES + 1L, 0, 1);
        assertEquals(Type.FAIL, over.get(0).type());

        FetchScheduler wrongIndex = new FetchScheduler();
        wrongIndex.tick(0L, true, in);
        List<FetchAction> unsolicited = wrongIndex.onChunk(0L, id("A"), TWO, 1, (int) CHUNK);
        assertEquals(Type.FAIL, unsolicited.get(0).type());
        assertTrue(unsolicited.get(0).reason().contains("不符"));

        FetchScheduler wrongLength = new FetchScheduler();
        wrongLength.tick(0L, true, in);
        List<FetchAction> badLength = wrongLength.onChunk(0L, id("A"), TWO, 0, (int) CHUNK - 1);
        assertEquals(Type.FAIL, badLength.get(0).type());
        assertTrue(badLength.get(0).reason().contains("长度不符"));

        FetchScheduler changedTotal = new FetchScheduler();
        changedTotal.tick(0L, true, in);
        changedTotal.onChunk(0L, id("A"), TWO, 0, (int) CHUNK);
        List<FetchAction> mismatch = changedTotal.onChunk(1L, id("A"), TWO + 1L, 1, (int) CHUNK);
        assertEquals(Type.FAIL, mismatch.get(0).type());
        assertTrue(mismatch.get(0).reason().contains("不一致"));
    }

    @Test
    public void nonLastWriteFailureFailsTaskAndStaleTokenIsIgnored() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A")), "A");
        scheduler.tick(0L, true, in);
        long token = scheduler.activeTask().token();
        scheduler.onChunk(0L, id("A"), TWO, 0, (int) CHUNK);

        assertTrue(scheduler.onWriteFailed(token + 1L, id("A"), "磁盘满", 1L).isEmpty());
        List<FetchAction> failed = scheduler.onWriteFailed(token, id("A"), "磁盘满", 1L);
        assertEquals(Type.FAIL, failed.get(0).type());
        assertEquals("磁盘满", failed.get(0).reason());
        assertEquals(null, scheduler.activeTask());
        assertEquals(1, scheduler.failures(id("A")));
    }

    @Test
    public void finalizeFailureCountsFailure() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A")), "A");
        scheduler.tick(0L, true, in);
        long token = scheduler.activeTask().token();
        scheduler.onChunk(0L, id("A"), CHUNK, 0, (int) CHUNK);
        List<FetchAction> failed = scheduler.onFinalizeResult(token, id("A"), false, "改名失败", 1L);
        assertEquals(Type.FAIL, failed.get(0).type());
        assertEquals("改名失败", failed.get(0).reason());
        assertEquals(1, scheduler.failures(id("A")));
        assertEquals(201L, failed.get(0).untilTick());
    }

    @Test
    public void resetCancelsActiveAndClearsScopedStateButKeepsFailures() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "B")), "B");
        scheduler.tick(0L, true, in);
        scheduler.onChunk(0L, id("B"), 0L, 0, 1);
        assertEquals(1, scheduler.failures(id("B")));

        scheduler.enqueueManual(id("C"), "C");
        scheduler.tick(1L, true, input(Collections.<Playlist>emptyList(), "C"));
        scheduler.onChunk(1L, id("C"), -1L, 0, 0);
        assertTrue(scheduler.isAbsent(id("C"), 2L));

        scheduler.enqueueManual(id("D"), "D");
        scheduler.enqueueManual(id("M"), "M");
        scheduler.tick(2L, true, input(Collections.<Playlist>emptyList(), "D"));
        long activeToken = scheduler.activeTask().token();
        List<FetchAction> actions = scheduler.reset();
        assertEquals(Type.CANCEL, actions.get(0).type());
        assertEquals(activeToken, actions.get(0).token());
        assertEquals(null, scheduler.activeTask());
        assertTrue(scheduler.manualIds().isEmpty());
        assertFalse(scheduler.isAbsent(id("C"), 3L));
        assertEquals(1, scheduler.failures(id("B")));
    }

    @Test
    public void clearStateCancelsAndClearsFailures() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "B")), "B");
        scheduler.tick(0L, true, in);
        scheduler.onChunk(0L, id("B"), 0L, 0, 1);
        scheduler.enqueueManual(id("C"), "C");
        scheduler.tick(1L, true, input(Collections.<Playlist>emptyList(), "C"));

        List<FetchAction> actions = scheduler.clearState();
        assertEquals(Type.CANCEL, actions.get(0).type());
        assertEquals(null, scheduler.activeTask());
        assertTrue(scheduler.manualIds().isEmpty());
        assertEquals(0, scheduler.failures(id("B")));
    }

    @Test
    public void refetchCancelsSameActiveTaskClearsStateAndRequeues() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "B")), "B");
        scheduler.tick(0L, true, in);
        long oldToken = scheduler.activeTask().token();
        scheduler.onChunk(0L, id("B"), 0L, 0, 1);
        assertEquals(1, scheduler.failures(id("B")));
        scheduler.tick(200L, true, in);
        long secondToken = scheduler.activeTask().token();

        List<FetchAction> actions = scheduler.refetch(id("B"), "B");
        assertEquals(1, actions.size());
        assertEquals(Type.CANCEL, actions.get(0).type());
        assertEquals(secondToken, actions.get(0).token());
        assertEquals(0, scheduler.failures(id("B")));
        assertEquals(Collections.singletonList(id("B")), scheduler.manualIds());
        assertTrue(secondToken > oldToken);

        assertTrue("旧任务写失败结果不影响新任务", scheduler.tick(201L, true, in).size() == 1);
        long newToken = scheduler.activeTask().token();
        assertTrue(scheduler.onWriteFailed(oldToken, id("B"), "旧失败", 202L).isEmpty());
        assertTrue(scheduler.isActive(id("B")));
        assertEquals(newToken, scheduler.activeTask().token());
    }

    @Test
    public void manualTargetThatBecomesAvailableIsPrunedFromWait() {
        FetchScheduler scheduler = new FetchScheduler();
        Set<TrackId> available = new HashSet<TrackId>();
        FetchPlanner.Input in = input(available,
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A", "B", "C")),
            "A", "B", "C");
        scheduler.tick(0L, true, in);
        scheduler.enqueueManual(id("B"), "B");

        completeSingleChunk(scheduler, id("A"), 1L);
        available.add(id("A"));
        available.add(id("B"));
        List<FetchAction> next = scheduler.tick(2L, true, input(available,
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "A", "B", "C")),
            "A", "B", "C"));
        assertEquals(id("C"), next.get(0).id());
        assertTrue(scheduler.manualIds().isEmpty());
    }

    @Test
    public void successClearsFailureAndBackoffForThatId() {
        FetchScheduler scheduler = new FetchScheduler();
        FetchPlanner.Input in = input(
            Collections.singletonList(pl(0, PlayMode.SEQUENCE, State.PLAYING, "B")), "B");
        scheduler.tick(0L, true, in);
        scheduler.onChunk(0L, id("B"), 0L, 0, 1);
        assertEquals(1, scheduler.failures(id("B")));
        scheduler.enqueueManual(id("B"), "B");
        scheduler.tick(200L, true, in);
        completeSingleChunk(scheduler, id("B"), 200L);
        assertEquals(0, scheduler.failures(id("B")));
    }

    private static long completeSingleChunk(FetchScheduler scheduler, TrackId id, long nowTick) {
        long token = scheduler.activeTask().token();
        List<FetchAction> write = scheduler.onChunk(nowTick, id, CHUNK, 0, (int) CHUNK);
        assertEquals(1, write.size());
        assertEquals(Type.WRITE_CHUNK, write.get(0).type());
        assertTrue(write.get(0).last());
        List<FetchAction> done = scheduler.onFinalizeResult(token, id, true, "", nowTick);
        assertEquals(1, done.size());
        assertEquals(Type.COMPLETE, done.get(0).type());
        assertEquals(null, scheduler.activeTask());
        return token;
    }

    private static FetchPlanner.Input input(List<Playlist> playlists, String... catalogNames) {
        return input(Collections.<TrackId>emptySet(), playlists, catalogNames);
    }

    private static FetchPlanner.Input input(Set<TrackId> available, List<Playlist> playlists,
                                           String... catalogNames) {
        return new FetchPlanner.Input(playlists, Collections.<String>emptyList(),
            catalog(catalogNames), new HashSet<TrackId>(available));
    }

    private static Map<String, TrackId> catalog(String... names) {
        Map<String, TrackId> map = new HashMap<String, TrackId>();
        for (String name : names) {
            map.put(name, id(name));
        }
        return map;
    }

    private static Playlist pl(int current, PlayMode mode, State state, String... tracks) {
        return new Playlist(Arrays.asList(tracks), current, mode, state, 0L, 0L);
    }

    private static TrackId id(String name) {
        long hash = ((long) name.hashCode()) & 0xffffffffL;
        return TrackId.of(String.format(Locale.ROOT, "%040x", hash));
    }
}
