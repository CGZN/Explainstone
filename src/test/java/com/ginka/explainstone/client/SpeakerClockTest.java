package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;

import org.junit.Test;

import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;

import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.util.math.BlockPos;

/**
 * U39 验收用例 U39-C1–U39-C5 的纯逻辑 / 假时钟测试（决策 DP）。
 *
 * <p>全部由调用方传入 {@code nowMs}（或反射调用只依赖静态表的状态判定），不读真实时钟。
 */
public class SpeakerClockTest {

    private static ClientSpeakerCache.Snapshot snapshot(PlaybackState state, long elapsedMs, long durationMs,
                                                       long receivedAtMonoMs, long receivedAtTick,
                                                       long serverTick, long anchorTick) {
        return new ClientSpeakerCache.Snapshot(state, true, elapsedMs, durationMs,
            0, 100, 32, PlayMode.SEQUENCE, Collections.<String>emptyList(),
            receivedAtMonoMs, receivedAtTick, serverTick, anchorTick, "");
    }

    /** U39-C1：慢 tick 不漂移（世界 tick 只推进 1 tick，已播按 passed nowMs 的毫秒推进）。 */
    @Test
    public void u39c1_slowTickDoesNotDriftElapsedOrPendingSeek() {
        ClientSpeakerCache.Snapshot snap = snapshot(PlaybackState.PLAYING, 1000L, 60_000L,
            0L, 10L, 10L, 0L);
        assertEquals("收到快照后 3 秒应按毫秒推进 3000ms，而不是按 1 tick 推进 50ms",
            4000L, snap.elapsedMs(3000L));

        SourceGroup group = new SourceGroup(new BlockPos(1, 64, 2), "song.ogg");
        group.requestSeek(5000L, 1000L);
        assertEquals("待消费起播目标在记录的单调时刻原地生效", 5000L,
            group.effectiveElapsedMs(0L, 1000L));
        assertEquals("等 300ms 才建源：目标按毫秒补差", 5300L,
            group.effectiveElapsedMs(0L, 1300L));
    }

    /** U39-C2：对账包年龄按毫秒（取半、向上取整到整毫秒、封顶 1000ms、倒退按 0）。 */
    @Test
    public void u39c2_syncAgeMsIsRoundedUpAndCapped() {
        assertEquals(0L, SpeakerPlayback.syncAgeMs(100L, 100L));
        assertEquals(1L, SpeakerPlayback.syncAgeMs(100L, 101L));
        assertEquals(1L, SpeakerPlayback.syncAgeMs(100L, 102L));
        assertEquals(5L, SpeakerPlayback.syncAgeMs(100L, 110L));
        assertEquals(1000L, SpeakerPlayback.syncAgeMs(0L, 1_000_000L));
        assertEquals(0L, SpeakerPlayback.syncAgeMs(120L, 100L));
    }

    /** U39-C3：快照已播与倒计时只随 nowMs 前进（时间倒退按 0，不受世界 tick 影响）。 */
    @Test
    public void u39c3_elapsedAndCountdownFollowInjectedNowMsOnly() {
        ClientSpeakerCache.Snapshot snap = snapshot(PlaybackState.PLAYING, 1000L, 60_000L,
            0L, 10L, 10L, 0L);
        assertEquals("时钟倒退时已播停在基准不倒退", 1000L, snap.elapsedMs(-5L));
        assertEquals(3500L, snap.elapsedMs(2500L));
        assertEquals("同一 nowMs 重复读取结果一致（无墙钟参与）", 3500L, snap.elapsedMs(2500L));
        assertEquals(0L, snap.ageMs(-1L));
        assertEquals(2500L, snap.ageMs(2500L));
        assertEquals("非 PLAYING 状态进度冻结", 1000L,
            snapshot(PlaybackState.PAUSED, 1000L, 60_000L, 0L, 10L, 10L, 0L)
                .elapsedMs(9999L));
    }

