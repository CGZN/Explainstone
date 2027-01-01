package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.logic.GainBudget;
import com.ginka.explainstone.logic.GainMixer;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;
import com.ginka.explainstone.testutil.SourceTree;

import net.minecraft.client.Minecraft;
import net.minecraft.util.math.BlockPos;

/**
 * U68（6.7.3 技术债批次 7）：{@code SpeakerPlayback.tickGroups} 按阶段拆分后的等价性锁。
 *
 * <p>拆分只做搬移 + 委托，顺序、短路与副作用与拆分前一致。这里钉住：
 * <ol>
 *   <li>tickGroups 依次调用四个私有静态阶段（目标与状态解析 → 打开/起播/暂停 →
 *       增益与漂移补偿 → 失效清理与失败通知），驱动与通知只在各自阶段里；</li>
 *   <li>阶段用到的快照倒计时 / 等快照超时边界不变（准备期到点前不出声、到点即起播；
 *       3000ms 超时后置哨兵、不再重新 arm）；</li>
 *   <li>增益预算与静音边界不变（总峰值 ≤ 1 不压、> 1 压到乘积不超过 1、幅度为 0 不建源）；</li>
 *   <li>阶段二的组计划输入输出顺序不变（建 / 换 / 丢三条列表互不重叠且按输入顺序）。</li>
 * </ol>
 *
 * <p>不读真实时钟、不 sleep：只用假 nowMs 与反射调静态表判定。
 */
public class SpeakerTickSplitTest {

    private static final String SPEAKER_PLAYBACK = "com/ginka/explainstone/client/SpeakerPlayback.java";

    @Before
    public void setUp() throws Exception {
        pendingMap().clear();
    }

    @After
    public void tearDown() throws Exception {
        pendingMap().clear();
    }

    @Test
    public void tickGroupsDelegatesFourPhasesInOrder() throws Exception {
        String source = readSource();
        String tickGroups = methodBody(source, "private\\s+static\\s+void\\s+tickGroups\\s*\\(");
        assertNotNull("找不到 SpeakerPlayback.tickGroups", tickGroups);

        int resolveAt = tickGroups.indexOf("resolveTargets(");
        int startAt = tickGroups.indexOf("startGroups(");
        int gainsAt = tickGroups.indexOf("applyGainsAndDrive(");
        int finishAt = tickGroups.indexOf("finishTickGroups(");
        assertTrue("阶段一（目标与状态解析）应在 tickGroups 里被调用", resolveAt >= 0);
        assertTrue("阶段二（打开/起播/暂停）应在阶段一之后被调用", startAt > resolveAt);
        assertTrue("阶段三（增益与漂移补偿）应在阶段二之后被调用", gainsAt > startAt);
        assertTrue("阶段四（失效清理与失败通知）应在阶段三之后被调用", finishAt > gainsAt);
        assertFalse("驱动应下沉到增益阶段，tickGroups 不再直接调用",
            tickGroups.contains("PlaybackDriver.drive"));
        assertFalse("失败通知应下沉到收尾阶段，tickGroups 不再直接调用",
            tickGroups.contains("notifyOpenFailures"));

        String resolve = methodBody(source, "private\\s+static\\s+TickResolution\\s+resolveTargets\\s*\\(");
        assertNotNull("找不到阶段一 resolveTargets", resolve);
        assertTrue(resolve.contains("waitingForSnapshot(pos, nowMs)"));
        assertTrue(resolve.contains("armSnapshotWait(pos, nowMs)"));
        assertTrue(resolve.contains("GainMixer.audible(amplitude)"));
        assertTrue(resolve.contains("snapshot.msUntilStart(nowMs) > 0L"));

        String start = methodBody(source, "private\\s+static\\s+List<SourceGroup>\\s+startGroups\\s*\\(");
        assertNotNull("找不到阶段二 startGroups", start);
        assertTrue(start.contains("SourceRegistry.reconcile("));
        assertTrue(start.contains("applyPlan("));
        assertTrue(start.contains("requestSync(item.pos, nowMs)"));

        String gains = methodBody(source, "private\\s+static\\s+void\\s+applyGainsAndDrive\\s*\\(");
        assertNotNull("找不到阶段三 applyGainsAndDrive", gains);
        assertTrue(gains.contains("GainBudget.gains(powers, peaks, category, HEADROOM)"));
        assertTrue(gains.contains("PlaybackDriver.drive(STATE.backend, group, gains[i]"));

        String finish = methodBody(source, "private\\s+static\\s+void\\s+finishTickGroups\\s*\\(");
        assertNotNull("找不到阶段四 finishTickGroups", finish);
        assertTrue(finish.contains("notifyOpenFailures(nowMs)"));
        assertTrue(finish.contains("Log.warn("));

        assertPrivateStatic("resolveTargets", Minecraft.class, long.class);
        assertPrivateStaticNamed("startGroups");
        assertPrivateStaticNamed("applyGainsAndDrive");
        assertPrivateStaticNamed("finishTickGroups");
    }

