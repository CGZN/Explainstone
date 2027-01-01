package com.ginka.explainstone.arch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * U39 第 3 批（决策 DP）：客户端播放链路只认单调毫秒。
 *
 * <p>只读源码文本（不反射、不加载类），钉住：
 * <ol>
 *   <li>{@code playback/PlaybackClock} 是播放链路里唯一读 {@code nanoTime} 的类；</li>
 *   <li>{@code SpeakerPlayback} / {@code SourceGroup} 不出现 {@code getTotalWorldTime} /
 *       {@code currentTimeMillis}；</li>
 *   <li>{@code ClientSpeakerCache} 只在收到快照处读一次世界 tick（包年龄限幅）；</li>
 *   <li>{@code /es status} 与 {@code SpeakerScreen} 取单调毫秒，UI 计时仍走世界 tick；</li>
 *   <li>{@code SpeakerPlayback} 的毫秒时限常量、对账目标公式与换世界清表固定；</li>
 *   <li>{@code SourceGroup} 按单调毫秒补待消费起播目标。</li>
 * </ol>
 */
public class PlaybackClockGateTest {

    private static final File SRC = SourceTree.mainJava();
    private static final String CLIENT = "com/ginka/explainstone/client/";
    private static final String PLAYBACK = "com/ginka/explainstone/playback/";
    private static final String CLOCK = PLAYBACK + "PlaybackClock.java";
    private static final String SNAPSHOT_CLOCK = PLAYBACK + "SnapshotClock.java";
    private static final String SPEAKER_PLAYBACK = CLIENT + "SpeakerPlayback.java";
    private static final String SOURCE_GROUP = CLIENT + "SourceGroup.java";
    private static final String CACHE = CLIENT + "ClientSpeakerCache.java";
    private static final String DRIVER = CLIENT + "PlaybackDriver.java";
    private static final String COMMAND = CLIENT + "CommandExplainstone.java";
    private static final String SCREEN = CLIENT + "gui/SpeakerScreen.java";