    /** U39-C3：换世界后旧的等待 / 排期 / 节流 / 序号整体清空，同坐标不带进新世界。 */
    @Test
    public void u39c3_worldChangeClearsPerPositionTables() throws Exception {
        Object speakerState = speakerState();
        Field lastWorld = speakerState.getClass().getDeclaredField("lastSyncWorld");
        lastWorld.setAccessible(true);
        Object original = lastWorld.get(speakerState);
        Map<BlockPos, Object> resume = mapField("RESUME_PENDING");
        Map<BlockPos, Object> nextAt = mapField("SYNC_NEXT_AT");
        Map<BlockPos, Object> sentAt = mapField("SYNC_SENT_AT");
        Map<BlockPos, Object> requestedAt = mapField("STATE_REQUESTED_AT");
        Map<BlockPos, Object> seq = mapField("SYNC_SEQ");
        try {
            BlockPos pos = new BlockPos(4, 64, 5);
            resume.put(pos, Long.valueOf(999_999L));
            nextAt.put(pos, Long.valueOf(888_888L));
            sentAt.put(pos, Long.valueOf(777_777L));
            requestedAt.put(pos, Long.valueOf(666_666L));
            seq.put(pos, Integer.valueOf(1));

            lastWorld.set(speakerState, new WeakReference<Object>(new Object()));
            Method reset = SpeakerPlayback.class.getDeclaredMethod(
                "resetSyncStateIfWorldChanged", WorldClient.class);
            reset.setAccessible(true);
            reset.invoke(null, new Object[] {null});

            assertTrue("旧世界的等快照截止时刻不得带进新世界", resume.isEmpty());
            assertTrue("旧世界的对账排期不得带进新世界", nextAt.isEmpty());
            assertTrue("旧世界的请求发出时刻不得带进新世界", sentAt.isEmpty());
            assertTrue("旧世界的状态请求节流不得带进新世界", requestedAt.isEmpty());
            assertTrue("旧世界的对账序号不得带进新世界", seq.isEmpty());
        } finally {
            resume.clear();
            nextAt.clear();
            sentAt.clear();
            requestedAt.clear();
            seq.clear();
            lastWorld.set(speakerState, original);
            ClientSpeakerCache.clear();
        }
    }

    /** U39-C4：起播准备期按毫秒倒计时，到点归 0 且准备期内已播停在基准。 */
    @Test
    public void u39c4_startDelayCountsDownInMilliseconds() {
        // 服务端 tick 100 发包、锚点 134 → 准备期 1700ms；收到时客户端 tick 102 → 包年龄 2 tick = 100ms
        ClientSpeakerCache.Snapshot snap = snapshot(PlaybackState.PLAYING, 0L, 60_000L,
            0L, 102L, 100L, 134L);
        assertTrue("准备期内不该出声", snap.msUntilStart(0L) > 0L);
        assertEquals(1600L, snap.msUntilStart(0L));
        assertEquals(0L, snap.elapsedMs(0L));

        assertEquals("准备期差 1 毫秒：还要等 1ms，已播仍为 0", 1L, snap.msUntilStart(1599L));
        assertEquals(0L, snap.elapsedMs(1599L));

        assertEquals("锚点正好到点：不再等待，已播仍为 0", 0L, snap.msUntilStart(1600L));
        assertEquals(0L, snap.elapsedMs(1600L));

        assertEquals("跨过锚点才走 1 毫秒", 0L, snap.msUntilStart(1601L));
        assertEquals(1L, snap.elapsedMs(1601L));
    }

