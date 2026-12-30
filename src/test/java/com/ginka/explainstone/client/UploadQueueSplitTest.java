package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.logic.UploadQuota;

/**
 * U63：客户端拆出的 UploadQueue / UploadConfirm 行为等价（配额准入、剪枝顺序、在飞判定、
 * 确认 token 流转）。不启动线程、不用 sleep；状态直接读写 {@code Uploader.STATE}。
 */
public class UploadQueueSplitTest {

    private static final long MB = 1024L * 1024L;

    @Before
    public void setUp() {
        clearState();
    }

    @After
    public void tearDown() {
        clearState();
    }

    private static void clearState() {
        Uploader.STATE.job = null;
        Uploader.STATE.queue.clear();
        Uploader.STATE.confirmQueue.clear();
        Uploader.STATE.READ_RESULTS.clear();
        Uploader.STATE.tick = 0L;
        Uploader.STATE.sessionBytes = 0L;
        Uploader.STATE.sessionTracks = 0;
    }

    private static Uploader.Job job(String name, long size) {
        return new Uploader.Job(new File(name), name, size, true, false);
    }

    @Test
    public void admitCountsCurrentAndQueueAndMatchesQuota() {
        Uploader.STATE.job = job("current.ogg", 190L * MB);
        assertEquals(UploadQuota.Verdict.BYTES, UploadQueue.admit(11L * MB));
        assertEquals(UploadQuota.Verdict.FITS, UploadQueue.admit(10L * MB));
        assertEquals(UploadQuota.admit(190L * MB, 1, 11L * MB),
            UploadQueue.admit(11L * MB));

        for (int i = 0; i < UploadQuota.PER_PLAYER_TRACKS - 2; i++) {
            Uploader.STATE.queue.addLast(job("q" + i + ".ogg", 1L));
        }
        assertEquals(UploadQuota.Verdict.FITS, UploadQueue.admit(1L));
        Uploader.STATE.queue.addLast(job("fiftieth.ogg", 1L));
        assertEquals(UploadQuota.Verdict.TRACKS, UploadQueue.admit(1L));
        assertEquals(UploadQuota.admit(190L * MB + (UploadQuota.PER_PLAYER_TRACKS - 1),
            UploadQuota.PER_PLAYER_TRACKS, 1L), UploadQueue.admit(1L));
    }

    @Test
    public void pruneKeepsOrderGreedilyAndSyncsConfirmQueue() {
        Uploader.STATE.tick = 42L;
        Uploader.Job a = job("a.ogg", 150L * MB);
        Uploader.Job b = job("b.ogg", 60L * MB);
        Uploader.Job c = job("c.ogg", 30L * MB);
        Uploader.Job d = job("d.ogg", 20L * MB);
        Uploader.STATE.queue.addLast(a);
        Uploader.STATE.queue.addLast(b);
        Uploader.STATE.queue.addLast(c);
        Uploader.STATE.queue.addLast(d);

        // B 是已上屏的确认队头，C 排在它后面；摘掉 B 后 C 应成为新队头并重新计时
        b.phase = UploadPhases.WAIT_CONFIRM;
        b.confirmShown = true;
        c.phase = UploadPhases.WAIT_CONFIRM;
        c.confirmShown = true;
        c.lastTick = 5L;
        Uploader.STATE.confirmQueue.addLast(b);
        Uploader.STATE.confirmQueue.addLast(c);

        int dropped = UploadQueue.pruneQueue();

        assertEquals("只该摘掉放不下的 B（60 MiB）", 1, dropped);
        assertEquals(3, Uploader.STATE.queue.size());
        assertSame("保留原顺序：A 第一", a, Uploader.STATE.queue.pollFirst());
        assertSame("跳过 B 后保留 C", c, Uploader.STATE.queue.pollFirst());
        assertSame("更小的 D 仍放得下（150+30+20=200）", d, Uploader.STATE.queue.pollFirst());
        assertFalse("被摘掉的 B 要从确认队列移除", Uploader.STATE.confirmQueue.contains(b));
        assertSame("确认队头换成 C", c, Uploader.STATE.confirmQueue.peekFirst());
        assertFalse("新队头还没上屏，confirmShown 必须清掉", c.confirmShown);
        assertEquals("新队头超时从换人这一刻重算", 42L, c.lastTick);
        assertFalse(b.confirmShown);
    }

