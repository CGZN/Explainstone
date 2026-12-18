package com.ginka.explainstone.logic;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

/**
 * 拒收回包的目标关联：只认"当前界面的方块就是最近一次发出操作的目标"。
 */
public class RejectGateTest {

    @After
    public void tearDown() {
        RejectGate.reset();
    }

    @Test
    public void acceptsOnlyTheMostRecentActionTarget() {
        assertFalse("没发过操作时不该认任何拒收", RejectGate.accepts(100L));
        RejectGate.noteActionSent(100L);
        assertTrue(RejectGate.accepts(100L));
        assertFalse("另一块方块的拒收不能套到当前界面", RejectGate.accepts(200L));

        RejectGate.noteActionSent(200L);
        assertTrue(RejectGate.accepts(200L));
        assertFalse("最近目标是 B 后，A 的旧拒收不再认", RejectGate.accepts(100L));
    }

    @Test
    public void resetForgetsTargetAcrossWorlds() {
        RejectGate.noteActionSent(42L);
        RejectGate.reset();
        assertFalse(RejectGate.accepts(42L));
    }
}
