package com.ginka.explainstone.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 协议常量的判据。
 *
 * <p>这些断言看着像废话，但它们钉住的是**两条会悄悄变坏的性质**：
 * <ol>
 *   <li>协议版本必须与"服务端认为的当前版本"是同一个数——两边各写一份就迟早不一致；</li>
 *   <li>任何非 {@code BLOCK} 的来源必须判为「未实现」，否则入口那一层会放一个后端不认的界面出去。</li>
 * </ol>
 */
public class ProtocolTest {

    @Test
    public void compatibleOnlyWhenSameVersion() {
        assertTrue(Protocol.isCompatible(Protocol.PROTOCOL_VERSION));
        assertFalse(Protocol.isCompatible(Protocol.PROTOCOL_VERSION + 1));
        assertFalse(Protocol.isCompatible(0));
    }

    /** 方块入口能用；其余来源一律算未实现。 */
    @Test
    public void onlyBlockSourceIsImplemented() {
        assertTrue(Protocol.isSourceImplemented(Protocol.SOURCE_BLOCK));
        assertFalse(Protocol.isSourceImplemented((byte) 1));
        assertFalse(Protocol.isSourceImplemented((byte) 99));
    }

    /** 日志里不许出现 "null" 或空字符串。 */
    @Test
    public void sourceNamesAreAlwaysResolved() {
        assertEquals("BLOCK", Protocol.nameOfSource(Protocol.SOURCE_BLOCK));
        assertEquals("UNKNOWN(1)", Protocol.nameOfSource((byte) 1));
        assertEquals("UNKNOWN(99)", Protocol.nameOfSource((byte) 99));
    }
}
