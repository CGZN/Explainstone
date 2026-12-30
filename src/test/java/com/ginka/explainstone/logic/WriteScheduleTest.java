package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link WriteSchedule}：写盘的"静默 1 秒 / 最迟 2 秒"。
 *
 * <p>这里守的是两件最容易写反的事：
 * <ul>
 *   <li>纯 debounce 会被"一直有变化"饿死（上限必须从**第一次**变脏算起，不能被 touch 推后）；</li>
 *   <li>"立即"必须真的立即（显式动作不该再叠一层静默）。</li>
 * </ul>
 */
public class WriteScheduleTest {

    private static final long DEBOUNCE = 1000L;
    private static final long MAX_WAIT = 2000L;

    /** 只变一次：静默 1 秒后写。 */
    @Test
    public void writesAfterQuietPeriod() {
        WriteSchedule schedule = new WriteSchedule(DEBOUNCE, MAX_WAIT);
        schedule.touch(5000L);
        assertEquals(6000L, schedule.deadline());
        assertEquals(1000L, schedule.remaining(5000L));
        assertEquals(1L, schedule.remaining(5999L));
        // 到点之后 remaining 归 0（而不是负数）
        assertEquals(0L, schedule.remaining(6500L));
    }

    /** 连续变化：上限压住，最迟 2 秒必须写（否则"一直在扫、一直不落盘"）。 */
    @Test
    public void continuousChangesStillWriteByMaxWait() {
        WriteSchedule schedule = new WriteSchedule(DEBOUNCE, MAX_WAIT);
        schedule.touch(0L);
        schedule.touch(800L);
        schedule.touch(1600L);
        // 静默到 2600，但上限是 0 + 2000 = 2000 → 取小
        assertEquals(2000L, schedule.deadline());
        assertTrue(schedule.isPending());
    }

    /** 上限只有在"确实一直变"时才生效；中间空一拍就回到静默。 */
    @Test
    public void quietPeriodBeatsMaxWaitWhenEarlier() {
        WriteSchedule schedule = new WriteSchedule(DEBOUNCE, MAX_WAIT);
        schedule.touch(0L);
        schedule.take();
        schedule.touch(10000L);
        // 新一轮：上限从 10000 算，静默 11000 更早
        assertEquals(11000L, schedule.deadline());
    }

    /** 显式动作：不等静默，下一拍就写。 */
    @Test
    public void urgentIsDueImmediately() {
        WriteSchedule schedule = new WriteSchedule(DEBOUNCE, MAX_WAIT);
        schedule.touch(1000L);
        schedule.touchNow(2000L);
        assertEquals(2000L, schedule.deadline());
        assertEquals(0L, schedule.remaining(2000L));
    }

    /** 取走之后回到"没事可做"：deadline 是 NONE，remaining 是 -1（与"现在就写"分开）。 */
    @Test
    public void takeClearsPending() {
        WriteSchedule schedule = new WriteSchedule(DEBOUNCE, MAX_WAIT);
        schedule.touch(100L);
        schedule.take();
        assertFalse(schedule.isPending());
        assertEquals(WriteSchedule.NONE, schedule.deadline());
        assertEquals(-1L, schedule.remaining(100L));
    }

    /** 写失败重排：5 秒后再到点，不再叠一层静默。 */
    @Test
    public void retrySchedulesFutureDeadline() {
        WriteSchedule schedule = new WriteSchedule(DEBOUNCE, MAX_WAIT);
        schedule.retry(1000L, 5000L);
        assertEquals(6000L, schedule.deadline());
        assertEquals(5000L, schedule.remaining(1000L));
        assertTrue(schedule.isPending());
    }

    /** 重试期间又有新内容：回到普通静默，而且上限从这一刻重新算。 */
    @Test
    public void newContentAfterRetryDebouncesAgain() {
        WriteSchedule schedule = new WriteSchedule(DEBOUNCE, MAX_WAIT);
        schedule.retry(1000L, 5000L);
        schedule.touch(2000L);
        assertEquals(3000L, schedule.deadline());
    }

    /** 重试等待期可区分：isRetrying=true 直到 touch / touchNow / take。 */
    @Test
    public void reportsRetryWaitUntilTouchedOrTaken() {
        WriteSchedule schedule = new WriteSchedule(DEBOUNCE, MAX_WAIT);
        assertFalse(schedule.isRetrying());
        schedule.retry(1000L, 5000L);
        assertTrue(schedule.isRetrying());
        schedule.touch(2000L);
        assertFalse(schedule.isRetrying());
        schedule.retry(3000L, 5000L);
        assertTrue(schedule.isRetrying());
        schedule.touchNow(4000L);
        assertFalse(schedule.isRetrying());
        schedule.retry(5000L, 5000L);
        schedule.take();
        assertFalse(schedule.isRetrying());
    }

    /** 参数写反要在构造时就炸：静默 0 等于"每次 touch 立刻写"，上限比静默还短则没有意义。 */
    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonPositiveDebounce() {
        new WriteSchedule(0L, MAX_WAIT);
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsMaxWaitBelowDebounce() {
        new WriteSchedule(2000L, 1000L);
    }
}
