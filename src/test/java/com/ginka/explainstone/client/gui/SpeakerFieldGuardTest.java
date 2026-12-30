package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * 回归门禁（6.7 线）：主界面音量 / 范围输入框与服务端口径一致，快照晚到会回填，
 * 窗口重排保留未提交编辑、不拿默认值覆盖服务端配置；/es vol、/es range 越界也按用法回绝（A-1 / A-2）。
 */
public class SpeakerFieldGuardTest {

    @Test
    public void fieldRangesDefaultsAndBackfillFollowServerConstants() throws IOException {
        String code = stripped("com/ginka/explainstone/client/gui/SpeakerScreen.java");
        assertTrue("必须引用服务端音量常量",
            code.contains("SpeakerTileEntity.VOLUME_MIN")
                && code.contains("SpeakerTileEntity.VOLUME_MAX")
                && code.contains("SpeakerTileEntity.VOLUME_DEFAULT"));
        assertTrue("必须引用服务端范围常量",
            code.contains("SpeakerTileEntity.RANGE_MIN")
                && code.contains("SpeakerTileEntity.RANGE_MAX")
                && code.contains("SpeakerTileEntity.RANGE_DEFAULT"));
        assertFalse("范围不再写死 1–64", code.contains(", 1, 64)"));
        assertFalse("快照缺失不再用 16", code.contains("snapshot == null ? 16"));

        String buildFields = between(code, "private void buildFields()", "private GuiTextField newTextField");
        assertTrue("打开界面时用服务端默认值兜底",
            buildFields.contains("SpeakerTileEntity.VOLUME_DEFAULT")
                && buildFields.contains("SpeakerTileEntity.RANGE_DEFAULT"));

        String updateScreen = between(code, "public void updateScreen()", "protected void actionPerformed");
        assertTrue("每 tick 回填快照值", updateScreen.contains("syncFieldsFromSnapshot();"));
        String syncBody = between(code, "private void syncFieldsFromSnapshot()", "public void onGuiClosed()");
        assertTrue("未编辑且未聚焦才回填音量",
            syncBody.contains("!volumeEdited && !volumeField.isFocused()"));
        assertTrue("未编辑且未聚焦才回填范围",
            syncBody.contains("!rangeEdited && !rangeField.isFocused()"));

        String commit = between(code, "private void commitFields()", "private int parse(");
        assertTrue("音量提交用服务端区间",
            commit.contains("SpeakerTileEntity.VOLUME_MIN, SpeakerTileEntity.VOLUME_MAX"));
        assertTrue("范围提交用服务端区间",
            commit.contains("SpeakerTileEntity.RANGE_MIN, SpeakerTileEntity.RANGE_MAX"));
    }

    @Test
    public void windowRebuildKeepsPendingEditsButClearsThemWhenTooSmall() throws IOException {
        String code = stripped("com/ginka/explainstone/client/gui/SpeakerScreen.java");
        String initGui = between(code, "public void initGui()", "private Sidebar buildSidebar()");
        assertTrue("重排前保存未提交的音量文本",
            initGui.contains("volumeEdited && volumeField != null ? volumeField.getText() : null"));
        assertTrue("重排前保存未提交的范围文本",
            initGui.contains("rangeEdited && rangeField != null ? rangeField.getText() : null"));
        assertTrue("重建后放回音量文本", initGui.contains("volumeField.setText(pendingVolume);"));
        assertTrue("重建后放回范围文本", initGui.contains("rangeField.setText(pendingRange);"));
        assertTrue("太小不建框时清掉音量编辑标志", initGui.contains("volumeEdited = false;"));
        assertTrue("太小不建框时清掉范围编辑标志", initGui.contains("rangeEdited = false;"));
    }

    @Test
    public void commandRejectsOutOfRangeNumber() throws IOException {
        String code = stripped("com/ginka/explainstone/client/CommandExplainstone.java");
        String cmd = between(code, "private void cmdNumber(", "private void cmdMode(");
        assertTrue("音量命令按服务端区间校验",
            cmd.contains("SpeakerTileEntity.VOLUME_MIN")
                && cmd.contains("SpeakerTileEntity.VOLUME_MAX")
                && cmd.contains("msg.explainstone.number.usage_volume"));
        assertTrue("范围命令按服务端区间校验",
            cmd.contains("SpeakerTileEntity.RANGE_MIN")
                && cmd.contains("SpeakerTileEntity.RANGE_MAX")
                && cmd.contains("msg.explainstone.number.usage_range"));
    }

    private static String stripped(String relative) throws IOException {
        File file = new File(SourceTree.mainJava(), relative);
        String code = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        return code.replaceAll("/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
    }

    private static String between(String text, String start, String end) {
        int from = text.indexOf(start);
        assertTrue("缺少起点 " + start, from >= 0);
        int to = text.indexOf(end, from + start.length());
        assertTrue("缺少终点 " + end, to > from);
        return text.substring(from, to);
    }
}
