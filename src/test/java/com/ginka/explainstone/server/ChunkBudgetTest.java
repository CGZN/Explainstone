package com.ginka.explainstone.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.UUID;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.testutil.ConfigDirRule;

import org.junit.ClassRule;

/**
 * 讲解石操作包（{@code PacketSpeakerAction}）的每玩家每 tick 限速：所有动作共用同一只桶。
 */
public class ChunkBudgetTest {

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static final UUID ALICE = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID BOB = UUID.fromString("00000000-0000-0000-0000-000000000002");

    @Before
    public void setUp() {
        ChunkBudget.reset();
    }

    @AfterClass
    public static void tearDown() {
        ChunkBudget.reset();
    }

    @Test
    public void speakerActionIsCappedPerTickAndRefillsNextTick() {
        ChunkBudget.tick();
        for (int i = 0; i < 8; i++) {
            assertTrue("第 " + (i + 1) + " 条应放行", ChunkBudget.allowSpeakerAction(ALICE));
        }
        assertFalse("同一 tick 第 9 条应被限速丢弃", ChunkBudget.allowSpeakerAction(ALICE));

        ChunkBudget.tick();
        assertTrue("下一 tick 额度应重新给满", ChunkBudget.allowSpeakerAction(ALICE));
    }

    @Test
    public void budgetsArePerPlayer() {
        ChunkBudget.tick();
        for (int i = 0; i < 8; i++) {
            assertTrue(ChunkBudget.allowSpeakerAction(ALICE));
        }
        assertFalse(ChunkBudget.allowSpeakerAction(ALICE));
        assertTrue("另一个玩家不应被别人的超额连坐", ChunkBudget.allowSpeakerAction(BOB));
    }

    @Test
    public void forgetClearsWindowImmediately() {
        ChunkBudget.tick();
        for (int i = 0; i < 8; i++) {
            assertTrue(ChunkBudget.allowSpeakerAction(ALICE));
        }
        assertFalse(ChunkBudget.allowSpeakerAction(ALICE));
        ChunkBudget.forget(ALICE);
        assertTrue("下线重连应重新从满额度开始", ChunkBudget.allowSpeakerAction(ALICE));
    }

    @Test
    public void resetClearsAllWindowsAndTick() {
        ChunkBudget.tick();
        for (int i = 0; i < 8; i++) {
            assertTrue(ChunkBudget.allowSpeakerAction(ALICE));
        }
        assertFalse(ChunkBudget.allowSpeakerAction(ALICE));
        ChunkBudget.reset();
        assertTrue(ChunkBudget.allowSpeakerAction(ALICE));
    }
}
