package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 缓存文件是不是它自己（决策 AQ）：{@code cache/<sha1>.ogg} 里躺的必须是 sha1 对得上的那份内容。
 *
 * <p><b>为什么不在播放路径上校验</b>：引擎每 tick 都要拿一次文件，30MB 的曲子算一遍 sha1
 * 是几十到上百毫秒，等于每帧卡一次。所以平时不校验，只在已经在怀疑这份文件时做——
 * {@link #suspect}（解码失败、打开失败、{@code /es reload}）。
 *
 * <p><b>为什么要真的删文件</b>：坏文件留在原地，{@code TrackLibrary.hasCached()} 永远为真，
 * 于是"去要一份"的路永久短路——表现就是这一首在整台机器上永远没声，也永远不自愈。
 * 删掉 + {@link FileFetcher#refetch(String)} 是唯一的出口。
 *
 * <p><b>失败退避</b>：文件坏却删不掉（被占用 / 权限）或读不了时，每 tick 再来一遍就是
 * 每 tick 一次整文件 sha1 + 一行 WARN；所以记下这次失败的时刻，{@link #SUSPECT_BACKOFF_MS}
 * 之内对同一首不再重复校验 / 告警。`{@code /es reload}`（{@link #reset}）会清掉退避。
 *
 * <p>线程：算哈希在后台（自己一条 daemon 线程），删文件、重取、回主线程处理结果。
 */
@SideOnly(Side.CLIENT)
public final class CacheVerifier {

    /** 怀疑失败后的退避（毫秒）：这段时间里对同一首不再重复算整文件 sha1、不再重复告警。 */
    static final long SUSPECT_BACKOFF_MS = 30_000L;

    /** 缓存校验结果、在途集合与失败退避：换会话 / `/es reload` 时一起作废。 */
    private static final class State {
        /** 本会话里已确认对得上的 id：同一份文件不重复算。 */
        final Set<TrackId> verified = new HashSet<TrackId>();
        /** 正在算的 id：同一份文件同时只算一次。 */
        final Set<TrackId> running = new HashSet<TrackId>();
        /** 怀疑失败之后的安静期：id → 到期的单调毫秒（见 {@link CacheVerifier#isQuiet} / {@link CacheVerifier#noteQuiet}）。 */
        final Map<TrackId, Long> quietUntil = new HashMap<TrackId, Long>();
        /** 会话 / 重置代次：{@link CacheVerifier#reset()} 递增，旧代次的回填结果一律丢弃（G9-C3）。 */
        volatile int generation;
    }

    private static final State STATE = new State();

    private static final ExecutorService WORKER = Threads.single("explainstone-verify");

    private CacheVerifier() {
    }

    /**
     * 报告"这份文件可能坏了"。不是缓存里的文件、或者列表还没到（没有可比对的 id）时什么都不做。
     *
     * <p>重复调用无害：算过的、正在算的、以及刚失败过还在退避期内的都会直接返回。
     */
    public static void suspect(String track, File file) {
        check(track, file);
    }

    private static void check(String track, File file) {
        if (track == null || file == null) {
            return;
        }
        File cacheDir = TrackLibrary.cacheDir();
        File parent = file.getParentFile();
        if (cacheDir == null || parent == null || !parent.equals(cacheDir)) {
            // 投放口 music/ 里的文件是玩家自己的，没有"应该是哪份内容"的说法
            return;
        }
        final TrackId id = ClientCatalog.idOf(track);
        if (id == null) {
            // 列表还没到：这张文件名里虽有 sha1，但无法确认它对应哪个曲目名
            return;
        }
        if (!file.getName().equals(id.hex() + ".ogg")) {
            return;
        }
        if (STATE.verified.contains(id)) {
            return;
        }
        if (isQuiet(id, nowMs())) {
            // 刚失败过（删不掉 / 读不了）：退避期内不再重复整文件 sha1 与告警
            return;
        }
        if (!STATE.running.add(id)) {
            // 已经在算了：不重复排一次计算
            return;
        }
        Log.debug("怀疑缓存文件已损坏 id=" + id.shortHex() + " name=" + track);
        final File target = file;
        final String name = track;
        final int gen = STATE.generation;
        try {
            ClientThreads.execute(WORKER, new Runnable() {
                @Override
                public void run() {
                    if (gen != STATE.generation) {
                        // 换会话 / 重置前排下的校验：不必再读整文件，也不碰新会话的 STATE.running
                        return;
                    }
                    TrackId actual = null;
                    String error = null;
                    try {
                        actual = Hasher.sha1Of(target);
                    } catch (IOException e) {
                        error = e.getMessage();
                    } catch (RuntimeException e) {
                        error = String.valueOf(e);
                    }
                    final TrackId hash = actual;
                    final String failure = error;
                    ClientThreads.postToMain(new Runnable() {
                        @Override
                        public void run() {
                            finish(gen, name, target, id, hash, failure);
                        }
                    });
                }
            });
        } catch (RuntimeException e) {
            // 执行器关停 / 拒绝：不能让 STATE.running 永远占着，否则这一首以后再也不校验
            if (gen == STATE.generation) {
                STATE.running.remove(id);
            }
            Log.warn("缓存校验任务提交失败 id=" + id.shortHex(), e);
        }
    }

    /**
     * 换会话 / `/es reload` 时调用：推进代次（旧代次的迟到结果作废），清掉已验证 / 退避
     * 与**正在算的标记**（否则取消在途后同一首会永远被挡在 STATE.running 外）。
     */
    public static void reset() {
        STATE.generation++;
        STATE.verified.clear();
        STATE.quietUntil.clear();
        STATE.running.clear();
    }

    private static long nowMs() {
        return System.nanoTime() / 1000000L;
    }

    /** 这一首是否还在失败退避期内。 */
    static boolean isQuiet(TrackId id, long nowMs) {
        Long until = STATE.quietUntil.get(id);
        return until != null && nowMs < until.longValue();
    }

    /** 记一次"怀疑了但没解决"（读不了 / 删不掉）：安静到 {@link #SUSPECT_BACKOFF_MS} 之后。 */
    static void noteQuiet(TrackId id, long nowMs) {
        STATE.quietUntil.put(id, Long.valueOf(nowMs + SUSPECT_BACKOFF_MS));
    }

    private static void finish(int gen, String track, File file, TrackId expected, TrackId actual,
                               String error) {
        if (gen != STATE.generation) {
            // 旧会话 / 重置前的结果：不删缓存、不重取、也不动新会话的 STATE.running（G9-C3）
            Log.debug("stale cache verify result dropped id=" + expected.shortHex());
            return;
        }
        STATE.running.remove(expected);
        long now = nowMs();
        if (actual == null) {
            Log.warn("缓存校验读不了文件「" + track + "」：" + error
                + "（保留原文件，稍后再试）");
            noteQuiet(expected, now);
            return;
        }
        if (actual.equals(expected)) {
            STATE.verified.add(expected);
            STATE.quietUntil.remove(expected);
            Log.debug("缓存校验通过 id=" + expected.shortHex());
            return;
        }
        Log.warn("缓存校验失败：期望 id=" + expected.shortHex()
            + " 实际 id=" + actual.shortHex() + "，删掉重下 name=" + track);
        if (!file.delete() && file.exists()) {
            Log.warn("缓存文件删不掉（可能被杀毒软件或线程占用），"
                + SUSPECT_BACKOFF_MS / 1000L + " 秒内不再复查："
                + file.getAbsolutePath());
            noteQuiet(expected, now);
            return;
        }
        STATE.quietUntil.remove(expected);
        // 解码失败标记与已算出的峰值/时长都基于**这一首**的旧内容；多别名共享同一 id，
        // 由 FileFetcher.refetch 一并作废并触发引擎重扫（不整表 clear，免得别的在播曲目重解码）
        FileFetcher.refetch(track);
    }
}
