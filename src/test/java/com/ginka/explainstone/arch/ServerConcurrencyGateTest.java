package com.ginka.explainstone.arch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * U53 第 1 批（决策 DN）：**锁内只做内存、长 IO 在锁外、锁序不反向、tick 入口不直接碰盘**。
 *
 * <p>只读源码文本，不加载类。检查四件事：
 * <ol>
 *   <li>`CatalogStore` 门面不再有 `synchronized` 方法修饰（类锁只包内存小块，显式写在方法里）；</li>
 *   <li>目录族、投放口与写队列里所有 `synchronized` 区块 / 方法体内不出现文件 IO 调用；</li>
 *   <li>锁序按 DN 固定为 `UploadStore → AudioStore → CatalogStore → DropStore → WriteQueue.LOCK →
 *       StoreFiles.COPY_LOCK`：内层锁的块里不反向调用外层锁的类；</li>
 *   <li>`CatalogTicker` 的 tick 入口不直接做文件 IO，生产入口（管理命令下架、启动清扫）走异步形态。</li>
 * </ol>
 */
public class ServerConcurrencyGateTest {

    private static final File SRC = SourceTree.mainJava();
    private static final String SERVER = "com/ginka/explainstone/server/";
    private static final String STORE = SERVER + "CatalogStore.java";
    private static final String TICKER = SERVER + "CatalogTicker.java";
    private static final String ADMIN = SERVER + "AdminService.java";
    private static final String MOD = "com/ginka/explainstone/Explainstone.java";

    private static final String[] LOCKED_CLASSES = {
        "CatalogStore.java",
        "CatalogPersistence.java",
        "CatalogScanner.java",
        "CatalogRegistry.java",
        "CatalogAdmission.java",
        "CatalogAdoption.java",
        "CatalogMediaProbe.java",
        "DropStore.java",
        "DropUsage.java",
        "DropEviction.java",
        "DropPurge.java",
        "WriteQueue.java",
        "ServerSessionEpoch.java",
        "UploadStore.java",
        "UploadIoQueue.java",
        "AudioStore.java",
        "AudioReadQueue.java",
        "ServerSettings.java"
    };

    /** 同步区块内不允许出现的文件 IO 调用（注释与字符串先被清空，只看代码）。 */
    private static final String[] IO_TOKENS = {
        "listFiles(",
        ".list(",
        ".isFile(",
        ".isDirectory(",
        ".exists(",
        ".length(",
        ".lastModified(",
        ".mkdirs(",
        ".delete(",
        ".renameTo(",
        ".createNewFile(",
        ".setLastModified(",
        "commitTemp(",
        "writeTemp(",
        "readAttributes(",
        "OggDuration.",
        "OggCodec.",
        "StoreFiles.copy(",
        "StoreFiles.sweep(",
        "StoreFiles.settle(",
        "StoreFiles.canonical(",
        "StoreFiles.dir(",
        "StoreFiles.countEntities(",
        "CatalogScan.inspect(",
        "CatalogIndex.file(",
        "flushAndWait(",
        "flushDeferred()",
        "loadFrom("
    };

    private static final String[] IO_REGEX = {
        "\\bFiles\\.",
        "\\bNdjson\\."
    };

    @Test
    public void storeFacadeHasNoSynchronizedMethodsAndForwardsAsyncDelete() throws IOException {
        Map<String, String> sources = sources();
        String code = codeOnly(sources.get(STORE));
        assertFalse("CatalogStore 门面不得再有 synchronized 方法修饰（类锁只包显式内存小块）",
            Pattern.compile("\\bsynchronized\\b(?!\\s*\\()").matcher(code).find());
        assertTrue("CatalogStore 应转发异步下架入口",
            code.contains("CatalogRegistry.deleteTrackAsync("));
        assertTrue("CatalogStore 应转发下架结果应用入口",
            code.contains("CatalogRegistry.applyDeletes()"));
    }

    @Test
    public void synchronizedSectionsDoNoDiskIo() throws IOException {
        Map<String, String> sources = sources();
        List<String> violations = new ArrayList<String>();
        for (String name : LOCKED_CLASSES) {
            String source = sources.get(SERVER + name);
            assertTrue("缺少源码：" + SERVER + name, source != null);
            for (String[] block : synchronizedBlocks(codeOnly(source))) {
                List<String> hits = ioHits(block[2]);
                if (!hits.isEmpty()) {
                    violations.add(name + ":" + block[0] + " (" + block[1] + ") " + hits);
                }
            }
        }
        assertEquals("同步区块 / 同步方法内不得有文件 IO（决策 DN：长 IO 移到锁外）：" + violations,
            new ArrayList<String>(), violations);
    }

