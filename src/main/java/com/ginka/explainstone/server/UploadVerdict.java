package com.ginka.explainstone.server;

import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.media.TrackId;

/**
 * 上传入口（查询 / 分片 / 完成）的纯裁决：上限、配额、会话与所有权、状态校验。
 *
 * <p>不持锁、不做 IO、不读写 {@link UploadStore} 的静态状态：所有输入由调用方显式传入，
 * 返回判定结果。锁序、在飞计数与事件应用仍归 {@link UploadStore}。
 */
final class UploadVerdict {

    /** 全局曲库上限判定：over = 超限；usedAndPending = 已用 + 在途 + 本次；limit = 上限。 */
    static final class StoreVerdict {
        final boolean over;
        final long usedAndPending;
        final long limit;

        StoreVerdict(boolean over, long usedAndPending, long limit) {
            this.over = over;
            this.usedAndPending = usedAndPending;
            this.limit = limit;
        }
    }

    /** 每人配额判定：先后口与旧实现相同（先字节、后曲目数）。 */
    static final class QuotaVerdict {
        final boolean overBytes;
        final boolean overTracks;
        final long usedBytes;
        final int usedTracks;

        QuotaVerdict(boolean overBytes, boolean overTracks, long usedBytes, int usedTracks) {
            this.overBytes = overBytes;
            this.overTracks = overTracks;
            this.usedBytes = usedBytes;
            this.usedTracks = usedTracks;
        }
    }

    private UploadVerdict() {
    }

    /** 再收 addBytes 会不会把曲库顶过全局上限（判定本体仍只在 CatalogAdmission）。 */
    static boolean overStoreLimit(long storeUsed, long pendingInFlight, long addBytes, long limit) {
        return CatalogAdmission.overStoreLimit(storeUsed, pendingInFlight, addBytes, limit);
    }

    static boolean overSingleFileLimit(long totalBytes, long singleFileLimit) {
        return CatalogAdmission.overSingleFileLimit(totalBytes, singleFileLimit);
    }

    static boolean positiveBytes(long totalBytes) {
        return totalBytes > 0L;
    }

    /** 清洗后必须与原值完全相同：否则 ../x.ogg 会被"清洗成"另一个合法名字，等于绕过检查。 */
    static boolean validName(String name) {
        String safe = TrackNames.sanitize(name);
        return safe != null && safe.equals(name);
    }

    /** 会话是否可收片 / 收尾：存在、已 begin 成功、未作废。 */
    static boolean sessionUsable(boolean hasJob, boolean ready, boolean abandoned) {
        return hasJob && ready && !abandoned;
    }

    /** 分片 / 收尾声称的 id 是否就是当前会话那一份（null 一律不匹配）。 */
    static boolean sameTrack(TrackId claimed, TrackId expected) {
        return claimed != null && claimed.equals(expected);
    }

    /** 后台探测结果应用前：会话未作废、未取消。 */
    static boolean eventActive(boolean abandoned, boolean canceled) {
        return !abandoned && !canceled;
    }

    /** 会话空闲超时：距上次进展超过 timeoutTicks。 */
    static boolean sessionTimedOut(long nowTick, long lastTick, int timeoutTicks) {
        return nowTick - lastTick > timeoutTicks;
    }

    /**
     * 全局曲库上限判定。
     *
     * <p>{@code alreadyStored} / {@code catalogHad} 为真时（内容已在盘上或已在索引里）不占新空间，
     * 不拦；{@code storeLimit <= 0} 表示未设置上限。
     */
    static StoreVerdict checkStoreLimit(boolean alreadyStored, boolean catalogHad, long addBytes,
                                        long storeUsed, long pendingInFlight, long storeLimit) {
        if (alreadyStored || catalogHad || storeLimit <= 0L) {
            return new StoreVerdict(false, 0L, storeLimit);
        }
        boolean over = CatalogAdmission.overStoreLimit(storeUsed, pendingInFlight, addBytes,
            storeLimit);
        return new StoreVerdict(over, storeUsed + pendingInFlight + addBytes, storeLimit);
    }

    /** 再加一首：在已占用的 heldBytes / heldTracks 上把本次的 totalBytes / 1 首算进去。 */
    static QuotaVerdict checkQuota(long heldBytes, int heldTracks, long addBytes) {
        return checkHeldQuota(heldBytes + addBytes, heldTracks + 1);
    }

    /** 直接按"已占用"口径判（收尾登记前复核：在途已含当前这一份）。 */
    static QuotaVerdict checkHeldQuota(long heldBytes, int heldTracks) {
        CatalogAdmission.QuotaCheck quota = CatalogAdmission.uploadQuota(heldBytes, heldTracks);
        return new QuotaVerdict(quota.overBytes(), quota.overTracks(), quota.usedBytes,
            quota.usedTracks);
    }
}
