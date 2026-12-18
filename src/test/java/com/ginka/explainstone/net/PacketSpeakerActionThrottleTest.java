package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Field;

import org.junit.Test;

/**
 * 重扫 / 认领的 10 秒重活冷却不跨存档：换存档后不能被上一个世界的窗口挡住
 * （{@code ServerState.reset()} 会调 {@link PacketSpeakerAction#resetHeavyActionThrottle()}）。
 */
public class PacketSpeakerActionThrottleTest {

    @Test
    public void resetClearsTheHeavyActionCooldown() throws Exception {
        Field field = PacketSpeakerAction.class.getDeclaredField("heavyActionNextAtMs");
        field.setAccessible(true);
        field.setLong(null, System.currentTimeMillis() + 60_000L);
        PacketSpeakerAction.resetHeavyActionThrottle();
        assertEquals("关停 / 换存档后冷却时间戳应归零", 0L, field.getLong(null));
    }
}