    @Test
    public void snapshotCountdownAndWaitTimeoutBoundariesUnchanged() throws Exception {
        // 起播准备期边界：锚点前 1ms 仍等待（不出声），到点即不再等待；跨过锚点才走 1ms。
        ClientSpeakerCache.Snapshot snap = snapshot(PlaybackState.PLAYING, 0L, 60_000L,
            0L, 102L, 100L, 134L);
        assertEquals("准备期共 1600ms：锚点前 1ms 还要等", 1L, snap.msUntilStart(1599L));
        assertTrue("阶段一判定 awaitingStart 的边界（> 0L）在锚点前 1ms 为真",
            snap.msUntilStart(1599L) > 0L);
        assertEquals("锚点正好到点：倒计时归 0", 0L, snap.msUntilStart(1600L));
        assertFalse("锚点正好到点不再算准备期", snap.msUntilStart(1600L) > 0L);
        assertEquals("跨过锚点才走 1ms", 1L, snap.elapsedMs(1601L));

        // 等快照超时边界：arm 之后 3000ms 内继续等，到点放行并置哨兵，不再重新 arm。
        BlockPos pos = new BlockPos(3, 64, 4);
        Method arm = SpeakerPlayback.class.getDeclaredMethod("armSnapshotWait",
            BlockPos.class, long.class);
        arm.setAccessible(true);
        Method waiting = SpeakerPlayback.class.getDeclaredMethod("waitingForSnapshot",
            BlockPos.class, long.class);
        waiting.setAccessible(true);

        arm.invoke(null, pos, Long.valueOf(20_000L));
        assertEquals("截止时刻 = 现在 + 3000ms", Long.valueOf(23_000L), pendingMap().get(pos));
        assertTrue(waitingAt(waiting, pos, 22_999L));
        assertFalse(waitingAt(waiting, pos, 23_000L));
        assertEquals("超时后写回哨兵（不再 arm）",
            Long.valueOf(Long.MIN_VALUE), pendingMap().get(pos));
        arm.invoke(null, pos, Long.valueOf(30_000L));
        assertFalse("哨兵不被重新 arm 覆盖", waitingAt(waiting, pos, 30_000L));
        assertEquals(Long.valueOf(Long.MIN_VALUE), pendingMap().get(pos));
    }

    @Test
    public void gainBudgetAndSilenceBoundariesUnchanged() {
        // 静音边界：距离到范围边界、音量为 0 都是 0（不出声、不建组）。
        assertEquals(0.0f, GainMixer.amplitude(100.0F, 16.0D, 16.0D), 0.0F);
        assertEquals(0.0f, GainMixer.amplitude(0.0F, 16.0D, 1.0D), 0.0F);
        assertFalse(GainMixer.audible(GainMixer.amplitude(100.0F, 16.0D, 16.0D)));
        assertTrue(GainMixer.audible(GainMixer.amplitude(100.0F, 16.0D, 15.99D)));

        // 总峰值正好 1：不压缩（gain = sqrt(P) * category * headroom）。
        float[] exact = GainBudget.gains(new double[] {1.0D}, new float[] {1.0F}, 1.0F, 1.0F);
        assertEquals(1.0F, exact[0], 0.0F);

        // 总峰值超过 1：压到 gain * peak 严格不超过 1（含 ULP 退化）。
        float[] loud = GainBudget.gains(new double[] {1.0D}, new float[] {3.048F}, 1.0F, 1.0F);
        assertTrue("母带级素材归一后不得削顶", (double) loud[0] * 3.048F <= 1.0D);
        assertEquals(1.0F / 3.048F, loud[0], 1.0E-5F);

        // 两块叠加按功率求和：各 0.25（幅度 0.5）时 raw 合计 1.0，不压缩且顺序一致。
        float[] quiet = GainBudget.gains(new double[] {0.25D, 0.25D},
            new float[] {1.0F, 1.0F}, 1.0F, 1.0F);
        assertEquals(0.5F, quiet[0], 1.0E-6F);
        assertEquals(0.5F, quiet[1], 1.0E-6F);

        // 安静素材（峰值 0.045）不压：增益只由功率与分类音量决定。
        float[] soft = GainBudget.gains(new double[] {0.25D}, new float[] {0.045F}, 1.0F, 1.0F);
        assertEquals(0.5F, soft[0], 1.0E-6F);
    }

