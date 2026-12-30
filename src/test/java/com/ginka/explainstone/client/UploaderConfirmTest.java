package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Deque;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * 确认框与任务的绑定关系（见 {@code PLAN.md} 附录 G.3 的"确认框绑定 Job"）：
 * <ul>
 *   <li>框还没上屏之前<b>不计时</b>：玩家开着背包 / 聊天时不能把 60 秒算进回答时间；</li>
 *   <li>超时只摘掉队头，下一首在它自己上屏之前同样不计时；</li>
 *   <li>回答必须带上弹框时那条任务的号：超时 / 被摘之后迟到的回答<b>不能</b>落到下一首头上
 *       （旧实现按"队头现在是谁"套，晚点一下就作用到了下一首）。</li>
 * </ul>
 *
 * <p>超时判定本身在 {@link Uploader#takeTimedOutConfirm()}：摘队头与报文案分开，
 * 所以判据可以脱离界面文案单测。
 */
public class UploaderConfirmTest {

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
        field("tick").setLong(state(), 0L);
        field("sessionBytes").setLong(state(), 0L);
        field("sessionTracks").setInt(state(), 0);
    }

    @SuppressWarnings("unchecked")
    private static Deque<Object> queue() throws Exception {
        return (Deque<Object>) field("queue").get(state());
    }

    @SuppressWarnings("unchecked")
    private static Deque<Object> confirmQueue() throws Exception {
        return (Deque<Object>) field("confirmQueue").get(state());
    }

    private static int confirmTicks() throws Exception {
        return field("CONFIRM_TICKS").getInt(state());
    }

    private static void setTick(long value) throws Exception {
        field("tick").setLong(state(), value);
    }

    private static Class<?> jobType() throws Exception {
        return Class.forName("com.ginka.explainstone.client.Uploader$Job");
    }

    /** 造一个"正等着玩家回答"的任务（quiet=true：结果只写 UploadNotice，不碰聊天栏）。 */
    private static Object newWaitingJob(String name) throws Exception {
        Class<?> type = jobType();
        Constructor<?> ctor = type.getDeclaredConstructor(
            File.class, String.class, long.class, boolean.class, boolean.class);
        ctor.setAccessible(true);
        Object job = ctor.newInstance(new File(name), name, 1L, true, false);
        Field phase = type.getDeclaredField("phase");
        phase.setAccessible(true);
        phase.setInt(job, UploadPhases.WAIT_CONFIRM);
        return job;
    }

    private static int tokenOf(Object job) throws Exception {
        Field token = jobType().getDeclaredField("token");
        token.setAccessible(true);
        return token.getInt(job);
    }

    private static boolean shownOf(Object job) throws Exception {
        Field shown = jobType().getDeclaredField("confirmShown");
        shown.setAccessible(true);
        return shown.getBoolean(job);
    }

    private static boolean confirmedOf(Object job) throws Exception {
        Field confirmed = jobType().getDeclaredField("confirmed");
        confirmed.setAccessible(true);
        return confirmed.getBoolean(job);
    }

    private static int phaseOf(Object job) throws Exception {
        Field phase = jobType().getDeclaredField("phase");
        phase.setAccessible(true);
        return phase.getInt(job);
    }

    @Test
    public void dialogNotShownYetNeverTimesOut() throws Exception {
        Object a = newWaitingJob("a.ogg");
        confirmQueue().addLast(a);
        // 玩家开着背包 / 聊天：框一直没弹出来，等再久也不能算成"已回答超时"
        setTick(confirmTicks() * 100L);
        assertNull("没上过屏的任务不该被超时摘掉", Uploader.takeTimedOutConfirm());
        assertSame(a, confirmQueue().peekFirst());
        assertFalse(shownOf(a));
    }

    @Test
    public void timeoutCountsOnlyFromTheMomentTheDialogWasShown() throws Exception {
        Object a = newWaitingJob("a.ogg");
        confirmQueue().addLast(a);
        // 先空等很久（不计时），再上屏
        setTick(500L);
        Uploader.markConfirmShown();
        assertTrue(shownOf(a));
        int limit = confirmTicks();

        setTick(500L + limit);
        assertNull("刚到时限不该摘", Uploader.takeTimedOutConfirm());
        setTick(500L + limit + 1L);
        Object timedOut = Uploader.takeTimedOutConfirm();
        assertSame("超过时限才摘掉", a, timedOut);
        assertNull("摘掉后待答队列为空", confirmQueue().peekFirst());
        assertFalse("被摘掉的任务不再挂上屏标记", shownOf(a));
    }

    @Test
    public void lateAnswerAfterTimeoutDoesNotLandOnTheNextJob() throws Exception {
        Object a = newWaitingJob("a.ogg");
        Object b = newWaitingJob("b.ogg");
        confirmQueue().addLast(a);
        confirmQueue().addLast(b);
        int tokenA = tokenOf(a);
        int limit = confirmTicks();

        Uploader.markConfirmShown();
        setTick(limit + 1L);
        assertSame(a, Uploader.takeTimedOutConfirm());
        assertSame("A 超时后队头应换成 B", b, confirmQueue().peekFirst());
        assertFalse("B 还没弹过框", shownOf(b));

        // 玩家在旧框上点了"是"才到达：这条回答属于已经作废的 A，绝不能把 B 标成已确认
        Uploader.answerConfirm(tokenA, true);
        assertSame("迟到的回答不该动队列", b, confirmQueue().peekFirst());
        assertFalse("迟到的回答不该把下一首标成已确认", confirmedOf(b));

        // B 在它自己上屏之前也不计时
        setTick(limit * 50L);
        assertNull("B 没上屏前不该超时", Uploader.takeTimedOutConfirm());
        assertSame(b, confirmQueue().peekFirst());

        // 上屏后从头开始计时
        Uploader.markConfirmShown();
        long shownAt = limit * 50L;
        setTick(shownAt + limit + 1L);
        assertSame("B 自己上屏满 60 秒后才超时", b, Uploader.takeTimedOutConfirm());
    }

    @Test
    public void wrongTokenIsIgnoredAndMatchingTokenAnswersTheHead() throws Exception {
        Object a = newWaitingJob("a.ogg");
        Object b = newWaitingJob("b.ogg");
        // 两首都在队里（活的）：回答会真的落到任务上
        queue().addLast(a);
        queue().addLast(b);
        confirmQueue().addLast(a);
        confirmQueue().addLast(b);
        Uploader.markConfirmShown();
        int tokenA = tokenOf(a);

        setTick(10L);
        Uploader.answerConfirm(tokenA + 1, true);
        assertEquals("任务号对不上的回答应被忽略", 2, confirmQueue().size());
        assertSame(a, confirmQueue().peekFirst());
        assertFalse(confirmedOf(a));

        setTick(100L);
        Uploader.answerConfirm(tokenA, true);
        assertEquals("对上了才把队头摘掉", 1, confirmQueue().size());
        assertSame("队头换成 B", b, confirmQueue().peekFirst());
        assertTrue("A 应被标成已确认", confirmedOf(a));
        assertEquals("A 进入等受理相位", UploadPhases.READY, phaseOf(a));
        assertFalse("B 要等它自己的框上屏之后才计时", shownOf(b));
        assertFalse("被回答掉的 A 上屏标记应清掉", shownOf(a));
        assertFalse("B 不该被连带标成已确认", confirmedOf(b));
    }
}
