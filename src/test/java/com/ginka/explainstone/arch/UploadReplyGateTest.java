package com.ginka.explainstone.arch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Pattern;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * 决策 DX（N1）的源码门禁：上传回执 18 个码只由 logic/UploadReplyTable 定义一份，
 * 客户端 UI 与本地索引都按表驱动，不再各自维护按码 switch；PacketUploadReply 的公开常量
 * 只做表常量的别名。
 */
public class UploadReplyGateTest {

    private static final File SRC = SourceTree.mainJava();

    @Test
    public void uploaderDrivesReplyActionsFromTable() throws IOException {
        String source = read("client/Uploader.java");
        assertTrue("Uploader.onReply 必须先查表",
            source.contains("UploadReplyTable.of(code)"));
        assertTrue(source.contains("UploadReplyTable.UiAction.START_SENDING"));
        assertTrue(source.contains("UploadReplyTable.UiAction.FINISH"));
        assertTrue(source.contains("UploadReplyTable.UiAction.ASK_CONFIRM"));
        assertTrue(source.contains("UploadReplyTable.ServerUsage.BYTES"));
        assertTrue(source.contains("UploadReplyTable.ServerUsage.TRACKS"));
        assertTrue(source.contains("formatFailure(rule, message, current.name)"));
        assertFalse("Uploader 不得再按回执码写 switch",
            source.contains("case PacketUploadReply."));
        assertFalse("Uploader 不得再 switch (message.code())",
            source.contains("switch (message.code())"));
    }

    @Test
    public void localIndexDrivesOutcomesFromTable() throws IOException {
        String source = read("client/LocalMusicIndex.java");
        assertTrue("markUploadResult 必须先查表",
            source.contains("UploadReplyTable.of(replyCode)"));
        assertTrue("落账按表项落点分流",
            source.contains("switch (rule.indexOutcome)"));
        assertTrue("HASH_MISMATCH 仍要作废旧哈希并重排预哈希",
            source.contains("case FAILURE_REHASH:"));
        assertTrue(source.contains("workingIndex.invalidateHash(name)"));
        assertFalse("LocalMusicIndex 不得再按回执码写 switch",
            source.contains("case PacketUploadReply."));
        assertFalse("LocalMusicIndex 不得再 switch (replyCode)",
            source.contains("switch (replyCode)"));
    }

    @Test
    public void packetConstantsOnlyAliasTable() throws IOException {
        String source = read("net/PacketUploadReply.java");
        assertEquals("18 个公开回执码常量", 18,
            occurrences(source, "public static final byte "));
        assertEquals("每个常量都必须写成表常量别名", 18,
            occurrences(source, "= UploadReplyTable."));
        assertFalse("不允许再出现回执码数字字面量",
            Pattern.compile("public\\s+static\\s+final\\s+byte\\s+\\w+\\s*=\\s*-?\\d")
                .matcher(source).find());
    }

    @Test
    public void tableIsTheSingleDefinitionInLogic() throws IOException {
        String source = read("logic/UploadReplyTable.java");
        assertEquals("纯表应有 18 行", 18, occurrences(source, "new Reply("));
        assertFalse(source.contains("net.minecraft"));
        assertFalse(source.contains("org.lwjgl"));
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