    @Test
    public void lockOrderIsNeverReversed() throws IOException {
        Map<String, String> sources = sources();
        List<String> violations = new ArrayList<String>();
        for (String name : LOCKED_CLASSES) {
            String source = sources.get(SERVER + name);
            for (String[] block : synchronizedBlocks(codeOnly(source))) {
                String lock = block[1];
                String body = block[2];
                String where = name + ":" + block[0] + " (" + lock + ") ";
                if ("DropStore.java".equals(name)) {
                    if (Pattern.compile("\\bCatalog").matcher(body).find()
                        || body.contains("UploadStore.") || body.contains("AudioStore.")) {
                        violations.add(where + "DropStore 锁内反向调用外层锁（Catalog / UploadStore / AudioStore）");
                    }
                } else if ("WriteQueue.java".equals(name)) {
                    if (Pattern.compile("\\bCatalog").matcher(body).find()
                        || body.contains("DropStore.") || body.contains("UploadStore.")
                        || body.contains("AudioStore.")) {
                        violations.add(where + "WriteQueue.LOCK 内反向调用外层锁（Catalog / DropStore / UploadStore / AudioStore）");
                    }
                } else if (lock.contains("CatalogStore")) {
                    if (body.contains("UploadStore.") || body.contains("AudioStore.")) {
                        violations.add(where + "CatalogStore 锁内反向调用外层锁（UploadStore / AudioStore）");
                    }
                }
            }
        }
        assertEquals("锁序不得反向（DN 总锁序 UploadStore → AudioStore → CatalogStore → DropStore → WriteQueue.LOCK → StoreFiles.COPY_LOCK）："
                + violations, new ArrayList<String>(), violations);
    }

    @Test
    public void dropUsageAndPurgeAreNotSynchronized() throws IOException {
        Map<String, String> sources = sources();
        String code = codeOnly(sources.get(SERVER + "DropStore.java"));
        Pattern pattern = Pattern.compile(
            "\\bsynchronized\\s+(?:[A-Za-z_][\\w<>\\[\\],\\s]*\\s+)?(usage|rejectUsage|purge|purgeBody)\\s*\\(");
        assertFalse("DropStore.usage / rejectUsage / purge / purgeBody 不得再整方法加锁（目录统计与删除移出类锁）",
            pattern.matcher(code).find());
    }

    @Test
    public void tickEntryDoesNoDirectFileIo() throws IOException {
        Map<String, String> sources = sources();
        String ticker = codeOnly(sources.get(TICKER));
        List<String> hits = new ArrayList<String>();
        for (String token : IO_TOKENS) {
            // flushDeferred 只把攒着的增量编成内存字节交写队列（写盘在 explainstone-writer），不算直接文件 IO
            if ("flushDeferred()".equals(token)) {
                continue;
            }
            if (ticker.contains(token)) {
                hits.add(token);
            }
        }
        for (String regex : IO_REGEX) {
            if (Pattern.compile(regex).matcher(ticker).find()) {
                hits.add(regex);
            }
        }
        if (ticker.contains("new File(")) {
            hits.add("new File(");
        }
        assertEquals("CatalogTicker 的 tick 入口不得直接做文件 IO：" + hits,
            new ArrayList<String>(), hits);
        assertTrue("tick 应包含应用异步下架结果的步骤", ticker.contains("CatalogStore.applyDeletes()"));
    }

    @Test
    public void productionEntryPointsUseAsyncForms() throws IOException {
        Map<String, String> sources = sources();
        String admin = codeOnly(sources.get(ADMIN));
        assertTrue("管理命令下架应走异步入口 CatalogStore.deleteTrackAsync",
            admin.contains("CatalogStore.deleteTrackAsync("));
        assertFalse("管理命令下架不得再同步调用 CatalogStore.deleteTrack(",
            admin.contains("CatalogStore.deleteTrack("));

        String mod = codeOnly(sources.get(MOD));
        assertTrue("启动清扫应投递后台任务 CatalogStore.sweepOrphansAsync",
            mod.contains("CatalogStore.sweepOrphansAsync("));
        assertFalse("启动清扫不得再同步调用 CatalogStore.sweepOrphans",
            mod.contains("CatalogStore.sweepOrphans("));
    }