    @Test
    public void reconcilePlanOrderAndDropSetUnchangedForStartGroupsPhase() {
        BlockPos createdPos = new BlockPos(1, 64, 1);
        BlockPos replacedPos = new BlockPos(2, 64, 2);
        BlockPos keptPos = new BlockPos(3, 64, 3);
        BlockPos droppedPos = new BlockPos(4, 64, 4);

        List<SourceRegistry.Live> live = new java.util.ArrayList<SourceRegistry.Live>();
        live.add(new SourceRegistry.Live(createdPos, "new.ogg"));
        live.add(new SourceRegistry.Live(replacedPos, "changed.ogg"));
        live.add(new SourceRegistry.Live(keptPos, "same.ogg"));

        Map<BlockPos, String> existing = new LinkedHashMap<BlockPos, String>();
        existing.put(replacedPos, "old.ogg");
        existing.put(keptPos, "same.ogg");
        existing.put(droppedPos, "gone.ogg");

        SourceRegistry.Plan plan = SourceRegistry.reconcile(live, existing);
        assertEquals(1, plan.create.size());
        assertEquals(createdPos, plan.create.get(0).pos);
        assertEquals("new.ogg", plan.create.get(0).track);

        assertEquals(1, plan.replace.size());
        assertEquals(replacedPos, plan.replace.get(0).pos);
        assertEquals("changed.ogg", plan.replace.get(0).track);

        assertEquals(1, plan.drop.size());
        assertEquals(droppedPos, plan.drop.get(0));
    }

    private static ClientSpeakerCache.Snapshot snapshot(PlaybackState state, long elapsedMs,
                                                       long durationMs, long receivedAtMonoMs,
                                                       long receivedAtTick, long serverTick,
                                                       long anchorTick) {
        return new ClientSpeakerCache.Snapshot(state, true, elapsedMs, durationMs,
            0, 100, 32, PlayMode.SEQUENCE, Collections.<String>emptyList(),
            receivedAtMonoMs, receivedAtTick, serverTick, anchorTick, "");
    }

    private static boolean waitingAt(Method waiting, BlockPos pos, long nowMs) throws Exception {
        return ((Boolean) waiting.invoke(null, pos, Long.valueOf(nowMs))).booleanValue();
    }

    private static void assertPrivateStatic(String name, Class<?>... parameterTypes) throws Exception {
        Method method = SpeakerPlayback.class.getDeclaredMethod(name, parameterTypes);
        assertTrue(name + " 应为 private static",
            Modifier.isPrivate(method.getModifiers()) && Modifier.isStatic(method.getModifiers()));
    }

    private static void assertPrivateStaticNamed(String name) {
        for (Method method : SpeakerPlayback.class.getDeclaredMethods()) {
            if (method.getName().equals(name)) {
                assertTrue(name + " 应为 private static",
                    Modifier.isPrivate(method.getModifiers()) && Modifier.isStatic(method.getModifiers()));
                return;
            }
        }
        throw new AssertionError("找不到阶段方法：" + name);
    }

    @SuppressWarnings("unchecked")
    private static Map<BlockPos, Object> pendingMap() throws Exception {
        Field stateField = SpeakerPlayback.class.getDeclaredField("STATE");
        stateField.setAccessible(true);
        Object state = stateField.get(null);
        Field field = state.getClass().getDeclaredField("RESUME_PENDING");
        field.setAccessible(true);
        return (Map<BlockPos, Object>) field.get(state);
    }

    private static String readSource() throws IOException {
        File file = new File(SourceTree.mainJava(), SPEAKER_PLAYBACK);
        assertTrue("找不到源码：" + file.getAbsolutePath(), file.isFile());
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static String methodBody(String source, String signaturePattern) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(signaturePattern).matcher(source);
        if (!matcher.find()) {
            return null;
        }
        int open = source.indexOf('{', matcher.end());
        if (open < 0) {
            return null;
        }
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(open, i + 1);
                }
            }
        }
        return null;
    }
}