    /** U39-C4：等快照 3000ms 超时，超时后不再 arm；各时限常量固定为毫秒值。 */
    @Test
    public void u39c4_waitTimeoutAndConstantsAreMilliseconds() throws Exception {
        Map<BlockPos, Object> resume = mapField("RESUME_PENDING");
        try {
            resume.clear();
            BlockPos pos = new BlockPos(3, 64, 4);
            Method arm = SpeakerPlayback.class.getDeclaredMethod("armSnapshotWait",
                BlockPos.class, long.class);
            arm.setAccessible(true);
            Method waiting = SpeakerPlayback.class.getDeclaredMethod("waitingForSnapshot",
                BlockPos.class, long.class);
            waiting.setAccessible(true);

            arm.invoke(null, pos, Long.valueOf(10_000L));
            assertEquals("截止时刻 = 现在 + 3000ms", Long.valueOf(13_000L), resume.get(pos));
            assertTrue(waitingAt(waiting, pos, 12_999L));
            assertFalse("到点返回 false", waitingAt(waiting, pos, 13_000L));
            assertFalse("超时后把标记置成哨兵，不再 arm", waitingAt(waiting, pos, 20_000L));
        } finally {
            resume.clear();
        }
        assertEquals(3000L, constant("RESUME_TIMEOUT_MS"));
        assertEquals(5000L, constant("SYNC_INTERVAL_MS"));
        assertEquals(1000L, constant("SYNC_MAX_AGE_MS"));
        assertEquals(2000L, constant("STATE_REQUEST_INTERVAL_MS"));
        assertEquals(2000L, constant("DIAG_INTERVAL_MS"));
    }

    /**
     * U39-C5：快照年龄 / 缓存淘汰只认传入的单调毫秒；假 nowMs 下 5 分钟前的旧快照被淘汰，
     * 新收到的那条保留（不读墙钟）。
     */
    @Test
    public void u39c5_snapshotAndCacheEvictionUseInjectedMonoMs() throws Exception {
        ClientSpeakerCache.Snapshot snap = snapshot(PlaybackState.PLAYING, 1000L, 60_000L,
            0L, 10L, 10L, 0L);
        assertEquals(0L, snap.ageMs(-1L));
        assertEquals(2500L, snap.ageMs(2500L));
        assertEquals(3500L, snap.elapsedMs(2500L));

        Field cacheField = ClientSpeakerCache.class.getDeclaredField("CACHE");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<BlockPos, Object> cache = (Map<BlockPos, Object>) cacheField.get(null);
        Method evict = ClientSpeakerCache.class.getDeclaredMethod("evictIfNeeded", long.class);
        evict.setAccessible(true);
        ClientSpeakerCache.clear();
        try {
            int max = ClientSpeakerCache.MAX_ENTRIES;
            for (int i = 0; i < max; i++) {
                cache.put(new BlockPos(i, 64, 0), snapshot(PlaybackState.PLAYING, 0L, 60_000L,
                    1000L, 10L, 10L, 0L));
            }
            BlockPos fresh = new BlockPos(-1, 64, 0);
            cache.put(fresh, snapshot(PlaybackState.PLAYING, 0L, 60_000L,
                900_000L, 10L, 10L, 0L));
            assertEquals(max + 1, cache.size());
            evict.invoke(null, Long.valueOf(1_000_000L));
            assertEquals("超过 5 分钟阈值（按传入 nowMs 算）的旧快照被淘汰", 1, cache.size());
            assertTrue("刚收到的快照保留", cache.containsKey(fresh));
        } finally {
            ClientSpeakerCache.clear();
        }
    }

    private static boolean waitingAt(Method waiting, BlockPos pos, long nowMs) throws Exception {
        return ((Boolean) waiting.invoke(null, pos, Long.valueOf(nowMs))).booleanValue();
    }

    private static long constant(String name) throws Exception {
        Field field = SpeakerPlayback.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getLong(null);
    }

    @SuppressWarnings("unchecked")
    private static Map<BlockPos, Object> mapField(String name) throws Exception {
        Object state = speakerState();
        Field field = state.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return (Map<BlockPos, Object>) field.get(state);
    }

    private static Object speakerState() throws Exception {
        Field field = SpeakerPlayback.class.getDeclaredField("STATE");
        field.setAccessible(true);
        return field.get(null);
    }
}
