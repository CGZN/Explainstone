package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * 回归门禁：分页左栏第 0 / 2 页没有「提交并播放」按钮，{@code sendPlayButton} 为空是合法状态。
 *
 * <p>窗口纵向变小时 {@code initGui} 会重排左栏；如果哪里直接写 {@code sendPlayButton.enabled}，
 * 空引用就会让游戏在改窗口大小时崩掉（6.6.3 修复）。这里只读源码钉住：置灰只经
 * {@code updateSendPlayEnabled()} 这一处，而且它先判空。
 */
public class SpeakerScreenPagingGuardTest {

    @Test
    public void sendPlayEnabledOnlyGoesThroughNullCheckedHelper() throws IOException {
        File file = new File(SourceTree.mainJava(),
            "com/ginka/explainstone/client/gui/SpeakerScreen.java");
        String code = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        String stripped = code.replaceAll("/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
        assertEquals("sendPlayButton.enabled 只允许在 updateSendPlayEnabled() 里赋值",
            1, count(stripped, "sendPlayButton.enabled ="));
        int helper = stripped.indexOf("private void updateSendPlayEnabled()");
        assertTrue("缺少 updateSendPlayEnabled() 辅助方法", helper >= 0);
        assertTrue("updateSendPlayEnabled() 必须先判空",
            stripped.contains("if (sendPlayButton != null)"));
        assertTrue("置灰同步应在多处调用（initGui / 重建 / 勾选 / 列表点击等）",
            count(stripped, "updateSendPlayEnabled();") >= 5);
    }

    private static int count(String text, String token) {
        int count = 0;
        int from = 0;
        while (true) {
            int at = text.indexOf(token, from);
            if (at < 0) {
                return count;
            }
            count++;
            from = at + token.length();
        }
    }
}
