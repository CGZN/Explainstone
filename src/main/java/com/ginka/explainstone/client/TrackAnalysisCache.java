package com.ginka.explainstone.client;

import java.io.File;
import java.util.concurrent.Executor;

import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.DecodeAnalyzer;
import com.ginka.explainstone.audio.TrackAnalysis;
import com.ginka.explainstone.audio.TrackAnalyzer;

import net.minecraft.client.Minecraft;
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
 * <p>名字叫 {@code Cache}：对使用者来说它就是"一张曲目摘要表"。
 */
@SideOnly(Side.CLIENT)
public final class TrackAnalysisCache {

    private static TrackAnalyzer analyzer;

    private TrackAnalysisCache() {
    }

    /** 装上分析器。与 {@link SpeakerPlayback#install} 一起在 {@code ClientSetup#init} 里调用。 */
    public static void install(AudioBackend backend) {
        Executor mainThread = new Executor() {
            @Override
            public void execute(Runnable command) {
                ClientThreads.postToMain(command);
            }
        };
        analyzer = new DecodeAnalyzer(backend, mainThread, new DecodeAnalyzer.FailureListener() {
            @Override
            public void onAnalyzeFailed(String key, File file, boolean corrupt) {
                if (corrupt) {
                    CacheVerifier.suspect(key, file);
                }
            }
        });
    }

    /** 已算好的摘要；还没好（或失败）返回 {@code null}。 */
    public static TrackAnalysis get(String key) {
        return analyzer == null ? null : analyzer.get(key);
    }

    public static boolean hasFailed(String key) {
        return analyzer != null && analyzer.hasFailed(key);
    }

    /** 异步分析；重复调用只会有一次实际工作。 */
    public static void request(String key, File file) {
        if (analyzer != null) {
            analyzer.request(key, file);
        }
    }

    /**
     * 整表作废（`/es reload`、曲目目录变更时用；单首下载完成或判坏删文件走 {@link #invalidate(String)}）。
     *
     * <p>只清失败标记是不够的：同名文件被换掉之后，时长与峰值还留在缓存里，
     * 服务端会继续按旧时长推进曲末。
     */
    public static void clear() {
        if (analyzer != null) {
            analyzer.clear();
        }
    }

    /**
     * 只作废一个曲目（**这一首的文件换了**，比如刚下载完、或刚判坏删掉）。
     *
     * <p>不要在这里用 {@link #clear()}：那是"整个目录都重扫了"的口径。批量下载时每下完一首
     * 清一次全表，等于让所有在播曲目反复重新解码——峰值扫描是整首过一遍，很贵。
     */
    public static void invalidate(String track) {
        if (analyzer != null) {
            analyzer.invalidate(track);
        }
    }

    /** 只清失败标记（目录新增了曲目时允许重试），保留已有结果。 */
    public static void clearFailures() {
        if (analyzer != null) {
            analyzer.clearFailures();
        }
    }
}
