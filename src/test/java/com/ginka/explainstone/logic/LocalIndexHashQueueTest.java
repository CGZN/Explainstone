package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.junit.Test;

import com.ginka.explainstone.media.TrackId;

/**
 * {@link LocalIndexHashQueue} 的纯逻辑单测（决策 DO 第 3 批 / U47-C3 的判定与重排）：
 * 不碰磁盘、不启线程、不用 sleep。
 */
public class LocalIndexHashQueueTest {

    private static TrackId sha(String seed) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            return TrackId.fromDigest(digest.digest(seed.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void shouldPrehashOnlyPositiveSizedOggWithinLimit() {
        assertTrue(LocalIndexHashQueue.shouldPrehash("a.ogg", 1L));
        assertTrue("扩展名大小写不敏感", LocalIndexHashQueue.shouldPrehash("A.OGG", 100L));
        assertTrue("上限本身可预哈希", LocalIndexHashQueue.shouldPrehash("max.ogg",
            TransferLimits.MAX_TRACK_BYTES));
        assertFalse("非 ogg 不预哈希", LocalIndexHashQueue.shouldPrehash("a.mp3", 100L));
        assertFalse("0 字节不预哈希", LocalIndexHashQueue.shouldPrehash("a.ogg", 0L));
        assertFalse(LocalIndexHashQueue.shouldPrehash("a.ogg", -1L));
        assertFalse("超过单文件上限不预哈希", LocalIndexHashQueue.shouldPrehash("a.ogg",
            TransferLimits.MAX_TRACK_BYTES + 1L));
        assertFalse("非法名字不预哈希", LocalIndexHashQueue.shouldPrehash("../a.ogg", 10L));
        assertFalse(LocalIndexHashQueue.shouldPrehash(null, 10L));
    }

    @Test
    public void queuePollsInNameOrderAndDoesNotDuplicateInFlight() {
        LocalIndexHashQueue queue = new LocalIndexHashQueue();
        long now = 1000L;
        assertTrue(queue.offer("b.ogg", 10L, 100L, null, now));
        assertTrue(queue.offer("a.ogg", 10L, 100L, null, now));
        assertTrue(queue.offer("B.OGG", 10L, 100L, null, now));
        assertFalse("已排队不重复", queue.offer("a.ogg", 10L, 100L, null, now));
        assertTrue(queue.offer("c.ogg", 10L, 100L, null, now));

        assertEquals("按名字自然序：B.OGG < a.ogg < b.ogg < c.ogg",
            "B.OGG", queue.poll(now));
        assertTrue(queue.isInFlight("B.OGG"));
        assertEquals("a.ogg", queue.poll(now));
        assertTrue(queue.isInFlight("a.ogg"));
        assertFalse("在途期间重复 offer 不再排第二份",
            queue.offer("B.OGG", 10L, 100L, null, now));
        assertEquals("b.ogg", queue.poll(now));
        assertEquals("c.ogg", queue.poll(now));
        assertNull(queue.poll(now));
    }

    @Test
    public void shaAlreadyKnownOrIneligibleIsNotQueuedAndClearsPending() {
        LocalIndexHashQueue queue = new LocalIndexHashQueue();
        assertTrue(queue.offer("a.ogg", 10L, 100L, null, 1000L));
        assertTrue(queue.isPending("a.ogg"));
        assertFalse("已有 sha1 不排队", queue.offer("a.ogg", 10L, 100L, sha("done"), 1000L));
        assertFalse("已有 sha1 清掉尚未开始的排队", queue.isPending("a.ogg"));

        assertFalse(queue.offer("zero.ogg", 0L, 100L, null, 1000L));
        assertFalse(queue.offer("song.mp3", 10L, 100L, null, 1000L));
        assertFalse(queue.isPending("zero.ogg"));
        assertFalse(queue.isPending("song.mp3"));
    }

    @Test
    public void deferredHashRequiresAtLeastOneThousandMilliseconds() {
        LocalIndexHashQueue queue = new LocalIndexHashQueue();
        assertTrue(queue.offer("a.ogg", 10L, 100L, null, 1000L));
        assertEquals("a.ogg", queue.poll(1000L));
        assertTrue(queue.defer("a.ogg", 1000L));
        assertEquals(1000L + LocalIndexHashQueue.RETRY_DELAY_MS, queue.retryAtMs("a.ogg"));
        assertFalse(queue.isInFlight("a.ogg"));
        assertFalse(queue.isPending("a.ogg"));

        assertFalse("冷却未到，扫描再次 offer 也不排",
            queue.offer("a.ogg", 10L, 100L, null, 1999L));
        queue.releaseDue(1999L);
        assertFalse(queue.hasPending());
        assertNull(queue.poll(1999L));

        assertTrue("满 1000ms 后可重新排队",
            queue.offer("a.ogg", 10L, 100L, null, 2000L));
        assertEquals("a.ogg", queue.poll(2000L));
    }

    @Test
    public void failedNameDoesNotBlockOtherNamesAndRequeuesInOrder() {
        LocalIndexHashQueue queue = new LocalIndexHashQueue();
        assertTrue(queue.offer("a.ogg", 10L, 100L, null, 1000L));
        assertTrue(queue.offer("b.ogg", 10L, 100L, null, 1000L));
        assertEquals("a.ogg", queue.poll(1000L));
        queue.defer("a.ogg", 1000L);

        assertEquals("a 冷却中时先算 b", "b.ogg", queue.poll(1000L));
        queue.complete("b.ogg");
        assertNull(queue.poll(1500L));

        queue.releaseDue(2000L);
        assertTrue(queue.isPending("a.ogg"));
        assertEquals("a.ogg", queue.poll(2000L));
    }

    @Test
    public void cooldownStaysPerNameEvenWhenMetadataChanges() {
        LocalIndexHashQueue queue = new LocalIndexHashQueue();
        assertTrue(queue.offer("a.ogg", 10L, 100L, null, 1000L));
        assertEquals("a.ogg", queue.poll(1000L));
        queue.defer("a.ogg", 1000L);
        assertFalse("同一三元组仍在冷却",
            queue.offer("a.ogg", 10L, 100L, null, 1100L));
        assertFalse("元数据变了也不能提前绕过 1000ms 冷却",
            queue.offer("a.ogg", 20L, 100L, null, 1100L));
        assertTrue("满 1000ms 后新元数据可重排",
            queue.offer("a.ogg", 20L, 100L, null, 2000L));
        assertEquals("a.ogg", queue.poll(2000L));
    }

    @Test
    public void completeRemoveAndClearDropAllTracking() {
        LocalIndexHashQueue queue = new LocalIndexHashQueue();
        assertTrue(queue.offer("a.ogg", 10L, 100L, null, 1000L));
        assertTrue(queue.offer("b.ogg", 10L, 100L, null, 1000L));
        assertTrue(queue.offer("c.ogg", 10L, 100L, null, 1000L));
        assertEquals("a.ogg", queue.poll(1000L));
        assertEquals("b.ogg", queue.poll(1000L));
        queue.defer("b.ogg", 1000L);

        assertTrue("成功清掉在途", queue.complete("a.ogg"));
        assertFalse(queue.isInFlight("a.ogg"));
        assertFalse(queue.complete("a.ogg"));

        assertTrue("目录成功列目录后剪枝清掉排队",
            queue.remove("c.ogg"));
        assertFalse(queue.isPending("c.ogg"));
        assertTrue("剪枝也清掉冷却", queue.remove("b.ogg"));
        assertFalse(queue.remove("missing.ogg"));

        queue.clear();
        assertFalse(queue.hasPending());
        assertEquals(0, queue.deferredCount());
        assertFalse(queue.isInFlight("c.ogg"));
    }

    @Test
    public void nextDeferredAtReturnsEarliestWakeTime() {
        LocalIndexHashQueue queue = new LocalIndexHashQueue();
        assertTrue(queue.offer("a.ogg", 10L, 100L, null, 1000L));
        assertTrue(queue.offer("b.ogg", 10L, 100L, null, 1000L));
        assertEquals("a.ogg", queue.poll(1000L));
        queue.defer("a.ogg", 1000L);
        assertEquals("b.ogg", queue.poll(1000L));
        queue.defer("b.ogg", 1500L);

        assertEquals(2000L, queue.nextDeferredAtMs());
        assertEquals("a.ogg", queue.poll(2001L));
        queue.complete("a.ogg");
        assertEquals(2500L, queue.nextDeferredAtMs());
        queue.complete("b.ogg");
        assertEquals(Long.MAX_VALUE, queue.nextDeferredAtMs());
    }
}
