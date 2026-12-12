package com.ginka.explainstone.client;

import java.io.File;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 曲目名 → 本设备文件（带记忆）；文件不存在返回 {@code null}。
 *
 * <p>解析统一走 {@link TrackLibrary#fileOf}（按**内容 id** 取，投放口不参与），引擎不自己拼
 * {@code music/<name>}——按名字拼正是"同名换了内容就播错"的来源。
 *
 * <p><b>结果按曲目名记忆</b>：这条路径每 5 tick 对每块在播方块都要问一次，而 {@code fileOf}
 * 一次最多做四次 {@code isFile/length}。几十块方块一起播时那是每秒上百次 stat，全压在客户端
 * 主线程上——机械盘或杀软扫描下足以变成听得到的顿挫。文件在哪不会在一秒内变来变去，所以按
 * {@link TrackLibrary#resolution()} 作废：目录重扫、下载完成、{@code /es reload} 都会让它 +1，
 * 答案变了记忆自然重算。
 *
 * <p>单独一个类是为了让 {@link SourceGroup} 也能用同一份记忆（组的构造要拿文件），
 * 而不是让"组"反过来依赖播放调度类。
 */
final class TrackFiles {

    /** 只放"确认存在"的；不存在的另记一张集合，免得用 {@code null} 当值。 */
    private static final Map<String, File> MEMO = new HashMap<String, File>();
    private static final Set<String> MISSING = new HashSet<String>();
    /** 建表时 {@link TrackLibrary#resolution()} 的值。 */
    private static long resolution = Long.MIN_VALUE;

    private TrackFiles() {
    }

    static File fileOf(String track) {
        if (track == null) {
            return null;
        }
        long current = TrackLibrary.resolution();
        if (current != resolution) {
            clear();
            resolution = current;
        }
        if (MISSING.contains(track)) {
            return null;
        }
        if (MEMO.containsKey(track)) {
            return MEMO.get(track);
        }
        File file = TrackLibrary.fileOf(track);
        File resolved = file != null && file.isFile() ? file : null;
        if (resolved == null) {
            MISSING.add(track);
        } else {
            MEMO.put(track, resolved);
        }
        return resolved;
    }

    /** 目录变了（重扫 / 下载完成 / {@code /es reload}）：整份记忆作废。 */
    static void clear() {
        MEMO.clear();
        MISSING.clear();
        resolution = Long.MIN_VALUE;
    }
}
