package com.ginka.explainstone.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 曲库全局上限的算术：{@code storeLimitBytes} 判定必须把**在途上传**算进去
 * （只算已登记字节时，N 人并发上传可超卖约 (N−1)×32 MiB）。
 */
public class UploadStoreLimitTest {

    @Test
    public void unlimitedNeverRejects() {
        assertFalse(UploadStore.overStoreLimit(Long.MAX_VALUE / 4, 0L, 1L, 0L));
        assertFalse(UploadStore.overStoreLimit(1L, 1L, 1L, -1L));
    }

    @Test
    public void inFlightUploadsCountTowardTheLimit() {
        // 索引里只有 700、在途 250、本次 30，上限 1000 → 980 未超
        assertFalse(UploadStore.overStoreLimit(700L, 250L, 30L, 1000L));
        // 在途 300 时同样的 700+300+30 = 1030 已超；只看已登记会误判为可收
        assertTrue(UploadStore.overStoreLimit(700L, 300L, 30L, 1000L));
    }

    @Test
    public void boundaryIsInclusiveAtTheLimit() {
        assertFalse("恰好等于上限可以收", UploadStore.overStoreLimit(600L, 300L, 100L, 1000L));
        assertTrue("多 1 字节就超", UploadStore.overStoreLimit(600L, 300L, 101L, 1000L));
    }
}