    @Test
    public void inFlightBlockerAndIndexInQueue() {
        Uploader.Job current = job("cur.ogg", 10L);
        Uploader.Job first = job("first.ogg", 10L);
        Uploader.Job second = job("second.ogg", 10L);
        Uploader.STATE.job = current;
        Uploader.STATE.queue.addLast(first);
        Uploader.STATE.queue.addLast(second);

        assertTrue(UploadQueue.inFlight("cur.ogg"));
        assertTrue(UploadQueue.inFlight("first.ogg"));
        assertTrue(UploadQueue.inFlight("second.ogg"));
        assertFalse(UploadQueue.inFlight("other.ogg"));
        assertEquals(0, UploadQueue.indexInQueue("first.ogg"));
        assertEquals(1, UploadQueue.indexInQueue("second.ogg"));
        assertEquals(-1, UploadQueue.indexInQueue("other.ogg"));
        assertEquals("正在占通道的优先", "cur.ogg", UploadQueue.blocker());
        assertTrue(UploadQueue.isLive(current));
        assertTrue(UploadQueue.isLive(second));
        assertFalse(UploadQueue.isLive(job("ghost.ogg", 1L)));

        Uploader.STATE.job = null;
        assertEquals("没有通道任务时用队头", "first.ogg", UploadQueue.blocker());
        Uploader.STATE.queue.clear();
        assertEquals("?", UploadQueue.blocker());
        assertFalse(UploadQueue.isLive(current));

        Uploader.STATE.sessionBytes = 100L;
        Uploader.STATE.sessionTracks = 3;
        UploadQueue.noteServerUsage(-1L, 5);
        assertEquals("负数表示这项没给：字节保持原值", 100L, Uploader.STATE.sessionBytes);
        assertEquals(5, Uploader.STATE.sessionTracks);
        UploadQueue.noteServerUsage(250L, -1);
        assertEquals(250L, Uploader.STATE.sessionBytes);
        assertEquals(5, Uploader.STATE.sessionTracks);
    }

    @Test
    public void confirmTokenAndTimeoutFlow() {
        Uploader.Job a = job("a.ogg", 1L);
        Uploader.Job b = job("b.ogg", 1L);
        Uploader.Job c = job("c.ogg", 1L);
        Uploader.STATE.queue.addLast(a);
        Uploader.STATE.queue.addLast(b);
        Uploader.STATE.queue.addLast(c);
        Uploader.STATE.confirmQueue.addLast(a);
        Uploader.STATE.confirmQueue.addLast(b);
        Uploader.STATE.confirmQueue.addLast(c);

        Uploader.STATE.tick = 10L;
        Uploader.markConfirmShown();
        assertTrue(a.confirmShown);
        assertEquals(10L, a.lastTick);

        // 错 token 静默丢弃
        Uploader.answerConfirm(a.token + 1, true);
        assertEquals(3, Uploader.STATE.confirmQueue.size());
        assertSame(a, Uploader.STATE.confirmQueue.peekFirst());
        assertFalse(a.confirmed);

        // 对 token：摘掉 A，A 进 READY，队头换 B 并清掉上屏标记
        Uploader.answerConfirm(a.token, true);
        assertEquals(2, Uploader.STATE.confirmQueue.size());
        assertSame(b, Uploader.STATE.confirmQueue.peekFirst());
        assertTrue(a.confirmed);
        assertEquals(UploadPhases.READY, a.phase);
        assertFalse(a.confirmShown);
        assertFalse("B 要等它自己的框上屏才计时", b.confirmShown);

        // B 未上屏时永不计时
        Uploader.STATE.tick = 10L + Uploader.CONFIRM_TICKS * 100L;
        assertNull(Uploader.takeTimedOutConfirm());
        assertSame(b, Uploader.STATE.confirmQueue.peekFirst());

        // B 上屏后按 CONFIRM_TICKS 计时
        Uploader.markConfirmShown();
        long shownAt = Uploader.STATE.tick;
        Uploader.STATE.tick = shownAt + Uploader.CONFIRM_TICKS;
        assertNull("刚到时限不摘", Uploader.takeTimedOutConfirm());
        Uploader.STATE.tick = shownAt + Uploader.CONFIRM_TICKS + 1L;
        assertSame("超过时限才摘掉", b, Uploader.takeTimedOutConfirm());
        assertSame("确认队头换成 C", c, Uploader.STATE.confirmQueue.peekFirst());
        assertFalse(b.confirmShown);
        assertFalse("C 还没上屏", c.confirmShown);
        assertEquals(Uploader.STATE.tick, c.lastTick);

        // 迟到的回答（属于已超时的 B）不能落到 C 头上
        Uploader.answerConfirm(b.token, true);
        assertEquals(1, Uploader.STATE.confirmQueue.size());
        assertSame(c, Uploader.STATE.confirmQueue.peekFirst());
        assertFalse(c.confirmed);
    }
}
