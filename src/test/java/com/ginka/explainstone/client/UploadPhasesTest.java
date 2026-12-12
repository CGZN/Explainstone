package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@code UploadPhases} 的三条判据——它们对应 S3 点名的三条异常路径：断网、超时、同名重复。
 *
 * <p>这些判据最容易在"顺手加个超时"时被改坏，而且改坏以后**只有真传过大文件才会撞上**：
 * 32 MiB 的歌按 28KB × 4/tick 要传 14 秒，一旦把发片阶段也纳入空闲判死，第 10 秒就自己放弃，
 * 界面上只留一句"超时"。
 */
public class UploadPhasesTest {

    // ---- 断网：发片阶段不许被判死，等回话阶段必须判 ----

    @Test
    public void sendingIsNeverTimedOut() {
        UploadPhases.Step step = UploadPhases.stepOf(UploadPhases.SENDING);
        assertEquals(UploadPhases.Step.PUMP, step);
        assertFalse(UploadPhases.hasIdleTimeout(step));
    }

    @Test
    public void waitingForReplyIsTimedOut() {
        // 受理与收尾都在等一个明确的回话：没有回话就是断网，该判死
        assertEquals(UploadPhases.Step.WAIT_REPLY, UploadPhases.stepOf(UploadPhases.WAIT_ACCEPT));
        assertEquals(UploadPhases.Step.WAIT_REPLY, UploadPhases.stepOf(UploadPhases.WAIT_DONE));
        assertTrue(UploadPhases.hasIdleTimeout(UploadPhases.Step.WAIT_REPLY));
    }

    // ---- 超时：各类相位的时限归属 ----

    @Test
    public void checkingWaitsOnHash() {
        UploadPhases.Step step = UploadPhases.stepOf(UploadPhases.CHECKING);
        assertEquals(UploadPhases.Step.WAIT_HASH, step);
        assertTrue(UploadPhases.hasIdleTimeout(step));
    }

    @Test
    public void waitingForConfirmIsNeverTimedOut() {
        // 确认框是给人读的：时限由 CONFIRM_TICKS 单独管，不归"空闲 10 秒"这一套
        UploadPhases.Step step = UploadPhases.stepOf(UploadPhases.WAIT_CONFIRM);
        assertEquals(UploadPhases.Step.NONE, step);
        assertFalse(UploadPhases.hasIdleTimeout(step));
    }

    @Test
    public void readyAsksImmediately() {
        // 检查完了就该问，不能停在"可以问却没问"；这一步也不按空闲判死
        UploadPhases.Step step = UploadPhases.stepOf(UploadPhases.READY);
        assertEquals(UploadPhases.Step.ASK_ACCEPT, step);
        assertFalse(UploadPhases.hasIdleTimeout(step));
    }

    @Test
    public void unknownPhaseFallsBackToWaitingReply() {
        // 与拆之前那串 if 的最后一段一致：剩下的都按"等回话、可超时"处理。
        // 这样多出一个相位时是"能被收掉"，而不是永远挂着。
        assertEquals(UploadPhases.Step.WAIT_REPLY, UploadPhases.stepOf(99));
        assertEquals(UploadPhases.Step.WAIT_REPLY, UploadPhases.stepOf(-1));
    }

    @Test
    public void everyPhaseHasAStep() {
        int[] all = {UploadPhases.CHECKING, UploadPhases.READY, UploadPhases.WAIT_CONFIRM,
            UploadPhases.WAIT_ACCEPT, UploadPhases.SENDING, UploadPhases.WAIT_DONE};
        for (int phase : all) {
            assertTrue("相位 " + phase + " 没有对应的 Step", UploadPhases.stepOf(phase) != null);
        }
    }

    // ---- 同名重复 / 迟到回执 ----

    @Test
    public void staleReplyIsIgnored() {
        // 上一首的回话（token 11）迟到，现在这一首是 12：必须丢掉
        assertTrue(UploadPhases.isStaleReply(11, 12));
        // 老服务端不回声 token（0）：没有区分能力，一律当真
        assertFalse(UploadPhases.isStaleReply(0, 12));
        // 就是这一首
        assertFalse(UploadPhases.isStaleReply(12, 12));
    }
}
