package io.github.jaredmdobson.concentus;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 本地补丁 P1（CVE-2017-0381）的回归测试：Concentus 的 NLSF 稳定器回退分支必须用饱和加法。
 *
 * <p>直接放在库的包下，才能调到包内可见的 {@link NLSF#silk_NLSF_stabilize}。
 */
public class NLSFPatchTest {

    /**
     * 造一个**故意不可能满足**的最小间距（20000+20000 &gt; 32768），让主循环 20 次都收不敛、
     * 必然落到回退分支；再用大的 NLSF 值让回退循环里的加法溢出 16 位。
     *
     * <p>未打补丁的原版 class 上，i=1 处 `max(30000, 20000+20000=40000)` 再强转 short
     * 会得到 -25536（随后被 `min(x, 12768)` 保留为负数）；打补丁后饱和成 32767，最终被上限
     * 压到 12768，不会出现负数。
     */
    @Test
    public void fallbackSaturatesInsteadOfWrappingNegative() {
        short[] nlsf = {20000, 30000};
        short[] deltaMin = {0, 20000, 20000};

        NLSF.silk_NLSF_stabilize(nlsf, deltaMin, 2);

        assertTrue("回退分支的加法应为饱和加法，NLSF[1] 不能回绕成负数", nlsf[1] >= 0);
        assertEquals("32767 饱和后再被上界 32768-20000 限制", 12768, nlsf[1]);
    }
}
