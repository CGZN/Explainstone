package com.ginka.explainstone.arch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * 决策 DX（N10）的源码门禁：畸形包"丢弃 + 额度 / WARN / 聊天提示"模板各自只有一个出口。
 *
 * <p>服务端 6 处畸形分支统一走 dropMalformed（补扣额度与 WARN 在 helper 内），客户端 8 处统一走
 * dropMalformed / dropMalformedWithChat；CatalogDigest 仍按旧约定只记日志、继续 accept。
 */
public class MalformedLandingGateTest {

    private static final File SRC = SourceTree.mainJava();

    @Test
    public void serverMalformedBranchesGoThroughOneHelper() throws IOException {
        String source = read("server/ServerPackets.java");
        assertEquals("旧的逐分支模板必须清干净", 0,
            occurrences(source, ".malformed() != null"));
        assertEquals("6 个畸形落点各调用一次", 6, occurrences(source, ".malformed()"));
        assertEquals("6 个调用 + 1 个 helper 定义", 7, occurrences(source, "dropMalformed("));
        assertEquals("畸形 WARN 只允许 helper 里那一处", 1,
            occurrences(source, "Log.warn(\"丢弃"));
        assertTrue(source.contains(
            "private static boolean dropMalformed(EntityPlayerMP player, String what, String malformed,"));
        assertTrue("入口已扣额度的调用方不重复扣",
            source.contains("if (!metaAlreadyCharged && !ChunkBudget.allowMeta(player.getUniqueID()))"));
        for (String line : source.split("\\r?\\n")) {
            if (line.contains(".malformed()")) {
                assertTrue("畸形分支必须经 dropMalformed：" + line.trim(),
                    line.trim().startsWith("if (dropMalformed(player,"));
            }
        }
    }

    @Test
    public void clientMalformedBranchesGoThroughTwoHelpers() throws IOException {
        String source = read("client/ClientPackets.java");
        assertEquals("旧的逐分支模板必须清干净", 0,
            occurrences(source, ".malformed() != null"));
        assertEquals("8 个畸形落点各调用一次", 8, occurrences(source, ".malformed()"));
        assertEquals("6 个直接调用 + WithChat 内部 1 次 + 定义 1 次", 8,
            occurrences(source, "dropMalformed("));
        assertEquals("2 个带聊天提示的调用 + 定义 1 次", 3,
            occurrences(source, "dropMalformedWithChat("));
        assertEquals("不再逐分支写 WARN", 0, occurrences(source, "Log.warn(\"丢弃"));
        assertEquals("WARN 只在 helper 里拼一次", 1,
            occurrences(source, "Log.warn(prefix + malformed)"));
        assertEquals("聊天提示键只出现在 WithChat helper 里", 1,
            occurrences(source, "msg.explainstone.state.bad"));
        assertTrue(source.contains(
            "private static boolean dropMalformedWithChat(String prefix, String malformed)"));
        for (String line : source.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.contains(".malformed()")) {
                assertTrue("畸形分支必须经辅助出口：" + trimmed,
                    trimmed.startsWith("if (dropMalformed(")
                        || trimmed.startsWith("if (dropMalformedWithChat(")
                        || trimmed.startsWith("dropMalformed("));
            }
        }
    }

    @Test
    public void catalogDigestMalformedStillLogsAndContinues() throws IOException {
        String source = read("client/ClientPackets.java");
        assertTrue("目录批次畸形只补日志",
            source.contains("dropMalformed(\"丢弃一份畸形的目录批次：\", digest.malformed());"));
        assertFalse("目录批次畸形不得 return（解析时已退化为 ANNOUNCE，要重问一次）",
            source.contains("if (dropMalformed(\"丢弃一份畸形的目录批次：\""));
        assertTrue("日志之后继续交给 ClientCatalog.accept",
            source.contains("ClientCatalog.accept(digest);"));
    }

    private static String read(String relative) throws IOException {
        File file = new File(SRC, "com/ginka/explainstone/" + relative);
        assertTrue("找不到源码：" + file.getAbsolutePath(), file.isFile());
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while (true) {
            int at = text.indexOf(needle, from);
            if (at < 0) {
                return count;
            }
            count++;
            from = at + needle.length();
        }
    }
}
