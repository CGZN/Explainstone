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
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * 决策 DO 第 3 批的源码门禁：{@code ClientSetup.init} 只把索引文件路径异步交给
 * {@code LocalMusicIndex.setIndexFile}，不在主线程 / 初始化里做任何索引文件 IO；
 * 索引身份与哈希队列也不随 {@code ClientThreads.reset()} / {@code Uploader.reset()} 清空。
 *
 * <p>读源码文本判定（不反射、不加载类），方法体按花括号配对提取，并先剥掉注释与字符串字面量
 * 的干扰。
 */
public class LocalIndexGateTest {

    private static final File SRC = SourceTree.mainJava();
    private static final String CLIENT = "com/ginka/explainstone/client/";
    private static final String INDEX = CLIENT + "LocalMusicIndex.java";
    private static final String STORE = CLIENT + "LocalIndexStore.java";

    @Test
    public void clientSetupInitOnlyPassesAsyncIndexPath() throws IOException {
        String source = read("com/ginka/explainstone/client/ClientSetup.java");
        String init = methodBody(source, "static\\s+void\\s+init\\s*\\(\\s*File\\s+configDir\\s*\\)");
        assertNotNull("找不到 ClientSetup.init", init);

        assertEquals("init 只允许传一次索引路径",
            1, occurrences(init, "LocalMusicIndex.setIndexFile("));
        String compact = init.replaceAll("\\s+", "");
        assertTrue("init 必须把约定的 local-index.ndjson 路径交给 setIndexFile，实际=" + compact,
            compact.contains("LocalMusicIndex.setIndexFile(newFile(modDir,\"local-index.ndjson\"));"));

        String[] forbidden = {
            "LocalIndexStore", "LocalIndexCodec", "LocalIndexHashQueue", "Hasher",
            "Files.", "Paths.", "FileInputStream", "FileOutputStream", "FileReader",
            "FileWriter", "RandomAccessFile", "readAllBytes", "Thread.sleep",
        };
        for (String token : forbidden) {
            assertFalse("ClientSetup.init 不得做索引文件 IO / 阻塞等待，发现：" + token,
                init.contains(token));
        }

        String whole = stripComments(source);
        assertFalse("ClientSetup 不直接接触存储层", whole.contains("LocalIndexStore"));
        assertFalse("ClientSetup 不直接做索引编解码", whole.contains("LocalIndexCodec"));
    }

    @Test
    public void clientThreadsAndUploaderResetDoNotClearLocalIndex() throws IOException {
        String clientThreads = methodBody(
            read("com/ginka/explainstone/client/ClientThreads.java"),
            "static\\s+void\\s+reset\\s*\\(\\s*\\)");
        assertNotNull("找不到 ClientThreads.reset", clientThreads);
        assertFalse("ClientThreads.reset 不得清空本地音频索引",
            clientThreads.contains("LocalMusicIndex"));
        assertFalse("ClientThreads.reset 不得接触索引存储",
            clientThreads.contains("LocalIndexStore"));
        assertFalse("ClientThreads.reset 不得清空哈希队列",
            clientThreads.contains("LocalIndexHashQueue"));

        String uploader = methodBody(
            read("com/ginka/explainstone/client/Uploader.java"),
            "static\\s+void\\s+reset\\s*\\(\\s*\\)");
        assertNotNull("找不到 Uploader.reset", uploader);
        assertFalse("Uploader.reset 不得清空本地音频索引",
            uploader.contains("LocalMusicIndex"));
        assertFalse("Uploader.reset 不得接触索引存储",
            uploader.contains("LocalIndexStore"));
        assertFalse("Uploader.reset 不得调用索引重置",
            uploader.contains("resetForTest"));
    }

    @Test
    public void hashThreadNameIsPinnedAndIndexDoesNoFileIoHere() throws IOException {
        String index = stripComments(
            read("com/ginka/explainstone/client/LocalMusicIndex.java"));
        assertTrue("预哈希线程名固定为 explainstone-local-index-hash",
            index.contains("\"explainstone-local-index-hash\""));
        assertTrue("预哈希走单线程执行器",
            index.contains("newSingleThreadScheduledExecutor"));

        String[] forbidden = {
            "LocalIndexCodec", "java.nio.file.Files", "Files.", "FileInputStream",
            "FileOutputStream", "FileReader", "FileWriter", "RandomAccessFile",
            "readAllBytes",
        };
        for (String token : forbidden) {
            assertFalse("LocalMusicIndex 只读内存 / 文件属性，不直接读写索引文件，发现：" + token,
                index.contains(token));
        }
    }

