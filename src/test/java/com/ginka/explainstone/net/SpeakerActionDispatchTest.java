package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * U65：{@code PacketSpeakerAction} 动作分发拆分的纯逻辑判据。
 *
 * <p>裸 JVM 里没有服务端与玩家世界：这里钉住拆分后仍必须是纯逻辑的三件事——
 * ① 14 个已知动作号一个不漏、且每个都能落到 {@link SpeakerActionDispatch.ActionGroup}
 * （未知动作号既不被 {@code isKnownAction} 认识，也没有分组，由 {@code handle} 在 switch 之前
 * 以 {@code PacketRejected.UNKNOWN_ACTION} 整包拒收）；② {@code isKnownAction} 的集合不变；
 * ③ 重活节流与房主判定不变（不用 {@code Thread.sleep}）。
 */
public class SpeakerActionDispatchTest {

    /** 已知动作全集：0/1/2/3/5/6/7/8/9/10/14/15/16/17（4 已退役，11–13 留给 U18/U19）。 */
    private static final byte[] KNOWN_ACTIONS = {
        PacketSpeakerAction.SET_TRACKS,
        PacketSpeakerAction.SET_VOLUME,
        PacketSpeakerAction.SET_RANGE,
        PacketSpeakerAction.SET_MODE,
        PacketSpeakerAction.PLAY,
        PacketSpeakerAction.PAUSE,
        PacketSpeakerAction.STOP,
        PacketSpeakerAction.REPORT_DURATION,
        PacketSpeakerAction.QUERY,
        PacketSpeakerAction.REQUEST_STATE,
        PacketSpeakerAction.REQUEST_LIST,
        PacketSpeakerAction.SET_TRACKS_AND_PLAY,
        PacketSpeakerAction.RESCAN,
        PacketSpeakerAction.ADOPT_CACHE
    };

    /** 不认识的动作号：退役的 4、预留的 11/12/13、越界与负值。 */
    private static final byte[] UNKNOWN_ACTIONS = {
        4, 11, 12, 13, 18, 99, -1, Byte.MIN_VALUE, Byte.MAX_VALUE
    };

    @Before
    public void resetThrottleBefore() {
        PacketSpeakerAction.resetHeavyActionThrottle();
    }

    @After
    public void resetThrottleAfter() {
        PacketSpeakerAction.resetHeavyActionThrottle();
    }

    /** 合法动作集合完整：恰好 14 个已知动作，且每个都有一个分发语义组。 */
    @Test
    public void knownActionSetIsCompleteAndEveryKnownActionIsDispatchable() {
        assertEquals("已知动作必须是 14 个", 14, KNOWN_ACTIONS.length);
        Set<Byte> expected = new HashSet<Byte>();
        for (int i = 0; i < KNOWN_ACTIONS.length; i++) {
            byte action = KNOWN_ACTIONS[i];
            assertTrue("动作 " + action + " 必须是已知动作",
                PacketSpeakerAction.isKnownAction(action));
            assertNotNull("已知动作 " + action + " 必须能落到分发语义组",
                SpeakerActionDispatch.groupOf(action));
            assertTrue("动作常量重复：" + action, expected.add(Byte.valueOf(action)));
        }
        // 全字节域扫描：认识的恰好是这 14 个，一个不多一个不少
        Set<Byte> actual = new HashSet<Byte>();
        for (int code = Byte.MIN_VALUE; code <= Byte.MAX_VALUE; code++) {
            byte action = (byte) code;
            if (PacketSpeakerAction.isKnownAction(action)) {
                actual.add(Byte.valueOf(action));
            }
        }
        assertEquals("isKnownAction 的已知集合变了", expected, actual);
    }

