package com.ginka.explainstone.util;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@code MessageKey} 发后缀之前要查 lang 里到底有没有那个键。
 *
 * <p>查错的代价很直接：发一个不存在的键，聊天里就是 {@code msg.explainstone.admin.deleted.sp}
 * 这样一串键名。所以这里钉住三件事——有变体的认得、被合并掉的不认、原键永远认得。
 */
public class MessageKeyTest {

    /** 单人改写过的那句：{@code .sp} 确实在 lang 里。 */
    @Test
    public void knowsVariantThatExists() {
        assertTrue(MessageKey.hasKey("gui.explainstone.send.sp"));
    }

    /** 播放 / 暂停 / 停止两侧同字，4.4.2 就并成一条了，不该有后缀。 */
    @Test
    public void rejectsVariantThatWasMergedAway() {
        assertFalse(MessageKey.hasKey("gui.explainstone.play.sp"));
        assertFalse(MessageKey.hasKey("msg.explainstone.usage.sp"));
    }

    /** 不留 {@code .mp}：多人那侧就是兜底键本身。 */
    @Test
    public void noMultiplayerVariantsLeft() {
        assertFalse(MessageKey.hasKey("gui.explainstone.send.mp"));
    }

    /** 原键一直在，所以"查不到变体"总有退路。 */
    @Test
    public void alwaysKnowsBaseKeys() {
        assertTrue(MessageKey.hasKey("gui.explainstone.send"));
        assertTrue(MessageKey.hasKey("msg.explainstone.usage"));
    }
}
