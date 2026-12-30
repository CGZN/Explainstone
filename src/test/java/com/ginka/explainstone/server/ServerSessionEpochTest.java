package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 统一服务端会话代次（决策 DN）：单调递增，旧代次与超前代次都不算当前。
 *
 * <p>不断言初值为 0 或固定差值：同一 JVM 里其它用例会先推进代次。
 */
public class ServerSessionEpochTest {

    @Test
    public void advanceInvalidatesPreviousEpochAndOnlyLatestIsCurrent() {
        int before = ServerSessionEpoch.current();
        assertTrue("当前代次必须被认作当前", ServerSessionEpoch.isCurrent(before));

        int next = ServerSessionEpoch.advance();
        assertTrue("推进后代次必须严格变大", next > before);
        assertEquals("current() 必须反映刚推进的结果", next, ServerSessionEpoch.current());
        assertFalse("旧代次一律不再有效", ServerSessionEpoch.isCurrent(before));
        assertTrue("新代次有效", ServerSessionEpoch.isCurrent(next));
        assertFalse("尚未到达的代次不可能是当前", ServerSessionEpoch.isCurrent(next + 1));
        assertFalse("负数代次不是当前", ServerSessionEpoch.isCurrent(-1));
    }
}