    @Test
    public void playbackClockIsTheOnlyMonotonicClockSource() throws IOException {
        String clock = codeOnly(read(CLOCK));
        assertTrue("PlaybackClock 必须用 System.nanoTime() 换算毫秒",
            clock.contains("System.nanoTime()"));
        assertTrue("PlaybackClock 必须提供 nowMs()", clock.contains("static long nowMs()"));
        assertFalse("PlaybackClock 不得读墙钟", clock.contains("currentTimeMillis"));
        assertFalse("PlaybackClock 不得读世界 tick", clock.contains("getTotalWorldTime"));

        Map<String, String> sources = sources();
        List<String> nanoHits = new ArrayList<String>();
        List<String> wallHits = new ArrayList<String>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            String path = entry.getKey();
            if (!path.startsWith(PLAYBACK)) {
                continue;
            }
            String code = codeOnly(entry.getValue());
            if (!CLOCK.equals(path) && code.contains("nanoTime")) {
                nanoHits.add(path);
            }
            if (code.contains("currentTimeMillis")) {
                wallHits.add(path);
            }
        }
        assertEquals("playback 包内只有 PlaybackClock 可以读 nanoTime", new ArrayList<String>(), nanoHits);
        assertEquals("playback 包内不得读墙钟 currentTimeMillis", new ArrayList<String>(), wallHits);
        String snapshotClock = codeOnly(sources.get(SNAPSHOT_CLOCK));
        assertFalse("SnapshotClock 保持纯函数，不读任何时钟", snapshotClock.contains("System."));
    }

    @Test
    public void playbackChainUsesPlaybackClockWithoutWallClockOrWorldTick() throws IOException {
        String speaker = codeOnly(read(SPEAKER_PLAYBACK));
        String group = codeOnly(read(SOURCE_GROUP));
        String driver = codeOnly(read(DRIVER));
        String command = codeOnly(read(COMMAND));

        String[] forbidden = {"currentTimeMillis", "nanoTime", "getTotalWorldTime"};
        for (String token : forbidden) {
            assertFalse("SpeakerPlayback 不得出现 " + token, speaker.contains(token));
            assertFalse("SourceGroup 不得出现 " + token, group.contains(token));
            assertFalse("PlaybackDriver 不得出现 " + token, driver.contains(token));
            assertFalse("CommandExplainstone 不得出现 " + token, command.contains(token));
        }
        assertTrue("SpeakerPlayback 用 PlaybackClock.nowMs() 取单调时刻",
            speaker.contains("PlaybackClock.nowMs()"));
        assertTrue("SourceGroup.restart() 从 PlaybackClock.nowMs() 起算",
            group.contains("restart(PlaybackClock.nowMs())"));
        String driveDefault = methodBody(read(DRIVER),
            "static\\s+void\\s+drive\\s*\\(\\s*AudioBackend\\s+backend\\s*,\\s*SourceGroup\\s+group\\s*,\\s*float\\s+gain\\s*,\\s*boolean\\s+suspended\\s*\\)");
        assertNotNull("找不到 PlaybackDriver.drive 默认时钟重载", driveDefault);
        assertTrue("PlaybackDriver.drive 默认时刻必须由 PlaybackClock.nowMs() 提供",
            driveDefault.contains("PlaybackClock.nowMs()"));
        assertFalse("PlaybackDriver.drive 不得用 System.nanoTime",
            driveDefault.contains("nanoTime"));
    }

    @Test
    public void clientSpeakerCacheReadsWorldTickOnlyOnceOnAccept() throws IOException {
        String source = read(CACHE);
        String code = codeOnly(source);
        assertEquals("ClientSpeakerCache 全类只允许在收到快照处读一次世界 tick",
            1, occurrences(code, "getTotalWorldTime"));
        String accept = methodBody(source,
            "public\\s+static\\s+void\\s+accept\\s*\\(\\s*PacketSpeakerState\\s+message\\s*\\)");
        assertNotNull("找不到 ClientSpeakerCache.accept", accept);
        assertEquals("世界 tick 只能在 accept 里读一次（包年龄限幅）",
            1, occurrences(accept, "getTotalWorldTime"));
        assertTrue("收到时刻取 PlaybackClock.nowMs()", accept.contains("PlaybackClock.nowMs()"));
        assertTrue("快照按单调毫秒累加", code.contains("receivedAtMonoMs"));
        assertTrue("包年龄接收时换算成毫秒", code.contains("packetAgeMs"));
        assertTrue("elapsedMs / msUntilStart 走 SnapshotClock.sinceSendMs",
            code.contains("SnapshotClock.sinceSendMs("));
        assertTrue("快照新鲜度按 ageMs(nowMs) 判断", code.contains("long ageMs(long nowMs)"));
        assertFalse("不得再保留 receivedAtWallClock", code.contains("receivedAtWallClock"));
        assertFalse("不得再保留 ageTicks", code.contains("ageTicks"));
        assertFalse("ClientSpeakerCache 不得读墙钟", code.contains("currentTimeMillis"));
        assertFalse("ClientSpeakerCache 不得读 nanoTime", code.contains("nanoTime"));
    }

    @Test
    public void commandStatusAndSpeakerScreenUsePlaybackClock() throws IOException {
        String commandSource = read(COMMAND);
        String status = methodBody(commandSource,
            "private\\s+void\\s+printStatus\\s*\\(\\s*EntityPlayer\\s+player\\s*\\)");
        assertNotNull("找不到 CommandExplainstone.printStatus", status);
        assertTrue("/es status 取 PlaybackClock.nowMs()", status.contains("PlaybackClock.nowMs()"));
        assertTrue("/es status 用快照 elapsedMs(now)",
            status.contains("snapshot.elapsedMs(now)"));
        assertFalse("/es status 不得按世界 tick 算进度", status.contains("getTotalWorldTime"));
        assertFalse("命令类不得读墙钟", codeOnly(commandSource).contains("currentTimeMillis"));

        String screenSource = read(SCREEN);
        String screen = codeOnly(screenSource);
        String init = methodBody(screenSource, "public\\s+void\\s+initGui\\s*\\(\\s*\\)");
        assertNotNull("找不到 SpeakerScreen.initGui", init);
        assertTrue("SpeakerScreen 快照新鲜度用 ageMs(PlaybackClock.nowMs())",
            init.contains("ageMs(PlaybackClock.nowMs())"));
        assertTrue("快照陈旧阈值固定 2000ms",
            screen.contains("STATE_REFRESH_AGE_MS = 2000L"));
        assertFalse("SpeakerScreen 不得再用 ageTicks", screen.contains("ageTicks"));
        assertFalse("SpeakerScreen 不得读墙钟", screen.contains("currentTimeMillis"));
        assertFalse("SpeakerScreen 不得读 nanoTime", screen.contains("nanoTime"));
        String currentTick = methodBody(screenSource,
            "private\\s+long\\s+currentTick\\s*\\(\\s*\\)");
        assertNotNull("找不到 SpeakerScreen.currentTick", currentTick);
        assertTrue("界面刷新 / 提交超时 / 瞬态提示等 UI 计时仍走世界 tick",
            currentTick.contains("getTotalWorldTime()"));
    }

    @Test
    public void speakerPlaybackConstantsSyncTargetAndWorldResetPinned() throws IOException {
        String source = read(SPEAKER_PLAYBACK);
        String code = codeOnly(source);
        assertTrue("等快照超时固定 3000ms", Pattern.compile("RESUME_TIMEOUT_MS\\s*=\\s*3000L").matcher(code).find());
        assertTrue("对账周期固定 5000ms", Pattern.compile("SYNC_INTERVAL_MS\\s*=\\s*5000L").matcher(code).find());
        assertTrue("包年龄上限固定 1000ms", Pattern.compile("SYNC_MAX_AGE_MS\\s*=\\s*1000L").matcher(code).find());
        assertTrue("状态请求节流固定 2000ms", Pattern.compile("STATE_REQUEST_INTERVAL_MS\\s*=\\s*2000L").matcher(code).find());
        assertTrue("空组诊断间隔固定 2000ms", Pattern.compile("DIAG_INTERVAL_MS\\s*=\\s*2000L").matcher(code).find());
        String[] legacy = {
            "RESUME_TIMEOUT_TICKS", "SYNC_INTERVAL_TICKS", "SYNC_MAX_AGE_TICKS",
            "lastEmptyDiagTick", "lastWorldTick", "pendingSeekAtTick", "ageTicks",
        };
        for (String token : legacy) {
            assertFalse("不得再保留按 tick 记时限的旧符号：" + token, code.contains(token));
        }

        String tick = methodBody(source, "public\\s+static\\s+void\\s+tick\\s*\\(\\s*\\)");
        assertNotNull("找不到 SpeakerPlayback.tick", tick);
        assertEquals("tick 每 tick 只取一次 nowMs", 1, occurrences(tick, "PlaybackClock.nowMs()"));
        assertTrue("tick 把同一次 nowMs 传给 tickGroups",
            tick.contains("tickGroups(minecraft, category, nowMs)"));

        String acceptSync = methodBody(source,
            "public\\s+static\\s+void\\s+acceptSync\\s*\\(\\s*PacketSyncState\\s+message\\s*\\)");
        assertNotNull("找不到 SpeakerPlayback.acceptSync", acceptSync);
        assertTrue("acceptSync 取 PlaybackClock.nowMs()", acceptSync.contains("PlaybackClock.nowMs()"));
        assertTrue("包年龄按单调毫秒往返算", acceptSync.contains("syncAgeMs(sentAt.longValue(), nowMs)"));
        assertTrue("只有 PLAYING 才加包年龄",
            acceptSync.contains("message.state() == PlaybackState.PLAYING")
                && acceptSync.contains("saturatedAdd(message.elapsedMs(), ageMs)"));
        assertTrue("目标不超过曲目时长",
            acceptSync.contains("Math.min(target, message.durationMs())"));
        assertTrue("RESTART 目标记单调毫秒", acceptSync.contains("group.requestSeek(target, nowMs)"));

        String reset = methodBody(source,
            "private\\s+static\\s+void\\s+resetSyncStateIfWorldChanged\\s*\\(\\s*WorldClient\\s+world\\s*\\)");
        assertNotNull("找不到 SpeakerPlayback.resetSyncStateIfWorldChanged", reset);
        String[] cleared = {
            "SYNC_SEQ.clear()", "SYNC_NEXT_AT.clear()", "SYNC_SENT_AT.clear()",
            "RESUME_PENDING.clear()", "STATE_REQUESTED_AT.clear()",
        };
        for (String token : cleared) {
            assertTrue("换世界必须清掉按坐标记的状态：" + token, reset.contains(token));
        }
    }

    @Test
    public void sourceGroupPendingSeekAndRestartUseMilliseconds() throws IOException {
        String source = read(SOURCE_GROUP);
        String code = codeOnly(source);
        assertTrue("待消费起播目标时刻字段改毫秒", code.contains("long pendingSeekAtMs"));

        String effective = methodBody(source,
            "long\\s+effectiveElapsedMs\\s*\\(\\s*long\\s+snapshotElapsedMs\\s*,\\s*long\\s+nowMs\\s*\\)");
        assertNotNull("找不到 SourceGroup.effectiveElapsedMs", effective);
        assertTrue("待消费目标按毫秒补差", effective.contains("nowMs - pendingSeekAtMs"));
        assertFalse("不得再按 tick × 50 补差", effective.contains("* 50L"));

        String request = methodBody(source,
            "void\\s+requestSeek\\s*\\(\\s*long\\s+targetMs\\s*,\\s*long\\s+nowMs\\s*\\)");
        assertNotNull("找不到 SourceGroup.requestSeek", request);
        assertTrue("requestSeek 记单调毫秒", request.contains("pendingSeekAtMs = nowMs"));

        String restart = methodBody(source,
            "void\\s+restart\\s*\\(\\s*long\\s+nowMs\\s*\\)");
        assertNotNull("找不到 SourceGroup.restart(long)", restart);
        assertTrue("restart 的 0 起播目标从当次单调时刻计",
            restart.contains("requestSeek(0L, nowMs)"));
    }

    private static String read(String relative) throws IOException {
        File file = new File(SRC, relative);
        assertTrue("找不到源码：" + file.getAbsolutePath(), file.isFile());
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    /** 清空注释与字符串 / 字符字面量内容，只保留代码骨架（换行保留）。 */
    private static String codeOnly(String source) {
        StringBuilder out = new StringBuilder(source.length());
        boolean block = false;
        boolean line = false;
        boolean str = false;
        boolean chr = false;
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            char n = i + 1 < source.length() ? source.charAt(i + 1) : '\0';
            if (block) {
                if (c == '*' && n == '/') {
                    block = false;
                    out.append("  ");
                    i++;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (line) {
                if (c == '\n') {
                    line = false;
                    out.append('\n');
                } else {
                    out.append(' ');
                }
                continue;
            }
            if (str) {
                if (c == '\\' && i + 1 < source.length()) {
                    out.append("  ");
                    i++;
                } else if (c == '"') {
                    str = false;
                    out.append(' ');
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (chr) {
                if (c == '\\' && i + 1 < source.length()) {
                    out.append("  ");
                    i++;
                } else if (c == '\'') {
                    chr = false;
                    out.append(' ');
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (c == '/' && n == '*') {
                block = true;
                out.append("  ");
                i++;
                continue;
            }
            if (c == '/' && n == '/') {
                line = true;
                out.append("  ");
                i++;
                continue;
            }
            if (c == '"') {
                str = true;
                out.append(' ');
                continue;
            }
            if (c == '\'') {
                chr = true;
                out.append(' ');
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    private static String methodBody(String source, String signaturePattern) {
        String code = codeOnly(source);
        Matcher matcher = Pattern.compile(signaturePattern).matcher(code);
        if (!matcher.find()) {
            return null;
        }
        int open = code.indexOf('{', matcher.end());
        if (open < 0) {
            return null;
        }
        int depth = 0;
        for (int i = open; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return code.substring(open, i + 1);
                }
            }
        }
        return null;
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while (true) {
            int at = text.indexOf(needle, from);
            if (at < 0) {
                return count;
            }
            count++;
            from = at + needle.length();
        }
    }

    private static Map<String, String> sources() throws IOException {
        if (!SRC.isDirectory()) {
            throw new AssertionError("找不到源码目录：" + SRC.getAbsolutePath());
        }
        Map<String, String> out = new TreeMap<String, String>();
        collect(SRC, out);
        return out;
    }

    private static void collect(File dir, Map<String, String> out) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collect(child, out);
            } else if (child.getName().endsWith(".java")) {
                String relative = SRC.toPath().relativize(child.toPath()).toString().replace('\\', '/');
                out.put(relative, new String(Files.readAllBytes(child.toPath()), StandardCharsets.UTF_8));
            }
        }
    }
}
