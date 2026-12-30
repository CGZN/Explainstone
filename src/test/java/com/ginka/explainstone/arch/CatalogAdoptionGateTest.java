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
 * U50 批次 4：**认领状态机只住在新类 CatalogAdoption 一处**（决策 DK）。
 *
 * <p>批次 4 把 store / cache 认领状态机拆进 CatalogAdoption；CatalogStore 只保留对外 /
 * 包级入口做一行转发与公共结果类型。以后谁把认领逻辑再写回 CatalogStore、或绕过新类另起一份
 * 认领队列，这里会红。
 *
 * <p>批次 6 已把认领静态字段收进 CatalogAdoption：CatalogStore 不再声明这些字段，
 * 这里守住字段只归认领拥有者，别再写回旧类或另起一份。
 */
public class CatalogAdoptionGateTest {

    private static final File SRC = SourceTree.mainJava();
    private static final String SERVER = "com/ginka/explainstone/server/";
    private static final String STORE = SERVER + "CatalogStore.java";
    private static final String ADOPTION = SERVER + "CatalogAdoption.java";
    private static final String PERSISTENCE = SERVER + "CatalogPersistence.java";

    @Test
    public void adoptionStateMachineLivesOnlyInCatalogAdoptionAndStoreForwards() throws IOException {
        Map<String, String> sources = sources();
        String[] patterns = {
            "\\bStoreScan\\s+scanStoreForAdopt\\s*\\(",
            "\\bCatalogStore\\.AdoptResult\\s+applyStoreScan\\s*\\(",
            "\\bCacheScan\\s+scanCacheForAdopt\\s*\\(",
            "\\bboolean\\s+advanceCacheJob\\s*\\(",
            "\\bvoid\\s+finishCacheItem\\s*\\(",
            "\\bboolean\\s+copyCacheSource\\s*\\(",
            "\\bboolean\\s+submitCacheCopy\\s*\\(",
            "\\bCatalogStore\\.CacheAdoptResult\\s+finishCacheJob\\s*\\(",
            "\\bvoid\\s+drainAdoptions\\s*\\(",
            "\\bvoid\\s+completeActiveCacheJob\\s*\\(",
            "\\bvoid\\s+setOldIndexAside\\s*\\(",
            "\\bboolean\\s+deleteAdopted\\s*\\(",
            "\\bvoid\\s+resetStoreAdoptState\\s*\\(",
            "\\bvoid\\s+resetCacheAdoptState\\s*\\("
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
            expected.add(ADOPTION);
            assertEquals("认领状态机只允许在 CatalogAdoption 声明（" + pattern + "），实际=" + declaring,
                expected, declaring);
        }

        String store = stripComments(sources.get(STORE));
        String adoption = stripComments(sources.get(ADOPTION));
        String persistence = stripComments(sources.get(PERSISTENCE));
        assertTrue("CatalogAdoption 应存在", adoption.contains("final class CatalogAdoption"));
        for (String call : Arrays.asList(
            "CatalogAdoption.adoptStore()",
            "CatalogAdoption.adoptStoreAsync(callback)",
            "CatalogAdoption.adoptCache()",
            "CatalogAdoption.adoptCacheAsync(callback)",
            "CatalogAdoption.applyAdoptions()")) {
            assertTrue("CatalogStore 应保留认领入口转发：" + call, store.contains(call));
        }
        assertTrue("CatalogPersistence.reset 应经 CatalogAdoption 重置认领状态机",
            persistence.contains("CatalogAdoption.resetStoreAdoptState()")
                && persistence.contains("CatalogAdoption.resetCacheAdoptState()"));
        for (String internal : Arrays.asList(
            "\"catalog adopt claimed=",
            "\"catalog adoptcache scanned=",
            "\"catalog adopt drop file=",
            "\"catalog adopt cannot list dir=",
            "\"catalog adopt kept old index file=",
            "StoreFiles.canonical(",
            "new StoreDone(",
            "new CacheScanDone(",
            "new CacheCopyDone(",
            "new CacheAdoptJob(")) {
            assertFalse("认领实现不该再留在 CatalogStore：" + internal, store.contains(internal));
        }
    }

    @Test
    public void adoptionFieldsLiveInCatalogAdoptionAfterBatchSix() throws IOException {
        Map<String, String> sources = sources();
        String store = stripComments(sources.get(STORE));
        String adoption = stripComments(sources.get(ADOPTION));
        for (String field : Arrays.asList(
            "ADOPT_EXECUTOR", "storeAdoptRunning",
            "cacheAdoptRunning", "storeAdoptJob", "cacheAdoptJobSeq", "activeCacheJob",
            "STORE_ADOPT_DONE", "CACHE_SCAN_DONE", "CACHE_COPY_DONE", "admissionProbe")) {
            Pattern declared = Pattern.compile(
                "\\bstatic\\s+(?:final\\s+|volatile\\s+)*[A-Za-z0-9_.<>\\[\\], ]+\\s+" + field + "\\b");
            assertTrue("认领状态字段批次 6 起应住在 CatalogAdoption：" + field,
                declared.matcher(adoption).find());
            assertFalse("CatalogStore 不该再声明认领状态字段：" + field,
                declared.matcher(store).find());
        }
        assertTrue("AdmissionProbe 注入口类型仍留在 CatalogStore 门面",
            store.contains("interface AdmissionProbe"));
        assertTrue("CatalogStore 的认领探针注入口应转发给 CatalogAdoption",
            store.contains("CatalogAdoption.setAdmissionProbeForTest(probe)"));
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
