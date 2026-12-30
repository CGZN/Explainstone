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
 * U50 批次 5：**登记、删除、实体恢复、孤儿清扫与审计回写只住在新类 CatalogRegistry 一处**（决策 DK）。
 *
 * <p>批次 5 把哈希登记与上传收尾、单条下架、实体补拷贝、孤儿清扫和实体审计动作拆进
 * CatalogRegistry；CatalogStore 只保留对外 / 包级入口做一行转发与旧静态字段。以后谁把这些实现
 * 再写回 CatalogStore、或绕过新类另起一份恢复 / 清扫队列，这里会红。
 *
 * <p>批次 6 已把登记 / 删除 / 恢复 / 清扫字段与嵌套 Restored 收进 CatalogRegistry：
 * CatalogStore 不再声明这些字段，这里守住字段只归登记拥有者，别再写回旧类或另起一份。
 */
public class CatalogRegistryGateTest {

    private static final File SRC = SourceTree.mainJava();
    private static final String SERVER = "com/ginka/explainstone/server/";
    private static final String STORE = SERVER + "CatalogStore.java";
    private static final String REGISTRY = SERVER + "CatalogRegistry.java";
    private static final String PERSISTENCE = SERVER + "CatalogPersistence.java";
    private static final String SCANNER = SERVER + "CatalogScanner.java";

    @Test
    public void registryImplementationLivesOnlyInCatalogRegistryAndStoreForwards() throws IOException {
        Map<String, String> sources = sources();
        String[] patterns = {
            "\\bvoid\\s+applyHashed\\s*\\(",
            "\\bvoid\\s+register\\s*\\(\\s*String\\s+name,\\s*File\\s+source",
            "\\bboolean\\s+sourceMatchesSnapshot\\s*\\(",
            "\\bTrackCatalog\\.AddResult\\s+registerUploadedCore\\s*\\(",
            "\\blong\\s+durationOf\\s*\\(",
            "\\blong\\s+serverDurationOf\\s*\\(",
            "\\bCodec\\s+codecOf\\s*\\(",
            "\\bboolean\\s+sameContentOtherName\\s*\\(",
            "\\bvoid\\s+evictSameName\\s*\\(",
            "\\bvoid\\s+settleAdded\\s*\\(",
            "\\bvoid\\s+settleAlreadyPresent\\s*\\(",
            "\\bvoid\\s+forgetDeleted\\s*\\(",
            "\\bvoid\\s+markDeleted\\s*\\(",
            "\\bvoid\\s+bumpDeletedVersion\\s*\\(",
            "\\bvoid\\s+droppedLog\\s*\\(",
            "\\bCatalogStore\\.DeleteResult\\s+deleteTrack\\s*\\(",
            "\\bRemoval\\s+removeFiles\\s*\\(",
            "\\bvoid\\s+dropEntry\\s*\\(",
            "\\bboolean\\s+dropEntity\\s*\\(",
            "\\bRunnable\\s+restoreTask\\s*\\(",
            "\\bvoid\\s+resetSweepState\\s*\\(",
            "\\bvoid\\s+resetRestoreState\\s*\\(",
            "\\bvoid\\s+auditEntities\\s*\\(",
            "\\bCatalogStore\\.OrphanSweep\\s+sweepOrphans\\s*\\("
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
            expected.add(REGISTRY);
            assertEquals("登记 / 删除 / 恢复 / 清扫 / 审计实现只允许在 CatalogRegistry 声明（"
                    + pattern + "），实际=" + declaring,
                expected, declaring);
        }

        String store = stripComments(sources.get(STORE));
        String registry = stripComments(sources.get(REGISTRY));
        String persistence = stripComments(sources.get(PERSISTENCE));
        String scanner = stripComments(sources.get(SCANNER));
        assertTrue("CatalogRegistry 应存在", registry.contains("final class CatalogRegistry"));
        for (String call : Arrays.asList(
            "CatalogRegistry.sweepOrphans(trigger)",
            "CatalogRegistry.sweepOrphansAsync(trigger)",
            "CatalogRegistry.hashQueueIdle()",
            "CatalogRegistry.pumpHashQueue(allowParallel)",
            "CatalogRegistry.registerUploaded(",
            "CatalogRegistry.registerUploadedKnown(",
            "CatalogRegistry.deleteTrack(id, actor)",
            "CatalogRegistry.ensureEntity(id, name)",
            "CatalogRegistry.applyRestoredEntities()",
            "CatalogRegistry.suspectBrokenEntity(id)")) {
            assertTrue("CatalogStore 应保留入口转发：" + call, store.contains(call));
        }
        assertTrue("CatalogPersistence.reset 应经 CatalogRegistry 重置清扫与恢复状态机",
            persistence.contains("CatalogRegistry.resetSweepState()")
                && persistence.contains("CatalogRegistry.resetRestoreState()"));
        assertTrue("CatalogPersistence 应直接调 CatalogRegistry.auditEntities()",
            persistence.contains("CatalogRegistry.auditEntities()"));
        assertTrue("CatalogScanner 应直接调 CatalogRegistry.auditEntities(",
            scanner.contains("CatalogRegistry.auditEntities("));

        for (String internal : Arrays.asList(
            "\"catalog upload name=\"",
            "\"catalog delete name=\"",
            "\"catalog delete alias name=\"",
            "\"catalog drop id=\"",
            "\"catalog entity restore queued id=\"",
            "\"catalog entity restored id=\"",
            "\"catalog orphan sweep failed trigger=\"",
            "HashPipeline.Sink SINK",
            "EntityAuditor.Ops AUDIT_OPS",
            "new Removal(")) {
            assertFalse("登记 / 删除 / 恢复 / 清扫 / 审计实现不该再留在 CatalogStore：" + internal,
                store.contains(internal));
        }
    }

    @Test
    public void registryFieldsLiveInCatalogRegistryAfterBatchSix() throws IOException {
        Map<String, String> sources = sources();
        String store = stripComments(sources.get(STORE));
        String registry = stripComments(sources.get(REGISTRY));
        for (String field : Arrays.asList(
            "SWEEP_EXECUTOR", "SWEEP_OWNER", "SWEEP_SEQ",
            "RESTORE_EXECUTOR", "MAX_PENDING_RESTORES", "RESTORES", "RESTORED")) {
            Pattern declared = Pattern.compile(
                "\\bstatic\\s+(?:final\\s+|volatile\\s+)*[A-Za-z0-9_.<>\\[\\], ]+\\s+" + field + "\\b");
            assertTrue("登记 / 删除 / 恢复 / 清扫字段批次 6 起应住在 CatalogRegistry：" + field,
                declared.matcher(registry).find());
            assertFalse("CatalogStore 不该再声明登记 / 删除 / 恢复 / 清扫字段：" + field,
                declared.matcher(store).find());
        }
        assertTrue("Restored 嵌套结果类型批次 6 起住在 CatalogRegistry",
            Pattern.compile("\\bstatic\\s+final\\s+class\\s+Restored\\b").matcher(registry).find());
        assertFalse("CatalogStore 不该再声明 Restored",
            Pattern.compile("\\bclass\\s+Restored\\b").matcher(store).find());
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
