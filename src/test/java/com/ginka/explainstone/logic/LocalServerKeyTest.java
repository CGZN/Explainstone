package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import org.junit.Test;

/**
 * {@link LocalServerKey}：作用域键只由“本地 / 远端地址 + 端口”决定。
 *
 * <p>钉住四件事：①本地固定 {@code local}；②同一台服务器的不同写法（大小写、首尾空白、IPv6 方括号、
 * 末尾点）归到同一个键；③端口区分服务器，0 按 25565；④拿不到可用地址或端口越界返回 null，
 * 绝不猜一个键把两台服务器的结论混在一起。
 */
public class LocalServerKeyTest {

    @Test
    public void localKeyIsFixed() {
        assertEquals("local", LocalServerKey.local());
        assertEquals(LocalServerKey.LOCAL, LocalServerKey.local());
        assertTrue(LocalServerKey.isLocal("local"));
        assertTrue(LocalServerKey.isLocal(LocalServerKey.local()));
    }

    @Test
    public void onlyExactLocalKeyCountsAsLocal() {
        assertFalse(LocalServerKey.isLocal(null));
        assertFalse(LocalServerKey.isLocal(""));
        assertFalse(LocalServerKey.isLocal("LOCAL"));
        assertFalse(LocalServerKey.isLocal(" local"));
        assertFalse(LocalServerKey.isLocal("mp/local/25565"));
    }

    @Test
    public void remoteNormalizesHostIntoOneLedgerKey() {
        String expected = "mp/example.com/25565";
        assertEquals(expected, LocalServerKey.remote("example.com", 25565));
        assertEquals("大小写归一", expected, LocalServerKey.remote("Example.COM", 25565));
        assertEquals("首尾空白去掉", expected, LocalServerKey.remote("  Example.COM  ", 25565));
        assertEquals("末尾点去掉", expected, LocalServerKey.remote("Example.COM...", 25565));
        assertEquals("IPv6 方括号去掉", "mp/::1/25565", LocalServerKey.remote("[::1]", 25565));
        assertEquals("方括号外带空白", "mp/::1/25565",
            LocalServerKey.remote("  [::1]  ", 25565));
        assertEquals("IPv6 也转小写", "mp/2001:db8::a/25565",
            LocalServerKey.remote("[2001:DB8::A]", 25565));
    }

    @Test
    public void portZeroMeansDefaultAndOtherPortsSeparateServers() {
        assertEquals("mp/example.com/25565", LocalServerKey.remote("example.com", 0));
        assertEquals(LocalServerKey.remote("example.com", 0),
            LocalServerKey.remote("example.com", LocalServerKey.DEFAULT_PORT));
        assertEquals("mp/example.com/1", LocalServerKey.remote("example.com", 1));
        assertEquals("mp/example.com/65535", LocalServerKey.remote("example.com", 65535));
        assertNotEquals("不同端口是不同服务器",
            LocalServerKey.remote("example.com", 25565),
            LocalServerKey.remote("example.com", 25566));
        assertNotEquals("同一台机器的不同端口也不能合成一本账",
            LocalServerKey.remote("example.com", 1),
            LocalServerKey.remote("example.com", 2));
    }

    @Test
    public void badHostReturnsNullInsteadOfGuessing() {
        assertNull(LocalServerKey.remote(null, 25565));
        assertNull(LocalServerKey.remote("", 25565));
        assertNull(LocalServerKey.remote("   ", 25565));
        assertNull(LocalServerKey.remote("[]", 25565));
        assertNull(LocalServerKey.remote("[   ]", 25565));
        assertNull("只有末尾点不能变成空键", LocalServerKey.remote(".", 25565));
        assertNull(LocalServerKey.remote("...", 25565));
    }

    @Test
    public void hostLengthBoundaryIs255Chars() {
        char[] max = new char[LocalServerKey.MAX_HOST_CHARS];
        Arrays.fill(max, 'a');
        String maxHost = new String(max);
        assertEquals("mp/" + maxHost + "/25565", LocalServerKey.remote(maxHost, 25565));

        char[] tooLong = new char[LocalServerKey.MAX_HOST_CHARS + 1];
        Arrays.fill(tooLong, 'a');
        assertNull("超过 255 字符的地址不记",
            LocalServerKey.remote(new String(tooLong), 25565));
    }

    @Test
    public void outOfRangePortsReturnNull() {
        assertNull(LocalServerKey.remote("example.com", -1));
        assertNull(LocalServerKey.remote("example.com", 65536));
        assertNull(LocalServerKey.remote("example.com", Integer.MIN_VALUE));
        assertNull(LocalServerKey.remote("example.com", Integer.MAX_VALUE));
    }
}
