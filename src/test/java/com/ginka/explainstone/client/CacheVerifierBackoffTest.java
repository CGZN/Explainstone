package com.ginka.explainstone.client;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.media.TrackId;

/**
 * {@link CacheVerifier} 的怀疑退避：坏缓存删不掉（被占用 / 权限）或读不了时，
 * 不能每 tick 重算整文件 sha1 + 刷一行 WARN；退避到点恢复复查，`/es reload` 也清得掉。
 */
public class CacheVerifierBackoffTest {

    private static TrackId id(int n) {
        return TrackId.of(String.format("%040x", Integer.valueOf(n)));
    }

    @Before
    @After
    public void clean() {
        CacheVerifier.reset();
    }

    @Test
    public void failureQuietsRepeatSuspectsUntilTheWindowEnds() {
        TrackId id = id(7);
        long now = 5000L;
        assertFalse("没失败过不该被静音", CacheVerifier.isQuiet(id, now));
        CacheVerifier.noteQuiet(id, now);
        assertTrue("刚失败时在退避期内", CacheVerifier.isQuiet(id, now));
        assertTrue(CacheVerifier.isQuiet(id, now + CacheVerifier.SUSPECT_BACKOFF_MS - 1));
        assertFalse("退避到点应恢复复查",
            CacheVerifier.isQuiet(id, now + CacheVerifier.SUSPECT_BACKOFF_MS));
        assertFalse("别的曲目不受影响", CacheVerifier.isQuiet(id(8), now));
    }

    @Test
    public void resetClearsTheBackoff() {
        TrackId id = id(9);
        CacheVerifier.noteQuiet(id, 1000L);
        assertTrue(CacheVerifier.isQuiet(id, 1001L));
        CacheVerifier.reset();
        assertFalse("`/es reload` 应允许立刻再查", CacheVerifier.isQuiet(id, 1001L));
    }
}
