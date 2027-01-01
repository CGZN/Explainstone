package com.ginka.explainstone.server;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;

import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.OggDuration;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

/**
 * U50 批次 2：**时长 / 编码的后台探测状态机**（决策 DK，住在 {@code server/}）。
 *
 * <p>从 {@link CatalogStore} 拆出（§4.14.7）：{@code SERVER_DURATIONS} 缓存未命中时把页头时长
 * 解析排给后台、主线程回填并改正索引；旧索引缺 codec 字段时后台探测页头并在主线程改正编码记脏。
 *
 * <p>探测状态字段、时长缓存映射与 codec 探测默认实现自批次 6 起住在本类（包级可见）；
 * 类锁仍是 {@code CatalogStore.class}，但按决策 DN 只包内存小块：代次 / 索引修正在锁内，
 * 读盘结果交回与落盘提交在锁外；对外入口与 {@code CodecProbe} 注入口在 {@code CatalogStore}
 * 保留原签名，这里只做转发后的实现。
 *
 * <p>拆分只改结构不改行为：日志关键字与写盘时机不变。
 */
final class CatalogMediaProbe {

    private CatalogMediaProbe() {
    }

    /**
     * id → 服务端从 `store/&lt;id&gt;.ogg` 页头算出的时长（毫秒；0 = 读不出，时长保持未知 / 旧值）。
     *
     * <p>只为"一会话不重复读文件尾"：同一 id 的内容寻址实体不会变。{@link CatalogPersistence#reset()}
     * 时清空，换存档后重新读；键/值都在主线程读写（同步解析入口与 {@code applyRestoredEntities} 的
     * 移除 / 回填），后台任务不碰此表（决策 DN）；映射类型仍是并发映射。
     */
    static final Map<TrackId, Long> SERVER_DURATIONS =
        new ConcurrentHashMap<TrackId, Long>();

    /**
     * 页头时长解析的后台线程：单线程 daemon、低一档。
     *
     * <p>给 {@link #syncDurationFromFile} 的缓存未命中用（典型：重启后索引读回、进程内时长缓存是空的，
     * 第一次 `REPORT_DURATION` 才碰到某个 id）。解析要读 8 KB 头 + 最多 256 KB 尾，不能放在 tick 线程。
     */
    static final ExecutorService PROBE_EXECUTOR = Threads.singleLow("explainstone-probe");

    /** 已排队 / 正在后台解析时长的 id（hex）；同一 id 不重复排。 */
    static final Set<String> DURATION_PENDING =
        Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /** 后台时长解析的结果（后台放、主线程取，见 {@link #applyDurationSyncs()}）。 */
    static final Queue<DurationDone> DURATION_DONE =
        new ConcurrentLinkedQueue<DurationDone>();


    /**
     * 旧索引缺 codec 字段的后台探测（B5）：读盘阶段只把条目按 Vorbis 兜底并记下 id，
     * 8KB 页头在后台线程读，结果由主线程 {@link #applyCodecProbes()} 改正编码并记脏回写。
     */
    static final Set<String> CODEC_PENDING =
        Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    static final Queue<CodecDone> CODEC_DONE = new ConcurrentLinkedQueue<CodecDone>();

    /** codec 探测的默认实现；注入口的类型与门面在 {@link CatalogStore}。 */
    private static final CatalogStore.CodecProbe REAL_CODEC_PROBE = new CatalogStore.CodecProbe() {
        @Override
        public Codec detect(File entity) {
            // 这里只是**查编码**（写进索引给客户端看），不是准入判定；准入统一经 CatalogAdmission
            return OggCodec.detect(entity);
        }
    };

    static volatile CatalogStore.CodecProbe codecProbe = REAL_CODEC_PROBE;

    static void setCodecProbeForTest(CatalogStore.CodecProbe probe) {
        codecProbe = probe == null ? REAL_CODEC_PROBE : probe;
    }
    static final class CodecDone {
        final int epoch;
        final TrackId id;
        final Codec codec;