    @Test
    public void sessionEpochIsSingleAndResetEntrancesAdvanceIt() throws IOException {
        Map<String, String> sources = sources();
        String epoch = codeOnly(sources.get(SERVER + "ServerSessionEpoch.java"));
        assertTrue("统一会话代次应提供 current / advance / isCurrent",
            epoch.contains("final class ServerSessionEpoch")
                && epoch.contains("int current(") && epoch.contains("int advance(")
                && epoch.contains("boolean isCurrent("));
        String serverState = codeOnly(sources.get(SERVER + "ServerState.java"));
        assertTrue("ServerState.reset 入口应推进统一代次",
            serverState.contains("ServerSessionEpoch.advance()"));
        String persistence = codeOnly(sources.get(SERVER + "CatalogPersistence.java"));
        assertTrue("CatalogPersistence.reset 入口应推进统一代次",
            persistence.contains("ServerSessionEpoch.advance()"));
        Pattern scattered = Pattern.compile(
            "\\b(int|long)\\s+(durationEpoch|codecEpoch|scanEpoch|storeAdoptEpoch|cacheAdoptEpoch|uploadEpoch|purgeEpoch|deleteEpoch|restoreEpoch|sweepEpoch)\\b");
        for (String name : LOCKED_CLASSES) {
            String code = codeOnly(sources.get(SERVER + name));
            assertTrue("源码应存在：" + name, code != null);
            assertFalse("不得再声明分散的代次字段（统一由 ServerSessionEpoch 承载）：" + name,
                scattered.matcher(code).find());
        }
        List<String> callers = new ArrayList<String>();
        for (Map.Entry<String, String> e : sources.entrySet()) {
            if (e.getKey().startsWith(SERVER) && codeOnly(e.getValue())
                .contains("ServerSessionEpoch.advance()")) {
                callers.add(e.getKey().substring(SERVER.length()));
            }
        }
        assertEquals("推进统一代次的入口只应有 ServerState / CatalogPersistence / WriteQueue.resetEpoch（其余子系统重置只清状态）："
                + callers,
            Arrays.asList("CatalogPersistence.java", "ServerState.java", "WriteQueue.java"), callers);
    }

    @Test
    public void uploadIoQueueIsSingleNamedAndUploadStoreRoutesIoThroughIt() throws IOException {
        Map<String, String> sources = sources();
        String queueRaw = sources.get(SERVER + "UploadIoQueue.java");
        assertTrue("缺少源码：" + SERVER + "UploadIoQueue.java", queueRaw != null);
        String queue = codeOnly(queueRaw);
        assertTrue("上传 IO 队列应使用单线程固定名 explainstone-upload-io（Threads.single）",
            queue.contains("Threads.single(") && queueRaw.contains("explainstone-upload-io"));
        assertTrue("上传 IO 队列应提供提交入口", queue.contains("static void submit("));
        String upload = codeOnly(sources.get(SERVER + "UploadStore.java"));
        assertFalse("UploadStore 不得再保留旧的单线程收尾执行器字段 FINALIZER",
            upload.contains("FINALIZER"));
        assertTrue("UploadStore 的上传后台任务应经 UploadIoQueue.submit 提交",
            upload.contains("UploadIoQueue.submit("));
    }

    @Test
    public void audioReadQueueIsSingleNamedAndAudioStoreRoutesThroughIt() throws IOException {
        Map<String, String> sources = sources();
        String queueRaw = sources.get(SERVER + "AudioReadQueue.java");
        assertTrue("缺少源码：" + SERVER + "AudioReadQueue.java", queueRaw != null);
        String queue = codeOnly(queueRaw);
        assertTrue("下载读队列应使用单线程固定名 explainstone-audio-read（Threads.single）",
            queue.contains("Threads.single(") && queueRaw.contains("explainstone-audio-read"));
        assertTrue("下载读队列应提供提交入口", queue.contains("static void submit("));
        String audio = codeOnly(sources.get(SERVER + "AudioStore.java"));
        assertTrue("AudioStore 的分片读取应经 AudioReadQueue.submit 提交",
            audio.contains("AudioReadQueue.submit("));
        assertTrue("下载任务应携带提交时的会话代次并在读盘 / 回包前复核",
            audio.contains("ServerSessionEpoch.current()") && audio.contains("ServerSessionEpoch.isCurrent("));
        assertFalse("AudioStore 不得再保留 synchronized 方法（句柄与缓存只归读线程；入口只入队）",
            Pattern.compile("\\bsynchronized\\b(?!\\s*\\()").matcher(audio).find());
        assertTrue("AudioStore 应保留测试回执口子 ReplySink",
            audio.contains("interface ReplySink") && audio.contains("setReplySinkForTest("));
    }

