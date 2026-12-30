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
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * 决策 DQ 第 4 批的源码门禁：取回纯逻辑不碰 Minecraft / 文件 IO / 线程池，
 * {@code FileFetcher} 不做磁盘落地，下载落地只在 {@code CacheStore}，命令入口只调
 * {@code requestManual} 并按返回值反馈（主界面不设取回入口），且生命周期钩子接线完整。
 *
 * <p>读源码文本判定（不反射、不加载类），先剥注释与字符串字面量再查代码 token。
 */
public class DownloadGateTest {

    private static final File SRC = SourceTree.mainJava();
    private static final String DOWNLOAD = "com/ginka/explainstone/download/";
    private static final String CLIENT = "com/ginka/explainstone/client/";

    @Test
    public void downloadPureLogicDoesNotTouchMinecraftFileIoOrThreads() throws IOException {
        List<File> files = javaFiles(new File(SRC, DOWNLOAD));
        assertTrue("没扫到 download 包源码", files.size() >= 5);
        String[] forbidden = {
            "net.minecraft", "org.lwjgl", "java.io", "java.nio.file", "java.util.concurrent",
            "ClientThreads", "ModNetwork", "Minecraft",
            "RandomAccessFile", "FileInputStream", "FileOutputStream", "FileReader", "FileWriter",
            "Executor", "Executors", "Thread", "ThreadPool",
            "Files.", "Paths.", "listFiles", "renameTo",
        };
        for (File file : files) {
            String code = codeOnly(read(file));
            String label = file.getName();
            for (String token : forbidden) {
                assertFalse(label + " 不得碰 Minecraft / 文件 IO / 线程池，发现：" + token,
                    code.contains(token));
            }
            assertFalse(label + " 不得新建 File / 文件句柄",
                Pattern.compile("\\bnew\\s+File\\s*\\(").matcher(code).find());
            assertFalse(label + " 不得调用 delete",
                Pattern.compile("(\\.delete\\s*\\(|\\bdelete\\s*\\()").matcher(code).find());
        }
    }

    @Test
    public void fileFetcherNeverTouchesDiskLanding() throws IOException {
        String code = codeOnly(read(new File(SRC, CLIENT + "FileFetcher.java")));
        String[] forbidden = {
            "RandomAccessFile", "FileOutputStream", "Files.move", "listFiles", "delete",
            "FileInputStream", "FileReader", "FileWriter", "renameTo",
            "java.io", "java.nio.file", "Files.", "Paths.",
        };
        for (String token : forbidden) {
            assertFalse("FileFetcher 只做门面协调，不得出现：" + token, code.contains(token));
        }
        assertFalse("FileFetcher 不得直接 new File",
            Pattern.compile("\\bnew\\s+File\\s*\\(").matcher(code).find());
        assertTrue("FileFetcher 的写片必须委托 CacheStore",
            code.contains("CacheStore.writeChunk(") && code.contains("CacheStore.begin("));
    }

    @Test
    public void downloadLandingOnlyInCacheStore() throws IOException {
        String cacheStore = codeOnly(read(new File(SRC, CLIENT + "CacheStore.java")));
        assertTrue("CacheStore 必须独占 .part 的打开与写入", cacheStore.contains("new RandomAccessFile("));
        assertTrue("CacheStore 负责清理残留 .part", cacheStore.contains("listFiles()"));
        assertTrue("CacheStore 负责替换 / 清理成品", cacheStore.contains("renameTo(")
            && (cacheStore.contains(".delete()") || cacheStore.contains(".delete(")));
        assertTrue("CacheStore 定义 .ogg.part 后缀",
            stripComments(read(new File(SRC, CLIENT + "CacheStore.java")))
                .contains("\".ogg.part\""));

        // 缓存成品路径只由 CacheStore（与 TrackLibrary 自身）解析，取回链不自己拼路径
        List<String> cachedFileHits = new ArrayList<String>();
        for (File file : javaFiles(SRC)) {
            String code = codeOnly(read(file));
            if (code.contains("cachedFileOf(")) {
                cachedFileHits.add(relative(file));
            }
        }
        Collections.sort(cachedFileHits);
        assertEquals("cache/<sha1>.ogg 的路径解析只允许 TrackLibrary 与 CacheStore",
            java.util.Arrays.asList(
                CLIENT + "CacheStore.java",
                CLIENT + "TrackLibrary.java"),
            cachedFileHits);

        // 取回链上除 CacheStore 外不得出现落地 API
        String[] chainForbidden = {
            "RandomAccessFile", "FileOutputStream", "Files.move", "listFiles", "delete",
            "renameTo",
        };
        for (File file : javaFiles(new File(SRC, DOWNLOAD))) {
            String code = codeOnly(read(file));
            for (String token : chainForbidden) {
                assertFalse(file.getName() + " 不得做下载落地，发现：" + token,
                    code.contains(token));
            }
        }
    }

