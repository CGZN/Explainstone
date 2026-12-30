package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Deque;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.logic.UploadQuota;

/**
 * 客户端上传队列的配额口径：
 * <ul>
 *   <li>{@link UploadQuota#keepable} 的文档写"held 含正在传的那一首"，{@code Uploader} 的
 *       {@code admit} / {@code pruneQueue} 必须真的把占通道的 {@code job} 算进去；</li>
 *   <li>{@code pruneQueue} 摘掉的任务若正在等确认，要同步从 {@code confirmQueue} 移除，
 *       否则确认框会对着已经不在队里的任务弹出来。</li>
 * </ul>
 */
public class UploaderQueueTest {

    private static final long MB = 1024L * 1024L;

    @Before
    public void setUp() throws Exception {
        clearState();
    }

    @After
    public void tearDown() throws Exception {
        clearState();
    }

    private static Field field(String name) throws Exception {
        try {
            Field field = Uploader.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (java.lang.NoSuchFieldException e) {
            Field field = state().getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field;
        }
    }

    private static Object state() throws Exception {
        Field field = Uploader.class.getDeclaredField("STATE");
        field.setAccessible(true);
        return field.get(null);
    }

    @SuppressWarnings("unchecked")
    private static void clearState() throws Exception {
        field("job").set(state(), null);
        ((Deque<Object>) field("queue").get(state())).clear();
        ((Deque<Object>) field("confirmQueue").get(state())).clear();
        field("sessionBytes").setLong(state(), 0L);
        field("sessionTracks").setInt(state(), 0);
    }

    private static Object newJob(String name, long size) throws Exception {
        Class<?> jobType = Class.forName("com.ginka.explainstone.client.Uploader$Job");
        Constructor<?> ctor = jobType.getDeclaredConstructor(
            File.class, String.class, long.class, boolean.class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(new File(name), name, size, false, false);
    }

    @SuppressWarnings("unchecked")
    private static Deque<Object> queue() throws Exception {
        return (Deque<Object>) field("queue").get(state());
    }

    @SuppressWarnings("unchecked")
    private static Deque<Object> confirmQueue() throws Exception {
        return (Deque<Object>) field("confirmQueue").get(state());
    }

    private static UploadQuota.Verdict admit(long size) throws Exception {
        Method method = Uploader.class.getDeclaredMethod("admit", long.class);
        method.setAccessible(true);
        return (UploadQuota.Verdict) method.invoke(null, size);
    }

    private static int pruneQueue() throws Exception {
        Method method = Uploader.class.getDeclaredMethod("pruneQueue");
        method.setAccessible(true);
        return ((Integer) method.invoke(null)).intValue();
    }

    @Test
    public void admitCountsTheJobCurrentlyOnTheWire() throws Exception {
        // 正在传的那一首已经占了通道，配额的"已占用"必须把它算进去
        field("job").set(state(), newJob("current.ogg", 190L * MB));
        assertEquals("190 MiB + 11 MiB 已超 200 MiB，应判字节超限",
            UploadQuota.Verdict.BYTES, admit(11L * MB));
        assertEquals("190 MiB + 10 MiB 仍在 200 MiB 内",
            UploadQuota.Verdict.FITS, admit(10L * MB));
    }

    @Test
    public void admitCountsJobTracksForTheTrackLimit() throws Exception {
        Deque<Object> queue = queue();
        // 当前 1 首 + 队里 48 首 = 49，再排一首就到 50（恰好满额）
        field("job").set(state(), newJob("current.ogg", 1L));
        for (int i = 0; i < UploadQuota.PER_PLAYER_TRACKS - 2; i++) {
            queue.addLast(newJob("q" + i + ".ogg", 1L));
        }
        assertEquals(UploadQuota.PER_PLAYER_TRACKS - 2, queue.size());
        assertEquals("49 首在占位，第 50 首应放行",
            UploadQuota.Verdict.FITS, admit(1L));
        queue.addLast(newJob("fiftieth.ogg", 1L));
        assertEquals("占满 50 首后第 51 首应判曲目数超限",
            UploadQuota.Verdict.TRACKS, admit(1L));
    }

    @Test
    public void pruneDropsJobsThatOverflowWithCurrentAndClearsConfirmQueue() throws Exception {
        // 当前 120 MiB + 队里 A 90 MiB（合计 210 超）→ 应摘掉 A、保留 B 70 MiB（合计 190）
        field("job").set(state(), newJob("current.ogg", 120L * MB));
        Object a = newJob("a.ogg", 90L * MB);
        Object b = newJob("b.ogg", 70L * MB);
        queue().addLast(a);
        queue().addLast(b);
        // A 正等着玩家回答"删过的这首还传吗"，B 也排进了确认队列
        Field phase = a.getClass().getDeclaredField("phase");
        phase.setAccessible(true);
        phase.setInt(a, UploadPhases.WAIT_CONFIRM);
        confirmQueue().addLast(a);
        confirmQueue().addLast(b);

        int dropped = pruneQueue();
        assertEquals("只该摘掉 A 一首", 1, dropped);
        assertEquals("队里应只剩 B", 1, queue().size());
        assertTrue("留下的应是 B", queue().peekFirst() == b);
        assertEquals("被摘掉的 A 必须从确认队列移除，否则确认框会对着已不存在的任务弹",
            1, confirmQueue().size());
        assertTrue("确认队列里留下的应是 B", confirmQueue().peekFirst() == b);
    }
}
