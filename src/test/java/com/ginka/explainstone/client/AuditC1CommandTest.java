package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.speaker.PlayMode;

/**
 * 6.7.4 审计客户端命令侧（AUD-C1-2 / C1-3 / C1-4 / C1-5）的纯判据：
 * 时长补报前的曲目比对、带空格的 upload 文件名、mode token、target 参数形态。
 */
public class AuditC1CommandTest {

    // ---- AUD-C1-2: 延迟补报前当前曲目 == 等待的曲目 ----

    @Test
    public void deferredDurationOnlyAppliesToSameTrack() {
        assertTrue(CommandExplainstone.durationStillApplies("a.ogg", "a.ogg"));
        assertFalse(CommandExplainstone.durationStillApplies("a.ogg", "b.ogg"));
        assertFalse(CommandExplainstone.durationStillApplies("a.ogg", null));
        assertFalse(CommandExplainstone.durationStillApplies(null, "a.ogg"));
        assertFalse(CommandExplainstone.durationStillApplies("A.ogg", "a.ogg"));
    }

    // ---- AUD-C1-3: /es upload 的文件名可以带空格 ----

    @Test
    public void uploadArgsJoinSpacesAndOnlyTrailingConfirmIsFlag() {
        assertNull(CommandExplainstone.parseUploadArgs(new String[] { "upload" }));
        assertNull(CommandExplainstone.parseUploadArgs(null));

        CommandExplainstone.UploadArgs plain = CommandExplainstone.parseUploadArgs(
            new String[] { "upload", "C418" });
        assertNotNull(plain);
        assertEquals("C418.ogg", plain.name);
        assertFalse(plain.confirmed);

        CommandExplainstone.UploadArgs spaced = CommandExplainstone.parseUploadArgs(
            new String[] { "upload", "my", "song.ogg" });
        assertNotNull(spaced);
        assertEquals("my song.ogg", spaced.name);
        assertFalse(spaced.confirmed);
        assertEquals("带空格的名字本身是合法名字", "my song.ogg", TrackNames.sanitize(spaced.name));

        CommandExplainstone.UploadArgs spacedConfirm = CommandExplainstone.parseUploadArgs(
            new String[] { "upload", "my", "song.ogg", "confirm" });
        assertNotNull(spacedConfirm);
        assertEquals("my song.ogg", spacedConfirm.name);
        assertTrue(spacedConfirm.confirmed);

        CommandExplainstone.UploadArgs noExtConfirm = CommandExplainstone.parseUploadArgs(
            new String[] { "upload", "my", "song", "confirm" });
        assertNotNull(noExtConfirm);
        assertEquals("my song.ogg", noExtConfirm.name);
        assertTrue(noExtConfirm.confirmed);

        CommandExplainstone.UploadArgs confirmInsideName = CommandExplainstone.parseUploadArgs(
            new String[] { "upload", "my", "confirm", "song.ogg" });
        assertNotNull(confirmInsideName);
        assertEquals("my confirm song.ogg", confirmInsideName.name);
        assertFalse(confirmInsideName.confirmed);

        CommandExplainstone.UploadArgs confirmOgg = CommandExplainstone.parseUploadArgs(
            new String[] { "upload", "confirm.ogg" });
        assertNotNull(confirmOgg);
        assertEquals("confirm.ogg", confirmOgg.name);
        assertFalse(confirmOgg.confirmed);
    }

    // ---- AUD-C1-4: /es mode token 与用法同一份表 ----

    @Test
    public void modeTokenParsingRejectsUnknownInsteadOfFallingBack() {
        assertEquals(PlayMode.SEQUENCE, CommandExplainstone.parseMode("seq"));
        assertEquals(PlayMode.SEQUENCE, CommandExplainstone.parseMode("SEQ"));
        assertEquals(PlayMode.REPEAT_ONE, CommandExplainstone.parseMode("repeat"));
        assertEquals(PlayMode.REPEAT_ONE, CommandExplainstone.parseMode("one"));
        assertEquals(PlayMode.REPEAT_ONE, CommandExplainstone.parseMode("ONE"));
        assertNull(CommandExplainstone.parseMode("repeatt"));
        assertNull(CommandExplainstone.parseMode("sequence"));
        assertNull(CommandExplainstone.parseMode(""));
        assertNull(CommandExplainstone.parseMode(null));
    }

    // ---- AUD-C1-5: /es target 参数形态表驱动（1–4 个 token） ----

    @Test
    public void targetArgsTableDrivenByTokenCount() {
        assertEquals(CommandExplainstone.TARGET_ARGS_NEAREST,
            CommandExplainstone.targetArgKind(new String[] { "target" }.length));
        assertEquals(CommandExplainstone.TARGET_ARGS_MISSING,
            CommandExplainstone.targetArgKind(new String[] { "target", "10" }.length));
        assertEquals(CommandExplainstone.TARGET_ARGS_MISSING,
            CommandExplainstone.targetArgKind(new String[] { "target", "10", "64" }.length));
        assertEquals(CommandExplainstone.TARGET_ARGS_COORDS,
            CommandExplainstone.targetArgKind(new String[] { "target", "10", "64", "-5" }.length));

        assertNull(CommandExplainstone.parseTargetCoords(new String[] { "target" }));
        assertNull(CommandExplainstone.parseTargetCoords(new String[] { "target", "10" }));
        assertNull(CommandExplainstone.parseTargetCoords(new String[] { "target", "10", "64" }));
        int[] xyz = CommandExplainstone.parseTargetCoords(
            new String[] { "target", "10", "64", "-5" });
        assertNotNull(xyz);
        assertEquals(10, xyz[0]);
        assertEquals(64, xyz[1]);
        assertEquals(-5, xyz[2]);
        assertNull("非整数坐标按用法回绝",
            CommandExplainstone.parseTargetCoords(new String[] { "target", "10", "x", "5" }));
        assertNull(CommandExplainstone.parseTargetCoords(null));
    }
}
