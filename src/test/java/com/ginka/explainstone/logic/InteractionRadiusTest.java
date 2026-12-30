package com.ginka.explainstone.logic;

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
 * 决策 DX（N9）：交互 / 取数据 / 状态广播三档半径的唯一常量表。
 *
 * <p>以前 8 / 48 / 64 散在方块交互、动作包、对账包、网络广播、播放扫描与命令目标选择里；
 * 这里既校验常量彼此关系，也钉住六个消费点改读共享常量、不再留旧魔数。
 */
public class InteractionRadiusTest {

    private static final File SRC = SourceTree.mainJava();

    @Test
    public void blocksAndSquaredValuesStayInSync() {
        assertEquals(8, InteractionRadius.INTERACT_BLOCKS);
        assertEquals(48, InteractionRadius.DATA_BLOCKS);
        assertEquals(64, InteractionRadius.BROADCAST_BLOCKS);
        assertTrue("三档半径必须依次放宽",
            InteractionRadius.INTERACT_BLOCKS < InteractionRadius.DATA_BLOCKS
                && InteractionRadius.DATA_BLOCKS < InteractionRadius.BROADCAST_BLOCKS);
        assertEquals(64.0D, InteractionRadius.INTERACT_DISTANCE_SQ, 0.0D);
        assertEquals(2304.0D, InteractionRadius.DATA_DISTANCE_SQ, 0.0D);
        assertEquals(4096.0D, InteractionRadius.BROADCAST_DISTANCE_SQ, 0.0D);
        assertEquals((double) InteractionRadius.INTERACT_BLOCKS * InteractionRadius.INTERACT_BLOCKS,
            InteractionRadius.INTERACT_DISTANCE_SQ, 0.0D);
        assertEquals((double) InteractionRadius.DATA_BLOCKS * InteractionRadius.DATA_BLOCKS,
            InteractionRadius.DATA_DISTANCE_SQ, 0.0D);
        assertEquals((double) InteractionRadius.BROADCAST_BLOCKS * InteractionRadius.BROADCAST_BLOCKS,
            InteractionRadius.BROADCAST_DISTANCE_SQ, 0.0D);
    }

    @Test
    public void consumersReadSharedConstantsInsteadOfLiterals() throws IOException {
        assertUses("block/SpeakerBlock.java",
            new String[] {"InteractionRadius.INTERACT_DISTANCE_SQ", "InteractionRadius.INTERACT_BLOCKS"},
            new String[] {"> 64.0D"});
        assertUses("net/PacketSpeakerAction.java",
            new String[] {"InteractionRadius.INTERACT_DISTANCE_SQ", "InteractionRadius.DATA_DISTANCE_SQ"},
            new String[] {"64.0D", "48.0D * 48.0D"});
        assertUses("net/PacketSyncRequest.java",
            new String[] {"InteractionRadius.DATA_DISTANCE_SQ"},
            new String[] {"48.0D * 48.0D"});
        assertUses("net/ModNetwork.java",
            new String[] {"InteractionRadius.BROADCAST_DISTANCE_SQ"},
            new String[] {"64.0D * 64.0D"});
        assertUses("client/SpeakerPlayback.java",
            new String[] {"= InteractionRadius.DATA_BLOCKS"},
            new String[] {"SCAN_RADIUS = 48.0D"});
        assertUses("client/CommandExplainstone.java",
            new String[] {"TARGET_RANGE = InteractionRadius.INTERACT_BLOCKS"},
            new String[] {"TARGET_RANGE = 8.0D"});
    }

    private static void assertUses(String relative, String[] expected, String[] forbidden)
        throws IOException {
        File file = new File(SRC, "com/ginka/explainstone/" + relative);
        assertTrue("找不到源码：" + file.getAbsolutePath(), file.isFile());
        String source = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        for (String token : expected) {
            assertTrue(relative + " 应改读共享常量，缺少：" + token, source.contains(token));
        }
        for (String token : forbidden) {
            assertFalse(relative + " 还留着旧魔数：" + token, source.contains(token));
        }
    }
}