    /** 14 个动作按语义分组：每个已知动作对应的组与拆分前 switch 的语义一致。 */
    @Test
    public void knownActionsMapToTheExpectedSemanticGroups() {
        assertEquals(SpeakerActionDispatch.ActionGroup.TRACKS,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.SET_TRACKS));
        assertEquals(SpeakerActionDispatch.ActionGroup.SETTING,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.SET_VOLUME));
        assertEquals(SpeakerActionDispatch.ActionGroup.SETTING,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.SET_RANGE));
        assertEquals(SpeakerActionDispatch.ActionGroup.SETTING,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.SET_MODE));
        assertEquals(SpeakerActionDispatch.ActionGroup.PLAY,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.PLAY));
        assertEquals(SpeakerActionDispatch.ActionGroup.TRANSPORT,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.PAUSE));
        assertEquals(SpeakerActionDispatch.ActionGroup.TRANSPORT,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.STOP));
        assertEquals(SpeakerActionDispatch.ActionGroup.REPORT_DURATION,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.REPORT_DURATION));
        assertEquals(SpeakerActionDispatch.ActionGroup.QUERY,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.QUERY));
        assertEquals(SpeakerActionDispatch.ActionGroup.REQUEST_STATE,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.REQUEST_STATE));
        assertEquals(SpeakerActionDispatch.ActionGroup.REQUEST_LIST,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.REQUEST_LIST));
        assertEquals(SpeakerActionDispatch.ActionGroup.TRACKS_AND_PLAY,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.SET_TRACKS_AND_PLAY));
        assertEquals(SpeakerActionDispatch.ActionGroup.RESCAN,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.RESCAN));
        assertEquals(SpeakerActionDispatch.ActionGroup.ADOPT_CACHE,
            SpeakerActionDispatch.groupOf(PacketSpeakerAction.ADOPT_CACHE));
    }

    /** 未知动作拒绝：既不是已知动作，也没有分发组；拒绝分支在 switch 分发之前。 */
    @Test
    public void unknownActionsAreRejectedBeforeDispatch() throws IOException {
        for (int i = 0; i < UNKNOWN_ACTIONS.length; i++) {
            byte action = UNKNOWN_ACTIONS[i];
            assertFalse("动作 " + action + " 不该被当成已知动作",
                PacketSpeakerAction.isKnownAction(action));
            assertNull("未知动作 " + action + " 不该有分发组",
                SpeakerActionDispatch.groupOf(action));
        }
        // 全字节域：分组集合与 isKnownAction 集合完全一致
        for (int code = Byte.MIN_VALUE; code <= Byte.MAX_VALUE; code++) {
            byte action = (byte) code;
            assertTrue("动作 " + action + " 的 isKnownAction 与 dispatch 分组不一致",
                PacketSpeakerAction.isKnownAction(action)
                    == (SpeakerActionDispatch.groupOf(action) != null));
        }
        // 拒绝走的是 handle 里的整包校验，且发生在按组 switch 分发之前
        String source = readSource("SpeakerActionDispatch.java");
        assertTrue("必须经 PacketSpeakerAction.isKnownAction 判定已知动作",
            source.contains("!PacketSpeakerAction.isKnownAction(action)"));
        assertTrue("未知动作必须以 UNKNOWN_ACTION 拒收",
            source.contains("PacketRejected.UNKNOWN_ACTION"));
        int rejectAt = source.indexOf("PacketRejected.UNKNOWN_ACTION");
        int switchAt = source.indexOf("switch (group)");
        assertTrue("必须存在按组 switch 分发", switchAt >= 0);
        assertTrue("未知动作拒收必须在 switch 分发之前", rejectAt >= 0 && rejectAt < switchAt);
    }

    /** isKnownAction 逐码不变：已知全真，未知全假（含已退役的 4 与预留给 U18/U19 的 11–13）。 */
    @Test
    public void isKnownActionIsUnchanged() {
        for (int i = 0; i < KNOWN_ACTIONS.length; i++) {
            assertTrue(PacketSpeakerAction.isKnownAction(KNOWN_ACTIONS[i]));
        }
        assertFalse("4 已退役，不许认", PacketSpeakerAction.isKnownAction((byte) 4));
        assertFalse("11 预留给 U18", PacketSpeakerAction.isKnownAction((byte) 11));
        assertFalse("12 预留给 U18", PacketSpeakerAction.isKnownAction((byte) 12));
        assertFalse("13 预留给 U19", PacketSpeakerAction.isKnownAction((byte) 13));
        assertFalse(PacketSpeakerAction.isKnownAction((byte) 18));
        assertFalse(PacketSpeakerAction.isKnownAction((byte) -1));
    }

    /** 房主判定不变：owner 非空且忽略大小写等于玩家名；空 owner / 空白 / null 一律不放行。 */
    @Test
    public void hostNameRuleIsUnchanged() {
        assertFalse(PacketSpeakerAction.isHostName(null, "alice"));
        assertFalse(PacketSpeakerAction.isHostName("", "alice"));
        assertFalse(PacketSpeakerAction.isHostName("   ", "alice"));
        assertTrue(PacketSpeakerAction.isHostName("Alice", "alice"));
        assertTrue(PacketSpeakerAction.isHostName("bob", "BOB"));
        assertFalse(PacketSpeakerAction.isHostName("alice", "bob"));
        assertFalse(PacketSpeakerAction.isHostName("alice", null));
        assertFalse(PacketSpeakerAction.isHostName(null, null));
    }

    /** 重活节流判定不变：冷却窗口内拒绝，reset 后放行一次并把窗口推到冷却之后，再调用即被挡。 */
    @Test
    public void heavyActionThrottleIsUnchanged() throws Exception {
        Field field = PacketSpeakerAction.class.getDeclaredField("heavyActionNextAtMs");
        field.setAccessible(true);
        try {
            long blockedUntil = System.currentTimeMillis() + 60_000L;
            field.setLong(null, blockedUntil);
            assertFalse("冷却窗口内重活必须被节流", PacketSpeakerAction.allowHeavyAction());
            assertEquals("被节流时不得改动冷却窗口", blockedUntil, field.getLong(null));

            PacketSpeakerAction.resetHeavyActionThrottle();
            assertEquals("reset 后冷却时间戳应归零", 0L, field.getLong(null));
            assertTrue("reset 后第一次重活应放行", PacketSpeakerAction.allowHeavyAction());
            assertTrue("放行后必须把窗口推到未来", field.getLong(null) > 0L);
            assertFalse("同一窗口内第二次重活必须被节流", PacketSpeakerAction.allowHeavyAction());
        } finally {
            PacketSpeakerAction.resetHeavyActionThrottle();
        }
    }

    private static String readSource(String fileName) throws IOException {
        File file = new File(SourceTree.mainJava(), "com/ginka/explainstone/net/" + fileName);
        assertTrue("找不到源码：" + file.getAbsolutePath(), file.isFile());
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }
}