    @Test
    public void manualFetchCommandOnlyCallsRequestManualAndReportsResults() throws IOException {
        String command = read(new File(SRC, CLIENT + "CommandExplainstone.java"));
        String screen = read(new File(SRC, CLIENT + "gui/SpeakerScreen.java"));
        String subcommand = read(new File(SRC, "com/ginka/explainstone/logic/ClientSubcommand.java"));
        assertTrue("子命令表必须包含 fetch", stripComments(subcommand).contains("FETCH(\"fetch\")"));
        assertTrue("命令 switch 必须分发 FETCH", codeOnly(command).contains("case FETCH:"));

        // 主界面不设取回入口：状态机缺失时玩家不易判断操作是否生效，取回只走 /es fetch 命令
        assertFalse("主界面不得再出现取回动作文案键",
            stripComments(screen).contains("gui.explainstone.status.fetch"));
        assertFalse("主界面不得引用 FileFetcher",
            codeOnly(screen).contains("FileFetcher"));
        assertFalse("主界面不得使用手动取回文案",
            stripComments(screen).contains("msg.explainstone.fetch."));

        String code = codeOnly(command);
        assertTrue("CommandExplainstone 必须调用 FileFetcher.requestManual",
            code.contains("FileFetcher.requestManual("));
        assertFalse("CommandExplainstone 不得自行决定排队 / 重取",
            code.contains("FileFetcher.refetch(")
                || code.contains("FileFetcher.clearState(")
                || code.contains("FileFetcher.reset(")
                || code.contains("FileFetcher.tick(")
                || code.contains("FileFetcher.onChunk("));
        for (String result : new String[] {"UNKNOWN", "ALREADY_PRESENT", "ACTIVE", "QUEUED"}) {
            assertTrue("CommandExplainstone 必须按返回值反馈：" + result,
                code.contains("case " + result + ":"));
        }
        assertTrue("CommandExplainstone 必须使用手动取回文案",
            stripComments(command).contains("msg.explainstone.fetch."));
    }

    @Test
    public void lifecycleHooksAreWired() throws IOException {
        String refresh = methodBody(read(new File(SRC, CLIENT + "ClientRefresh.java")),
            "public\\s+static\\s+void\\s+forceAll\\s*\\(\\s*\\)");
        assertNotNull("找不到 ClientRefresh.forceAll", refresh);
        assertTrue("/es reload 必须走 FileFetcher.clearState", refresh.contains("FileFetcher.clearState("));

        String ticker = methodBody(read(new File(SRC, CLIENT + "ClientSetup.java")),
            "public\\s+void\\s+onClientTick\\s*\\(\\s*TickEvent\\.ClientTickEvent\\s+event\\s*\\)");
        assertNotNull("找不到 ClientSetup.Ticker.onClientTick", ticker);
        assertTrue("断线 / 换服必须重置 FileFetcher", ticker.contains("FileFetcher.reset("));

        String catalog = methodBody(read(new File(SRC, CLIENT + "ClientCatalog.java")),
            "private\\s+static\\s+void\\s+apply\\s*\\(\\s*int\\s+newVersion\\s*,\\s*List<TrackEntry>\\s+received\\s*\\)");
        assertNotNull("找不到 ClientCatalog.apply", catalog);
        assertTrue("目录替换必须同步 FileFetcher.onCatalogReplaced",
            catalog.contains("FileFetcher.onCatalogReplaced("));

        String verifier = codeOnly(read(new File(SRC, CLIENT + "CacheVerifier.java")));
        assertTrue("缓存校验失败必须走 FileFetcher.refetch",
            verifier.contains("FileFetcher.refetch(track)"));

        String fetcher = read(new File(SRC, CLIENT + "FileFetcher.java"));
        String succeeded = methodBody(fetcher,
            "private\\s+static\\s+void\\s+finishSucceeded\\s*\\(\\s*FetchAction\\s+action\\s*\\)");
        assertNotNull("找不到 FileFetcher.finishSucceeded", succeeded);
        assertTrue("成功后必须作废该 id 的所有别名分析缓存",
            succeeded.contains("invalidateAliases(action.id(), action.name())"));
        assertTrue("成功后必须触发引擎重扫",
            succeeded.contains("SpeakerPlayback.requestScan("));
        String refetch = methodBody(fetcher,
            "public\\s+static\\s+void\\s+refetch\\s*\\(\\s*String\\s+track\\s*\\)");
        assertNotNull("找不到 FileFetcher.refetch", refetch);
        assertTrue("refetch 必须作废该 id 的所有别名分析缓存",
            refetch.contains("invalidateAliases(id, track)"));
        assertTrue("refetch 必须触发引擎重扫",
            refetch.contains("SpeakerPlayback.requestScan("));
    }

