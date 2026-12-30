package com.ginka.explainstone.client;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.DecodeAnalyzer;
import com.ginka.explainstone.audio.TrackAnalysis;
import com.ginka.explainstone.audio.TrackAnalyzer;

import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 曲目摘要（时长 + 峰值）在客户端这一侧的胶水。
 *
 * <p>音频层的 {@link DecodeAnalyzer} 是**不认识 Minecraft** 的：它只负责解码与记账，
 * 两件"平台相关"的事由这里补上——
 * <ol>
 *   <li><b>回到主线程</b>：解码在后台线程，落表与后续动作都必须在客户端线程；</li>
 *   <li><b>解不开的文件要不要重新下载</b>：内容坏了才让 {@link CacheVerifier} 去怀疑盘上那份
 *       （决策 AQ）；"这一版不支持"或读盘失败都不能删玩家的歌。</li>
 * </ol>
 *
 * <p><b>缓存键是"曲目名 + 文件指纹"而不是曲名</b>（G9-C4）：换服后不同服务器可能都有同名曲目，
 * 本地同名文件被替换（刚下载完 / 手工换文件）后曲名不变但内容已变；只按曲名命中会把
 * 上一份文件的时长与峰值套到新文件上。指纹取绝对路径 + 长度 + 修改时间，文件一换键就变，
 * 旧结果自然失效（{@link #invalidate(String)} 还会把这一首的所有旧键连同在播组摘要一起清掉）。
 */
@SideOnly(Side.CLIENT)
public final class TrackAnalysisCache {

    /** 分析器、失败回调映射与失效表同属一份客户端分析缓存，随 clear / 目录变更一起清。 */
    private static final class State {
        TrackAnalyzer analyzer;
        /** 分析键 → 曲目名：{@link DecodeAnalyzer.FailureListener} 回调要拿回曲名交给缓存校验器。 */
        final Map<String, String> trackOfKey = new HashMap<String, String>();
        /** 曲目名 → 它用过的所有分析键（invalidate(track) 要清掉每个键，包括换文件前的旧键）。 */
        final Map<String, Set<String>> keysOfTrack = new HashMap<String, Set<String>>();
    }

    private static final State STATE = new State();

    private TrackAnalysisCache() {
    }

    /** 分析键：曲名 + 文件指纹（绝对路径 / 长度 / 修改时间）。文件被替换或换路径都会得到新键。 */
    public static String keyFor(String track, File file) {
        if (track == null) {
            return "";
        }
        if (file == null) {
            return track + "|";
        }
        return track + "|" + file.getAbsolutePath() + "|" + file.length() + "|"
            + file.lastModified();
    }

    /** 装上分析器。与 {@link SpeakerPlayback#install} 一起在 {@code ClientSetup#init} 里调用。 */
    public static void install(AudioBackend backend) {
        install(backend, null);
    }

    /**
     * 单测注入后台解码执行器（传 {@code null} 等同 {@link #install(AudioBackend)} 的真实单线程）：
     * 门禁要求"异步最终收敛"由测试手动推进，不靠墙钟轮询。
     */
    static void installWithWorkerForTest(AudioBackend backend, Executor worker) {
        install(backend, worker);
    }

    private static void install(AudioBackend backend, final Executor worker) {
        Executor mainThread = new Executor() {
            @Override
            public void execute(Runnable command) {
                ClientThreads.postToMain(command);
            }
        };
        DecodeAnalyzer.FailureListener listener = new DecodeAnalyzer.FailureListener() {
            @Override
            public void onAnalyzeFailed(String key, File file, boolean corrupt) {
                if (!corrupt) {
                    return;
                }
                String track;
                synchronized (STATE.trackOfKey) {
                    track = STATE.trackOfKey.get(key);
                }
                if (track != null) {
                    CacheVerifier.suspect(track, file);
                }
            }
        };
        STATE.analyzer = worker == null
            ? new DecodeAnalyzer(backend, mainThread, listener)
            : new DecodeAnalyzer(backend, mainThread, listener, worker);
    }

    /** 已算好的摘要；还没好（或失败）返回 {@code null}。键按曲名 + 当前文件指纹查。 */
    public static TrackAnalysis get(String track, File file) {
        if (STATE.analyzer == null || track == null || file == null) {
            return null;
        }
        return STATE.analyzer.get(keyFor(track, file));
    }

    /** 当前文件指纹这一份是否分析失败过。 */
    public static boolean hasFailed(String track, File file) {
        return STATE.analyzer != null && track != null && file != null
            && STATE.analyzer.hasFailed(keyFor(track, file));
    }

    /** 异步分析；同一个"曲名 + 文件指纹"重复调用只会有一次实际工作。 */
    public static void request(String track, File file) {
        TrackAnalyzer current = STATE.analyzer;
        if (current == null || track == null || file == null) {
            return;
        }
        String key = keyFor(track, file);
        synchronized (STATE.trackOfKey) {
            STATE.trackOfKey.put(key, track);
            Set<String> keys = STATE.keysOfTrack.get(track);
            if (keys == null) {
                keys = new HashSet<String>();
                STATE.keysOfTrack.put(track, keys);
            }
            keys.add(key);
        }
        current.request(key, file);
    }

    /**
     * 整表作废（`/es reload`、会话切换、曲目目录变更时用；单首下载完成或判坏删文件走
     * {@link #invalidate(String)}）。
     *
     * <p>只清失败标记是不够的：同名文件被换掉之后，时长与峰值还留在缓存里，
     * 服务端会继续按旧时长推进曲末。同时通知在播组清掉手上那份旧摘要（G9-C4）。
     */
    public static void clear() {
        if (STATE.analyzer != null) {
            STATE.analyzer.clear();
        }
        synchronized (STATE.trackOfKey) {
            STATE.trackOfKey.clear();
            STATE.keysOfTrack.clear();
        }
        SpeakerPlayback.onTrackAnalysisCleared();
    }

    /**
     * 只作废一个曲目（**这一首的文件换了**，比如刚下载完、或刚判坏删掉）。
     *
     * <p>不要在这里用 {@link #clear()}：那是"整个目录都重扫了"的口径。批量下载时每下完一首
     * 清一次全表，等于让所有在播曲目反复重新解码——峰值扫描是整首过一遍，很贵。
     *
     * <p>这里要清掉这一首**用过的所有指纹键**，并通知在播组丢掉旧摘要（G9-C4）：只清分析表
     * 的话，正在播的 {@code SourceGroup.analysis} 仍钉着上一份文件的摘要。
     */
    public static void invalidate(String track) {
        if (track == null) {
            return;
        }
        List<String> keys;
        synchronized (STATE.trackOfKey) {
            Set<String> removed = STATE.keysOfTrack.remove(track);
            keys = removed == null ? new ArrayList<String>() : new ArrayList<String>(removed);
            for (String key : keys) {
                STATE.trackOfKey.remove(key);
            }
        }
        if (STATE.analyzer != null) {
            for (String key : keys) {
                STATE.analyzer.invalidate(key);
            }
        }
        SpeakerPlayback.onTrackAnalysisInvalidated(track);
    }

    /** 只清失败标记（目录新增了曲目时允许重试），保留已有结果。 */
    public static void clearFailures() {
        if (STATE.analyzer != null) {
            STATE.analyzer.clearFailures();
        }
    }
}