        CodecDone(int epoch, TrackId id, Codec codec) {
            this.epoch = epoch;
            this.id = id;
            this.codec = codec;
        }
    }

    static final class DurationDone {
        final int epoch;
        final TrackId id;
        final long durationMs;

        DurationDone(int epoch, TrackId id, long durationMs) {
            this.epoch = epoch;
            this.id = id;
            this.durationMs = durationMs;
        }
    }

    /**
     * 从 `store/&lt;id&gt;.ogg` 同步权威时长到索引（{@code REPORT_DURATION} 到达时调用）。
     *
     * <p><b>不在 tick 线程读盘</b>：页头解析由登记 / 补拷贝在后台做好并存进
     * {@link CatalogStore#SERVER_DURATIONS}；本方法只查缓存。缓存未命中（典型是重启后第一次碰到某 id）时
     * 交给 {@link CatalogStore#PROBE_EXECUTOR} 解析并**立刻返回 false**，下一拍 {@link #applyDurationSyncs()}
     * 回填缓存并改正索引（时间轴由 {@code TimelineTicker} 随后对齐）。
     *
     * <p><b>客户端报上来的数值不再写进全局索引</b>：48 格内任何玩家都能伪造这个数；若按
     * "首个有效上报者胜出"落盘，一首曲目的时长就成了全服持久事实（所有引用它的方块一起中招），
     * 而服务端明明有文件却可能因为读不出页头（冷门编码 / 截断）把权交给客户端。现在：
     * <ul>
     *   <li>**能读出文件时长就以文件为准**：{@code store/&lt;id&gt;.ogg} 的 Ogg 页头/granule
     *       （{@link OggDuration}）是唯一权威值；索引里的旧值若与它不同（包括旧版本被客户端
     *       首报写坏的），直接改正——向上向下都改；</li>
     *   <li>**读不出文件时长就不落盘**：返回 false，什么都不写。调用方
     *       （{@code PacketSpeakerAction} 的 {@code REPORT_DURATION} 分支）只把客户端报值
     *       交给**当前方块自己的时间轴**兜底（{@code SpeakerTileEntity.reportDuration}，
     *       同一方块只认第一个有效值、值域夹进 1 秒–30 分钟），不跨方块、不持久进索引；</li>
     *   <li>**列表外的名字**：没有 id，也没有可持久化的位置，直接返回 false。</li>
     * </ul>
     *
     * @param name 曲目名（方块 NBT 里存的那个名字）
     * @return 条目存在且服务端解析出了权威时长（并已校正索引）时为 true
     */
    static boolean syncDurationFromFile(String name) {
        CatalogStore.bootstrap();
        if (name == null) {
            return false;
        }
        TrackId id;
        TrackEntry existing;
        long indexedDurationMs;
        synchronized (CatalogStore.class) {
            id = IndexLedger.CATALOG.resolveName(name);
            existing = id == null ? null : IndexLedger.CATALOG.entry(id);
            indexedDurationMs = existing == null ? 0L : existing.durationMs();
        }
        if (existing == null) {
            // 列表外的名字：不是错误，只是没有可持久化的位置（见方法注释）
            return false;
        }
        // **先查缓存，不在 tick 线程碰盘**：登记（扫描 / 上传 / 认领）与补拷贝都在后台解析过页头并把
        // 结果放进 SERVER_DURATIONS；只有重启后第一次碰到某个 id（或缓存被清除）时才会未命中——
        // 那一次交给后台 PROBE_EXECUTOR 解析，下一拍回填并改正索引（TimelineTicker 随后对齐方块）。
        Long cached = SERVER_DURATIONS.get(id);
        if (cached == null || cached.longValue() <= 0L) {
            // 缓存未命中，或上次解析得到 0（当时实体还没补回 / 残缺）：允许带去重再排一次；
            // 0 不是终局结论，不能让它把后续补拷贝写入的正时长永久挡住（AUD-S1-6）
            requestDurationParse(id, new File(CatalogStore.audioDir(), id.hex() + ".ogg"));
            return false;
        }
        long authoritative = cached.longValue();
        // 服务端能从文件页头算出时长：客户端报什么都不作数；若与索引里的旧值不同
        // （旧版本只增不减写坏的 / 客户端首报的估计值），以文件为准改正并落盘。
        if (indexedDurationMs != authoritative) {
            correctDuration(id, name, authoritative, true);
        }
        return true;
    }