    @Test
    public void settingsLoadIsAsyncAndAppliedFromTick() throws IOException {
        Map<String, String> sources = sources();
        String settingsRaw = sources.get(SERVER + "ServerSettings.java");
        assertTrue("缺少源码：" + SERVER + "ServerSettings.java", settingsRaw != null);
        String settings = codeOnly(settingsRaw);
        assertTrue("设置加载应使用单线程固定名 explainstone-settings（Threads.single）",
            settings.contains("Threads.single(") && settingsRaw.contains("explainstone-settings"));
        assertTrue("ServerSettings 应提供异步加载入口 loadAsync",
            settings.contains("public static void loadAsync("));
        assertTrue("ServerSettings 应提供主线程应用入口 applyLoaded",
            settings.contains("static void applyLoaded("));
        assertTrue("设置加载结果应用前应复核会话代次",
            settings.contains("ServerSessionEpoch.isCurrent("));
        assertFalse("ServerSettings 的 getter 与重置入口不得再整方法加锁（加载前只读默认值）",
            Pattern.compile("\\bsynchronized\\b(?!\\s*\\()").matcher(settings).find());

        String mod = codeOnly(sources.get(MOD));
        assertTrue("启动时应异步加载设置（ServerSettings.loadAsync）",
            mod.contains("ServerSettings.loadAsync()"));
        String ticker = codeOnly(sources.get(TICKER));
        assertTrue("tick 应应用后台加载的设置（ServerSettings.applyLoaded）",
            ticker.contains("ServerSettings.applyLoaded()"));
        assertTrue("启动清扫应只投递异步入口 sweepOrphansAsync（带会话代次）",
            mod.contains("CatalogStore.sweepOrphansAsync(") && !mod.contains("CatalogStore.sweepOrphans("));
        String registry = codeOnly(sources.get(SERVER + "CatalogRegistry.java"));
        assertTrue("孤儿清扫应在后台任务开始前复核会话代次",
            registry.contains("SWEEP_EXECUTOR") && registry.contains("ServerSessionEpoch.isCurrent(epoch)"));
    }

    private static List<String> ioHits(String code) {
        List<String> hits = new ArrayList<String>();
        for (String token : IO_TOKENS) {
            if (code.contains(token)) {
                hits.add(token);
            }
        }
        for (String regex : IO_REGEX) {
            if (Pattern.compile(regex).matcher(code).find()) {
                hits.add(regex);
            }
        }
        return hits;
    }

    /**
     * 提取所有 synchronized 区块与 synchronized 方法体：返回 [行号, 锁名或 method, 方法体]。
     * 传入的源码必须已经清空注释与字符串（避免文档里的词命中）。
     */
    private static List<String[]> synchronizedBlocks(String code) {
        List<String[]> out = new ArrayList<String[]>();
        int from = 0;
        while (true) {
            int idx = code.indexOf("synchronized", from);
            if (idx < 0) {
                break;
            }
            from = idx + 1;
            if (idx > 0 && Character.isJavaIdentifierPart(code.charAt(idx - 1))) {
                continue;
            }
            int j = idx + "synchronized".length();
            while (j < code.length() && Character.isWhitespace(code.charAt(j))) {
                j++;
            }
            String lock = "method";
            if (j < code.length() && code.charAt(j) == '(') {
                int depth = 1;
                int start = j + 1;
                j++;
                while (j < code.length() && depth > 0) {
                    char c = code.charAt(j);
                    if (c == '(') {
                        depth++;
                    } else if (c == ')') {
                        depth--;
                    }
                    j++;
                }
                lock = code.substring(start, Math.max(start, j - 1)).trim();
            }
            while (j < code.length() && code.charAt(j) != '{') {
                j++;
            }
            if (j >= code.length()) {
                break;
            }
            int depth = 1;
            int bodyStart = j + 1;
            j++;
            while (j < code.length() && depth > 0) {
                char c = code.charAt(j);
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                }
                j++;
            }
            int line = 1;
            for (int k = 0; k < idx; k++) {
                if (code.charAt(k) == '\n') {
                    line++;
                }
            }
            out.add(new String[] {
                String.valueOf(line), lock, code.substring(bodyStart, Math.max(bodyStart, j - 1))
            });
            from = j;
        }
        return out;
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

    /** 清空注释与字符串 / 字符字面量的内容，只保留代码骨架（换行保留，行号仍可算）。 */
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
