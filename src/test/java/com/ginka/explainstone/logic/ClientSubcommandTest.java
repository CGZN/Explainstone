package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.List;

import org.junit.Test;

/**
 * 子命令名表：每个名字都认得出来、每对别名都指向同一个命令、补全只给主名。
 *
 * <p>这一组测试的失败形态很具体：加了一条命令但忘了进表 → 命令敲下去回用法（看起来像"没实现"）；
 * 别名没进 {@code of} → 玩家敲 {@code /es remove} 被告知"没有这个命令"。
 */
public class ClientSubcommandTest {

    @Test
    public void everyNameResolvesToItself() {
        for (ClientSubcommand sub : ClientSubcommand.values()) {
            assertSame(sub, ClientSubcommand.of(sub.id()));
            // 大小写不敏感
            assertSame(sub, ClientSubcommand.of(sub.id().toUpperCase()));
        }
    }

    @Test
    public void aliasesPointAtTheSameCommand() {
        assertSame(ClientSubcommand.DEL, ClientSubcommand.of("remove"));
        assertSame(ClientSubcommand.NONE, ClientSubcommand.of("clear"));
        assertSame(ClientSubcommand.SERVER, ClientSubcommand.of("admin"));
    }

    @Test
    public void unknownAndNullAreRejected() {
        // 认不出就返回 null：调用方据此回用法，不能静默当成某个命令
        assertNull(ClientSubcommand.of("nope"));
        assertNull(ClientSubcommand.of(""));
        assertNull(ClientSubcommand.of(null));
    }

    @Test
    public void completionsAreMainNamesOnly() {
        List<String> names = ClientSubcommand.names();
        assertEquals(ClientSubcommand.values().length, names.size());
        assertEquals(names.size(), new HashSet<String>(names).size());
        for (ClientSubcommand sub : ClientSubcommand.values()) {
            assertTrue(names.contains(sub.id()));
        }
        // 别名不进补全（不然 Tab 环会变长一倍）
        assertTrue(!names.contains("remove"));
        assertTrue(!names.contains("clear"));
        assertTrue(!names.contains("admin"));
    }
}