    /**
     * 缓存未命中时把 `store/<id>.ogg` 的时长解析排给后台 {@link CatalogStore#PROBE_EXECUTOR}；
     * 结果由 {@link #applyDurationSyncs()} 在主线程回填缓存并改正索引。
     *
     * <p>不要求调用方持锁（决策 DN）：代次与 pending 在类锁内小块登记，调度在锁外。
     * 同一 id 在途时不重复排。
     */
    private static void requestDurationParse(final TrackId id, final File entity) {
        final String key = id.hex();
        final int epoch;
        synchronized (CatalogStore.class) {
            epoch = ServerSessionEpoch.current();
            if (!DURATION_PENDING.add(key)) {
                return;
            }
        }
        try {
            CatalogStore.dispatch(PROBE_EXECUTOR, new Runnable() {
                @Override
                public void run() {
                    long ms = 0L;
                    try {
                        ms = OggDuration.durationMsOf(entity);
                    } catch (Throwable t) {
                        // 任务异常必须自己吞掉：漏一条结果，这个 id 会永远留在 pending 里
                        Log.warn("duration probe failed id=" + id.shortHex(), t);
                    }
                    DURATION_DONE.add(new DurationDone(epoch, id, ms));
                }
            });
        } catch (RuntimeException e) {
            DURATION_PENDING.remove(key);
            Log.warn("duration probe schedule failed id=" + id.shortHex(), e);
        }
    }

    /**
     * 主线程每 tick 取回后台时长解析结果（{@link CatalogTicker} 调）：
     * 回填 {@link CatalogStore#SERVER_DURATIONS}，索引条目还在且时长不同就按文件权威值改正并落盘。
     */
    static void applyDurationSyncs() {
        DurationDone done;
        while ((done = DURATION_DONE.poll()) != null) {
            TrackId fixId = null;
            String fixName = null;
            long fixMs = 0L;
            synchronized (CatalogStore.class) {
                if (!ServerSessionEpoch.isCurrent(done.epoch)) {
                    // 换世界前的任务：结果属于旧世界，丢弃（reset 已清 pending）
                    continue;
                }
                DURATION_PENDING.remove(done.id.hex());
                Long previousMs = SERVER_DURATIONS.get(done.id);
                if (done.durationMs > 0L || previousMs == null || previousMs.longValue() <= 0L) {
                    // 迟到的 0 结果不得覆盖已经写入的正时长（例如补拷贝先解析成功）
                    SERVER_DURATIONS.put(done.id, Long.valueOf(done.durationMs));
                }
                if (done.durationMs > 0L) {
                    TrackEntry existing = IndexLedger.CATALOG.entry(done.id);
                    if (existing != null && existing.durationMs() != done.durationMs) {
                        fixId = done.id;
                        fixName = existing.name();
                        fixMs = done.durationMs;
                    }
                }
            }
            if (fixId != null) {
                correctDuration(fixId, fixName, fixMs, true);
            }
        }
    }

    /**
     * 把索引里某条曲目的时长改成服务端从文件页头算出的值（可能是向下修正旧版本被写坏的值）。
     * 只有解析出有效时长、且与索引现值不同时才落盘。
     */
    static void correctDuration(TrackId id, String name, long authoritativeMs, boolean immediate) {
        if (id == null || authoritativeMs <= 0L) {
            return;
        }
        long old;
        long version;
        synchronized (CatalogStore.class) {
            TrackEntry existing = IndexLedger.CATALOG.entry(id);
            if (existing == null || existing.durationMs() == authoritativeMs) {
                return;
            }
            old = existing.durationMs();
            IndexLedger.CATALOG.updateDuration(id, authoritativeMs);
            IndexLedger.bump();
            CatalogPersistence.dirty = true;
            IndexLedger.mark(id);
            version = IndexLedger.version();
        }
        // 落盘在锁外提交（决策 DN）：类锁内只做内存修正
        if (immediate) {
            CatalogStore.saveIndexNow();
        } else {
            CatalogStore.saveIndexDeferred();
        }
        Log.info("catalog duration name=" + name + " id=" + id.shortHex()
            + " ms=" + authoritativeMs + " source=ogg-page"
            + (old > 0L ? " (revised from " + old + "ms)" : "")
            + " version=" + version);
    }