    @Test
    public void indexFileIoOnlyInLocalIndexStore() throws IOException {
        Map<String, String> sources = sources();
        // 1) 索引文件名只在 ClientSetup 出现一次（只把路径交给索引层）
        List<String> nameHits = filesContaining(sources, "local-index.ndjson");
        assertEquals("local-index.ndjson 路径只允许在 ClientSetup 出现",
            Collections.singletonList(CLIENT + "ClientSetup.java"), nameHits);
        String setup = stripComments(sources.get(CLIENT + "ClientSetup.java"));
        assertEquals("ClientSetup 只传一次索引路径",
            1, occurrences(setup, "local-index.ndjson"));

        // 2) 编解码只由 LocalIndexStore 调用（其他客户端类不直接碰文件格式）
        List<String> codecHits = new ArrayList<String>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            if ("com/ginka/explainstone/logic/LocalIndexCodec.java".equals(entry.getKey())) {
                continue;
            }
            if (codeOnly(entry.getValue()).contains("LocalIndexCodec")) {
                codecHits.add(entry.getKey());
            }
        }
        assertEquals("LocalIndexCodec 只允许 LocalIndexStore 调用",
            Collections.singletonList(STORE), codecHits);

        // 3) client 包内不得用 java.nio.file.Files：索引读写与原子替换只在 LocalIndexStore
        List<String> filesHits = new ArrayList<String>();
        List<String> moveHits = new ArrayList<String>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            if (!entry.getKey().startsWith(CLIENT)) {
                continue;
            }
            String code = codeOnly(entry.getValue());
            if (Pattern.compile("\\bFiles\\.").matcher(code).find()) {
                filesHits.add(entry.getKey());
            }
            if (Pattern.compile("\\bFiles\\.move\\s*\\(").matcher(code).find()) {
                moveHits.add(entry.getKey());
            }
        }
        assertEquals("client 包内 Files.* 只允许出现在 LocalIndexStore",
            Collections.singletonList(STORE), filesHits);
        assertEquals("client 包内 Files.move 只允许出现在 LocalIndexStore",
            Collections.singletonList(STORE), moveHits);

        String store = codeOnly(sources.get(STORE));
        assertTrue("LocalIndexStore 必须读索引文件", store.contains("Files.readAllBytes("));
        assertTrue("LocalIndexStore 必须写临时文件", store.contains("Files.write("));
        assertTrue("LocalIndexStore 必须做原子替换", store.contains("Files.move("));
        assertTrue("LocalIndexStore 先尝试 ATOMIC_MOVE 再回退 REPLACE_EXISTING",
            store.contains("StandardCopyOption.ATOMIC_MOVE")
                && store.contains("StandardCopyOption.REPLACE_EXISTING"));
    }

    @Test
    public void scanHashGuiAndUploadCallbacksDoNoIndexFileIo() throws IOException {
        String index = read(INDEX);
        String scanMusic = methodBody(index,
            "private\\s+static\\s+void\\s+scanMusic\\s*\\(\\s*\\)");
        String scanReject = methodBody(index,
            "private\\s+static\\s+void\\s+scanReject\\s*\\(\\s*\\)");
        String hashOne = methodBody(index,
            "private\\s+static\\s+void\\s+hashOne\\s*\\(\\s*String\\s+name\\s*,\\s*long\\s+generation\\s*\\)");
        String drainHashes = methodBody(index,
            "private\\s+static\\s+void\\s+drainHashes\\s*\\(\\s*long\\s+generation\\s*\\)");
        assertNotNull("找不到 LocalMusicIndex.scanMusic", scanMusic);
        assertNotNull("找不到 LocalMusicIndex.scanReject", scanReject);
        assertNotNull("找不到 LocalMusicIndex.hashOne", hashOne);
        assertNotNull("找不到 LocalMusicIndex.drainHashes", drainHashes);

        String[] forbidden = {
            "LocalIndexCodec", "Files.", "local-index.ndjson", "FileInputStream",
            "FileOutputStream", "FileReader", "FileWriter", "RandomAccessFile", "readAllBytes",
        };
        assertNoTokens("扫描 scanMusic 不得做索引文件 IO", scanMusic, forbidden);
        assertNoTokens("扫描 scanReject 不得做索引文件 IO", scanReject, forbidden);
        assertNoTokens("预哈希 hashOne 不得做索引文件 IO", hashOne, forbidden);
        assertNoTokens("预哈希 drainHashes 不得做索引文件 IO", drainHashes, forbidden);

        // GUI 只读 LocalMusicIndex 快照，不碰存储层 / 索引文件 / 编解码
        String gui = stripComments(read(CLIENT + "gui/UploadScreen.java"));
        assertNoTokens("上传界面不得做索引文件 IO", gui, new String[] {
            "LocalIndexStore", "LocalIndexCodec", "Files.", "local-index.ndjson",
            "FileInputStream", "FileOutputStream", "FileReader", "FileWriter",
            "RandomAccessFile", "readAllBytes",
        });
        assertTrue("上传界面只通过 LocalMusicIndex 读快照并请求刷新",
            gui.contains("LocalMusicIndex.entries()")
                && gui.contains("LocalMusicIndex.requestRefresh("));

        // 上传回调（哈希回写 / 回执记账 / 失败记账）只调索引接口，不直接做索引文件 IO
        String uploader = read(CLIENT + "Uploader.java");
        String prepare = methodBody(uploader,
            "private\\s+static\\s+void\\s+prepare\\s*\\(\\s*final\\s+Job\\s+fresh\\s*,\\s*TrackId\\s+knownId\\s*\\)");
        String onChecked = methodBody(uploader,
            "private\\s+static\\s+void\\s+onChecked\\s*\\(\\s*Job\\s+fresh\\s*\\)");
        String onReply = methodBody(uploader,
            "public\\s+static\\s+void\\s+onReply\\s*\\(\\s*PacketUploadReply\\s+message\\s*\\)");
        String failMethod = methodBody(uploader,
            "private\\s+static\\s+void\\s+fail\\s*\\(\\s*Job\\s+current\\s*,\\s*String\\s+reason\\s*,\\s*String\\s+indexFailure\\s*\\)");
        assertNotNull("找不到 Uploader.prepare", prepare);
        assertNotNull("找不到 Uploader.onChecked", onChecked);
        assertNotNull("找不到 Uploader.onReply", onReply);
        assertNotNull("找不到 Uploader.fail(Job,String,String)", failMethod);
        String[] uploaderForbidden = {
            "LocalIndexStore", "LocalIndexCodec", "Files.", "local-index.ndjson",
            "FileInputStream", "FileOutputStream", "FileReader", "FileWriter",
            "RandomAccessFile", "readAllBytes",
        };
        assertNoTokens("Uploader.prepare 不得做索引文件 IO", prepare, uploaderForbidden);
        assertNoTokens("Uploader.onChecked 不得做索引文件 IO", onChecked, uploaderForbidden);
        assertNoTokens("Uploader.onReply 不得做索引文件 IO", onReply, uploaderForbidden);
        assertNoTokens("Uploader.fail 不得做索引文件 IO", failMethod, uploaderForbidden);

        // 目录 / 删除镜像 / 自动上传入口只说 LocalMusicIndex 接口，不碰存储层
        String[] wiring = {
            "ClientCatalog.java", "DeletedMirror.java", "AutoUploader.java",
        };
        for (String name : wiring) {
            String source = stripComments(read(CLIENT + name));
            assertNoTokens(name + " 不得做索引文件 IO", source, new String[] {
                "LocalIndexStore", "LocalIndexCodec", "Files.", "local-index.ndjson",
                "FileInputStream", "FileOutputStream", "FileReader", "FileWriter",
                "RandomAccessFile", "readAllBytes",
            });
        }
        assertTrue("ClientCatalog 对账必须走 LocalMusicIndex.onCatalog",
            stripComments(read(CLIENT + "ClientCatalog.java"))
                .contains("LocalMusicIndex.onCatalog("));
        assertTrue("DeletedMirror 必须调 LocalMusicIndex.onDeletedMirror",
            stripComments(read(CLIENT + "DeletedMirror.java"))
                .contains("LocalMusicIndex.onDeletedMirror("));
        // ClientSetup 只允许传约定的索引文件名（上面已钉住唯一一处），其余索引 IO 一律不许
        assertNoTokens("ClientSetup 不得做索引文件 IO",
            stripComments(read(CLIENT + "ClientSetup.java")), new String[] {
                "LocalIndexStore", "LocalIndexCodec", "Files.",
                "FileInputStream", "FileOutputStream", "FileReader", "FileWriter",
                "RandomAccessFile", "readAllBytes",
            });
    }

    @Test
    public void hashAndWriteThreadNamesArePinned() throws IOException {
        Map<String, String> sources = sources();
        String index = stripComments(sources.get(INDEX));
        assertTrue("预哈希线程名固定为 explainstone-local-index-hash",
            index.contains("\"explainstone-local-index-hash\""));
        assertTrue("预哈希走固定命名的单线程定时执行器",
            Pattern.compile("Executors\\s*\\.\\s*newSingleThreadScheduledExecutor\\s*\\(\\s*Threads\\s*\\.\\s*named\\s*\\(\\s*HASH_THREAD_NAME\\s*\\)\\s*\\)")
                .matcher(index).find());
        assertFalse("预哈希不得另起多线程池",
            Pattern.compile("new(Fixed|Cached)ThreadPool\\s*\\(").matcher(index).find());

        String store = stripComments(sources.get(STORE));
        assertTrue("写盘线程名固定为 explainstone-local-index-write",
            store.contains("\"explainstone-local-index-write\""));
        assertTrue("写盘走固定命名的单线程定时执行器",
            Pattern.compile("Executors\\s*\\.\\s*newSingleThreadScheduledExecutor\\s*\\(\\s*Threads\\s*\\.\\s*named\\s*\\(\\s*THREAD_NAME\\s*\\)\\s*\\)")
                .matcher(store).find());
        assertFalse("写盘不得另起多线程池",
            Pattern.compile("new(Fixed|Cached)ThreadPool\\s*\\(").matcher(store).find());

        assertEquals("预哈希线程名只允许出现在 LocalMusicIndex",
            Collections.singletonList(INDEX),
            filesContaining(sources, "\"explainstone-local-index-hash\""));
        assertEquals("写盘线程名只允许出现在 LocalIndexStore",
            Collections.singletonList(STORE),
            filesContaining(sources, "\"explainstone-local-index-write\""));
    }

    @Test
    public void indexSurvivesSessionResetsAndScopeSwitchesOnlySwitchLedger() throws IOException {
        String catalogReset = methodBody(
            read(CLIENT + "ClientCatalog.java"),
            "private\\s+static\\s+void\\s+reset\\s*\\(\\s*\\)");
        assertNotNull("找不到 ClientCatalog.reset", catalogReset);
        assertNoTokens("ClientCatalog.reset 不得清空本地音频索引", catalogReset,
            new String[] {"LocalMusicIndex", "LocalIndexStore", "LocalIndexCodec", "resetForTest"});
        String mirrorReset = methodBody(
            read(CLIENT + "DeletedMirror.java"),
            "public\\s+static\\s+void\\s+reset\\s*\\(\\s*\\)");
        assertNotNull("找不到 DeletedMirror.reset", mirrorReset);
        assertNoTokens("DeletedMirror.reset 不得清空本地音频索引", mirrorReset,
            new String[] {"LocalMusicIndex", "LocalIndexStore", "LocalIndexCodec", "resetForTest"});

        String setup = read(CLIENT + "ClientSetup.java");
        String ticker = methodBody(setup,
            "public\\s+void\\s+onClientTick\\s*\\(\\s*TickEvent\\.ClientTickEvent\\s+event\\s*\\)");
        assertNotNull("找不到 ClientSetup.Ticker.onClientTick", ticker);
        assertNoTokens("离开世界 / 换服时不得清空本地音频索引", ticker,
            new String[] {"resetForTest", "setIndexFile", "LocalIndexStore", "LocalIndexCodec"});
        assertEquals("Ticker 每次只切活动作用域",
            1, occurrences(ticker, "LocalMusicIndex.setActiveScope("));

        String scope = methodBody(read(INDEX),
            "public\\s+static\\s+void\\s+setActiveScope\\s*\\(\\s*String\\s+serverKey\\s*\\)");
        assertNotNull("找不到 LocalMusicIndex.setActiveScope", scope);
        assertNoTokens("切服只切活动账本，不得清空身份 / 关系 / 哈希队列", scope,
            new String[] {"HASH_QUEUE.clear", "new LocalAudioIndex", "LocalIndexStore",
                "indexGeneration", "resetForTest"});

        // 生产源码里除了定义处不得调用测试重置钩子，会话清理类也不得碰存储层
        Map<String, String> sources = sources();
        assertEquals("生产源码不得调用 resetForTest（定义处除外）",
            Collections.singletonList(INDEX), filesContaining(sources, "resetForTest"));
        String[] sessionClasses = {
            "ClientThreads.java", "Uploader.java", "ClientCatalog.java",
            "DeletedMirror.java", "ClientSetup.java",
        };
        for (String name : sessionClasses) {
            String code = codeOnly(sources.get(CLIENT + name));
            assertFalse(name + " 不得直接接触索引存储层", code.contains("LocalIndexStore"));
            assertFalse(name + " 不得关闭索引存储", code.contains(".shutdown()"));
        }
    }

    private static String read(String relative) throws IOException {
        File file = new File(SRC, relative);
        assertTrue("找不到源码：" + file.getAbsolutePath(), file.isFile());
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    /** 去掉注释（保留字符串字面量，长度与原源码一致），便于按原文匹配调用。 */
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

    /** 把字符串 / 字符字面量内容替换为空格（长度不变），避免其中的花括号干扰方法体配对。 */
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

    private static void assertNoTokens(String message, String text, String[] forbidden) {
        for (String token : forbidden) {
            assertFalse(message + "，发现：" + token, text.contains(token));
        }
    }

    private static List<String> filesContaining(Map<String, String> sources, String needle) {
        List<String> hits = new ArrayList<String>();
        for (Map.Entry<String, String> entry : sources.entrySet()) {
            if (stripComments(entry.getValue()).contains(needle)) {
                hits.add(entry.getKey());
            }
        }
        return hits;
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

    /** 清空注释与字符串 / 字符字面量的内容，只保留代码骨架（换行保留）。 */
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
}
