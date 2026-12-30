package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import net.minecraft.util.math.BlockPos;

/**
 * {@code /es status} 的"等时长再补报"改成 tick 驱动的等待表之后：
 * 同一块同一首不重复排；等满上限自动作废；断线 / 换世界时清空（连同选中的目标）。
 *
 * <p>旧实现每次命令新起一条线程睡 6 秒轮询，既不感知断线 / 换服，连敲命令还会叠出一串线程。
 */
public class CommandExplainstoneDeferredTest {

    private static final BlockPos POS = new BlockPos(3, 64, 5);

    @Before
    @After
    public void clean() {
        CommandExplainstone.reset();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> pending() throws Exception {
        Object state = state();
        Field field = state.getClass().getDeclaredField("DEFERRED_DURATION");
        field.setAccessible(true);
        return (List<Object>) field.get(state);
    }

    private static Object state() throws Exception {
        Field field = CommandExplainstone.class.getDeclaredField("STATE");
        field.setAccessible(true);
        return field.get(null);
    }

    private static void schedule(CommandExplainstone command, BlockPos pos, String track)
        throws Exception {
        Method method = CommandExplainstone.class.getDeclaredMethod(
            "scheduleDeferredDuration", BlockPos.class, String.class);
        method.setAccessible(true);
        method.invoke(command, pos, track);
    }

    @Test
    public void duplicateWaitsAreCollapsedAndExpireAfterTheLimit() throws Exception {
        CommandExplainstone command = new CommandExplainstone(new File("."));
        for (int i = 0; i < 3; i++) {
            schedule(command, POS, "song.ogg");
        }
        assertEquals("同一块同一首只排一条等待", 1, pending().size());
        schedule(command, POS, "other.ogg");
        assertEquals("换了曲目是另一条等待", 2, pending().size());

        for (int i = 0; i < 119; i++) {
            command.tickDeferred();
        }
        assertEquals("没到上限不该清掉", 2, pending().size());
        command.tickDeferred();
        assertEquals("等满 120 tick（6 秒）自动作废", 0, pending().size());
    }

    @Test
    public void resetClearsPendingWaitsAndSelectedTarget() throws Exception {
        CommandExplainstone command = new CommandExplainstone(new File("."));
        schedule(command, POS, "song.ogg");
        Object state = state();
        Field target = state.getClass().getDeclaredField("target");
        target.setAccessible(true);
        target.set(state, POS);
        assertNotNull(target.get(state));

        CommandExplainstone.reset();
        assertTrue("断线 / 换世界应清掉等待表", pending().isEmpty());
        assertNull("断线 / 换世界应清掉选中的目标", target.get(state));
    }
}