    /**
     * 旧索引缺 codec 字段的条目：读盘阶段先按 Vorbis 兜底，这里把 8KB 页头探测排给后台
     * `explainstone-probe`，结果由主线程 {@link #applyCodecProbes()} 改正编码并记脏回写。
     *
     * <p>不要求调用方持锁（决策 DN）：代次与 pending 在类锁内小块登记，调度在锁外。
     * 同一 id 在途时不重复排。
     */
    static void scheduleCodecProbes(List<TrackId> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        final CatalogStore.CodecProbe probe = codecProbe;
        for (final TrackId id : ids) {
            if (id == null) {
                continue;
            }
            final String key = id.hex();
            final int epoch;
            synchronized (CatalogStore.class) {
                epoch = ServerSessionEpoch.current();
                if (!CODEC_PENDING.add(key)) {
                    continue;
                }
            }
            final File entity = new File(CatalogStore.audioDir(), key + ".ogg");
            try {
                CatalogStore.dispatch(PROBE_EXECUTOR, new Runnable() {
                    @Override
                    public void run() {
                        Codec detected = Codec.UNKNOWN;
                        try {
                            detected = probe.detect(entity);
                        } catch (Throwable t) {
                            Log.warn("codec probe failed id=" + id.shortHex(), t);
                        }
                        CODEC_DONE.add(new CodecDone(epoch, id,
                            detected == null ? Codec.UNKNOWN : detected));
                    }
                });
            } catch (RuntimeException e) {
                CODEC_PENDING.remove(key);
                Log.warn("codec probe schedule failed id=" + id.shortHex(), e);
            }
        }
    }

    /**
     * 主线程每 tick 取回后台 codec 探测结果（{@link CatalogTicker} 调）：条目还在且编码不同就
     * 改正编码并记脏回写；探测结果 {@link Codec#UNKNOWN} 时保持 Vorbis 兜底不动。
     */
    static void applyCodecProbes() {
        CodecDone done;
        while ((done = CODEC_DONE.poll()) != null) {
            boolean backfilled = false;
            synchronized (CatalogStore.class) {
                if (!ServerSessionEpoch.isCurrent(done.epoch)) {
                    continue;
                }
                CODEC_PENDING.remove(done.id.hex());
                if (done.codec != null && done.codec != Codec.UNKNOWN) {
                    TrackEntry existing = IndexLedger.CATALOG.entry(done.id);
                    if (existing != null && existing.codec() != done.codec) {
                        IndexLedger.CATALOG.updateCodec(done.id, done.codec);
                        IndexLedger.bump();
                        CatalogPersistence.dirty = true;
                        IndexLedger.mark(done.id);
                        backfilled = true;
                    }
                }
            }
            if (backfilled) {
                // 落盘在锁外提交（决策 DN）
                CatalogStore.saveIndexDeferred();
                Log.info("catalog codec backfilled id=" + done.id.shortHex()
                    + " codec=" + done.codec.name());
            }
        }
    }

    /** 重置 codec 探测状态机：代次由会话重置入口统一推进，这里清 pending 与结果队列。 */
    static void resetCodecProbeState() {
        synchronized (CatalogStore.class) {
            CODEC_PENDING.clear();
            CODEC_DONE.clear();
        }
    }

    /** 重置时长探测状态机：代次由会话重置入口统一推进，这里清 pending 与结果队列。 */
    static void resetDurationProbeState() {
        synchronized (CatalogStore.class) {
            DURATION_PENDING.clear();
            DURATION_DONE.clear();
        }
    }
}