    private static String read(File file) throws IOException {
        assertTrue("找不到源码：" + file.getAbsolutePath(), file.isFile());
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static String relative(File file) {
        String base = SRC.getAbsolutePath().replace('\\', '/');
        String path = file.getAbsolutePath().replace('\\', '/');
        return path.startsWith(base + "/") ? path.substring(base.length() + 1) : path;
    }

    private static List<File> javaFiles(File dir) {
        List<File> out = new ArrayList<File>();
        collect(dir, out);
        Collections.sort(out);
        return out;
    }

    private static void collect(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collect(child, out);
            } else if (child.getName().endsWith(".java")) {
                out.add(child);
            }
        }
    }

    /** 去注释 + 去字符串 / 字符字面量内容，代码 token 判定用。 */
    private static String codeOnly(String source) {
        return eraseLiterals(stripComments(source));
    }

    /** 去掉注释（保留字符串字面量，长度与原源码一致），便于按原文匹配调用与文案键。 */
    private static String stripComments(String source) {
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
                } else if (c == '\n' || c == '\r') {
                    out.append(c);
                } else {
                    out.append(' ');
                }
                continue;
            }
            if (line) {
                if (c == '\n' || c == '\r') {
                    line = false;
                    out.append(c);
                } else {
                    out.append(' ');
                }
                continue;
            }
            if (str) {
                out.append(c);
                if (c == '\\' && i + 1 < source.length()) {
                    out.append(source.charAt(++i));
                } else if (c == '"') {
                    str = false;
                }
                continue;
            }
            if (chr) {
                out.append(c);
                if (c == '\\' && i + 1 < source.length()) {
                    out.append(source.charAt(++i));
                } else if (c == '\'') {
                    chr = false;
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
            } else if (c == '\'') {
                chr = true;
            }
            out.append(c);
        }
        return out.toString();
    }

    /** 把字符串 / 字符字面量内容替换为空格（长度不变），避免其中的 token 干扰判定。 */
    private static String eraseLiterals(String code) {
        StringBuilder out = new StringBuilder(code.length());
        boolean str = false;
        boolean chr = false;
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (str) {
                if (c == '\\' && i + 1 < code.length()) {
                    out.append("  ");
                    i++;
                } else if (c == '"') {
                    str = false;
                    out.append('"');
                } else if (c == '\n' || c == '\r') {
                    out.append(c);
                } else {
                    out.append(' ');
                }
                continue;
            }
            if (chr) {
                if (c == '\\' && i + 1 < code.length()) {
                    out.append("  ");
                    i++;
                } else if (c == '\'') {
                    chr = false;
                    out.append('\'');
                } else if (c == '\n' || c == '\r') {
                    out.append(c);
                } else {
                    out.append(' ');
                }
                continue;
            }
            if (c == '"') {
                str = true;
            } else if (c == '\'') {
                chr = true;
            }
            out.append(c);
        }
        return out.toString();
    }

    private static String methodBody(String source, String signaturePattern) {
        String code = stripComments(source);
        String blank = eraseLiterals(code);
        Matcher matcher = Pattern.compile(signaturePattern).matcher(blank);
        if (!matcher.find()) {
            return null;
        }
        int open = blank.indexOf('{', matcher.end());
        if (open < 0) {
            return null;
        }
        int depth = 0;
        for (int i = open; i < blank.length(); i++) {
            char c = blank.charAt(i);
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
}
