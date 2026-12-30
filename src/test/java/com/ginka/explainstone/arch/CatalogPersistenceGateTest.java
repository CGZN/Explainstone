package com.ginka.explainstone.arch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * U50 批次 3：**持久化与禁写门禁只住在新类 CatalogPersistence 一处**（决策 DK）。
 *
 * <p>批次 3 把启动读盘编排 / 重置 / 写回闸拆进 CatalogPersistence；CatalogStore 只保留对外 /
 * 包级入口做一行转发。以后谁把读盘编排、写入放行或重置逻辑再写回 CatalogStore，这里会红。
 *
 * <p>批次 6 已把持久化静态字段收进 CatalogPersistence：CatalogStore 不再声明这些字段，
 * 这里守住字段只归持久化拥有者，别再写回旧类。
 */
public class CatalogPersistenceGateTest {

    private static final File SRC = SourceTree.mainJava();
    private static final String SERVER = "com/ginka/explainstone/server/";
    private static final String STORE = SERVER + "CatalogStore.java";
    private static final String PERSISTENCE = SERVER + "CatalogPersistence.java";

    @Test
    public void persistenceStateMachineLivesOnlyInCatalogPersistenceAndStoreForwards() throws IOException {
        Map<String, String> sources = sources();
        String[] patterns = {
            "\\bIndexLedger\\.LoadResult\\s+prepareLoad\\s*\\(",
            "\\bboolean\\s+reportLoad\\s*\\(",
            "\\bvoid\\s+wakeSubsystems\\s*\\(",
            "\\bboolean\\s+writesBlocked\\s*\\(",
            "\\bvoid\\s+adoptBaseline\\s*\\("
        };
        for (String pattern : patterns) {
            Pattern compiled = Pattern.compile(pattern);
            Set<String> declaring = new TreeSet<String>();
            for (Map.Entry<String, String> file : sources.entrySet()) {
                if (!file.getKey().startsWith(SERVER)) {
                    continue;
                }
                if (compiled.matcher(stripComments(file.getValue())).find()) {
                    declaring.add(file.getKey());
                }
            }
            Set<String> expected = new TreeSet<String>();
            expected.add(PERSISTENCE);
            assertEquals("持久化状态机只允许在 CatalogPersistence 声明（" + pattern + "），实际=" + declaring,
                expected, declaring);
        }

        String store = stripComments(sources.get(STORE));
        String persistence = stripComments(sources.get(PERSISTENCE));
        String adoption = stripComments(sources.get(SERVER + "CatalogAdoption.java"));
        assertTrue("CatalogPersistence 应存在", persistence.contains("final class CatalogPersistence"));
        assertTrue("基线丢失判据应住在 CatalogPersistence",
            persistence.contains("private static boolean baselineLost(WriteQueue.Kind kind)"));
        for (String call : Arrays.asList(
            "CatalogPersistence.bootstrap()",
            "CatalogPersistence.isTrusted()",
            "CatalogPersistence.writesAllowed()",
            "CatalogPersistence.isTrustedForScan()",
            "CatalogPersistence.isIndexMissingRead()",
            "CatalogPersistence.indexMissing()",
            "CatalogPersistence.reset()",
            "CatalogPersistence.flushDeferred()",
            "CatalogPersistence.saveIndexDeferred()",
            "CatalogPersistence.saveHistoryDeferred()",
            "CatalogPersistence.saveIndexNow()",
            "CatalogPersistence.saveHistoryNow()",
            "CatalogPersistence.saveDeletedNow()",
            "CatalogPersistence.takeDirty()")) {
            assertTrue("CatalogStore 应保留持久化入口转发：" + call, store.contains(call));
        }
        assertTrue("认领基线应经 CatalogPersistence.adoptBaseline(", store.contains("CatalogPersistence.adoptBaseline(")
            || adoption.contains("CatalogPersistence.adoptBaseline("));
        for (String internal : Arrays.asList(
            "WriteQueue.flushAndWait(",
            "WriteQueue.resetEpoch(",
            "WriteQueue.noteBaseline(",
            "WriteQueue.compactQueued(",
            "WriteQueue.rebuildNeeded(",
            "IndexLedger.put(true)",
            "IndexLedger.put(false)",
            "DeletedLedger.put(false)",
            "HistoryLog.put(false)",
            "Log.error(\"catalog write blocked",
            "Log.error(\"catalog index lost",
            "Log.error(\"catalog unreadable",
            "Log.info(\"catalog dir=")) {
            assertFalse("持久化实现不该再留在 CatalogStore：" + internal, store.contains(internal));
        }
    }

    @Test
    public void persistenceFieldsLiveInCatalogPersistenceAfterBatchSix() throws IOException {
        Map<String, String> sources = sources();
        String store = stripComments(sources.get(STORE));
        String persistence = stripComments(sources.get(PERSISTENCE));
        for (String field : Arrays.asList(
            "versionBeforeReset", "nextLoadAttempt", "blockedLogged", "unreadableLogged",
            "indexMissingLogged", "indexSaveDeferred", "historySaveDeferred",
            "deletedSaveDeferred", "dirty", "MAX_DELTA_ROWS")) {
            Pattern declared = Pattern.compile(
                "\\bstatic\\s+(?:final\\s+|volatile\\s+)*[A-Za-z0-9_.<>\\[\\], ]+\\s+" + field + "\\b");
            assertTrue("持久化状态字段批次 6 起应住在 CatalogPersistence：" + field,
                declared.matcher(persistence).find());
            assertFalse("CatalogStore 不该再声明持久化状态字段：" + field,
                declared.matcher(store).find());
        }
        for (String constant : Arrays.asList("LOAD_RETRY_MS", "FLUSH_TIMEOUT_MS")) {
            assertFalse("旧类不该再声明已随实现搬走的常量：" + constant,
                Pattern.compile("\\bstatic\\s+final\\s+long\\s+" + constant + "\\b").matcher(store).find());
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

    /** 去掉注释，只按代码文本判（文档里提到方法名不算声明）。保留字符串字面量。 */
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
                    i++;
                } else if (c == '\n') {
                    out.append('\n');
                }
                continue;
            }
            if (line) {
                if (c == '\n') {
                    line = false;
                    out.append('\n');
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
                i++;
                continue;
            }
            if (c == '/' && n == '/') {
                line = true;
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
}
