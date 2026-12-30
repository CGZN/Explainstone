package com.ginka.explainstone.logic;

import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import com.ginka.explainstone.media.TrackId;

/**
 * 本地音频索引预哈希队列的纯逻辑（决策 DO 第 3 批）：按名字序排队、判该不该算、失败后冷却重排。
 *
 * <p><b>为什么单独一个纯逻辑类</b>：“发现即算”的判定条件与重排间隔（至少 1000ms）不依赖磁盘或线程，
 * 抽出来后可脱离 Minecraft 与后台线程直接验证，避免用 sleep 轮询去猜时序。
 *
 * <p>只预哈希 {@code .ogg}（名字大小写不敏感）且 {@code 0 < size <= TransferLimits.MAX_TRACK_BYTES}
 * 的文件；已有 sha1 的同一份身份直接复用，不再入队。哈希前后元数据不一致、读失败或文件消失时
 * 调用 {@link #defer} 留空待重算：这个名字至少到 {@code now + 1000ms} 才重新可排（名字相同就是
 * 同一份投放位，元数据变了也不提前绕过冷却）；已经出队的名字在 {@link #complete} 之前一直算
 * “在途”，重复 {@link #offer} 不会把它排第二份。
 *
 * <p>本类不做任何 IO，也不保证线程安全；调用方（{@code LocalMusicIndex}）用同一把锁保护即可。
 */
public final class LocalIndexHashQueue {

    /** 失败 / 不一致 / 消失后的最短重排间隔（毫秒）。 */
    public static final long RETRY_DELAY_MS = 1000L;

    private final TreeSet<String> pending = new TreeSet<String>();
    private final Set<String> inFlight = new TreeSet<String>();
    /** 名字 → 可再排的时刻（毫秒）。 */
    private final TreeMap<String, Long> deferred = new TreeMap<String, Long>();

    /** 该文件是否属于“发现即算”的预哈希对象。 */
    public static boolean shouldPrehash(String name, long sizeBytes) {
        return LocalAudioIndex.isValidName(name)
            && name.toLowerCase(Locale.ROOT).endsWith(".ogg")
            && sizeBytes > 0L
            && sizeBytes <= TransferLimits.MAX_TRACK_BYTES;
    }

    /**
     * 扫描 / 加载对账后登记一份文件：
     * <ul>
     *   <li>已有 sha1 或不合预哈希条件：清掉它的排队与冷却，返回 false；</li>
     *   <li>正在哈希（已 {@link #poll} 未 {@link #complete}）：不重复排队，返回 false；</li>
     *   <li>在冷却中且时间未到：返回 false；</li>
     *   <li>冷却到点：清掉旧冷却，入队（已排队则不重复），返回 true。</li>
     * </ul>
     */
    public boolean offer(String name, long sizeBytes, long modifiedMs, TrackId sha1, long nowMs) {
        if (name == null) {
            return false;
        }
        if (sha1 != null || !shouldPrehash(name, sizeBytes)) {
            // 已有哈希或不值得预哈希：还没开始的排队与冷却都作废；在途任务由它自己收尾
            pending.remove(name);
            deferred.remove(name);
            return false;
        }
        if (inFlight.contains(name)) {
            return false;
        }
        Long retryAt = deferred.get(name);
        if (retryAt != null) {
            if (nowMs < retryAt.longValue()) {
                return false;
            }
            deferred.remove(name);
        }
        if (pending.contains(name)) {
            return false;
        }
        pending.add(name);
        return true;
    }

    /** 把冷却到点的名字放回待办（按名字序由 TreeSet 自动维持）。 */
    public void releaseDue(long nowMs) {
        Iterator<Map.Entry<String, Long>> iterator = deferred.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Long> entry = iterator.next();
            if (entry.getValue().longValue() <= nowMs) {
                iterator.remove();
                if (!inFlight.contains(entry.getKey())) {
                    pending.add(entry.getKey());
                }
            }
        }
    }

    /** 取名序最小的待办并标为在途；没有可跑的返回 {@code null}。 */
    public String poll(long nowMs) {
        releaseDue(nowMs);
        if (pending.isEmpty()) {
            return null;
        }
        String name = pending.pollFirst();
        inFlight.add(name);
        return name;
    }

    /**
     * 本次哈希失败 / 元数据不一致 / 文件消失：摘掉在途标记，留空并把重排时间推到
     * {@code nowMs + RETRY_DELAY_MS}。
     */
    public boolean defer(String name, long nowMs) {
        if (name == null) {
            return false;
        }
        boolean tracked = inFlight.remove(name);
        tracked |= pending.remove(name);
        deferred.put(name, Long.valueOf(nowMs + RETRY_DELAY_MS));
        return tracked;
    }

    /** 哈希成功（或名字已无需再算）：清掉在途、排队与冷却。 */
    public boolean complete(String name) {
        if (name == null) {
            return false;
        }
        boolean removed = inFlight.remove(name);
        removed |= pending.remove(name);
        removed |= deferred.remove(name) != null;
        return removed;
    }

    /** 文件已从成功列目录的结果里消失：摘掉排队与冷却；在途任务会在收尾时被清理。 */
    public boolean remove(String name) {
        if (name == null) {
            return false;
        }
        boolean removed = pending.remove(name);
        removed |= deferred.remove(name) != null;
        return removed;
    }

    /** 仅测试 / 更换索引文件时清空整个队列。 */
    public void clear() {
        pending.clear();
        inFlight.clear();
        deferred.clear();
    }

    public boolean isPending(String name) {
        return name != null && pending.contains(name);
    }

    public boolean isInFlight(String name) {
        return name != null && inFlight.contains(name);
    }

    public boolean hasPending() {
        return !pending.isEmpty();
    }

    public int pendingCount() {
        return pending.size();
    }

    public int deferredCount() {
        return deferred.size();
    }

    /** 指定名字当前的冷却截止时刻；没有冷却返回 0。 */
    public long retryAtMs(String name) {
        if (name == null) {
            return 0L;
        }
        Long retryAt = deferred.get(name);
        return retryAt == null ? 0L : retryAt.longValue();
    }

    /** 最早一条冷却的截止时刻；没有冷却返回 {@link Long#MAX_VALUE}。 */
    public long nextDeferredAtMs() {
        long earliest = Long.MAX_VALUE;
        for (Long retryAt : deferred.values()) {
            long value = retryAt.longValue();
            if (value < earliest) {
                earliest = value;
            }
        }
        return earliest;
    }
}
