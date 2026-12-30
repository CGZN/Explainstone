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
 * U56（决策 DL）：写路径的幂等判定、实体回滚、索引摘除与提交登记只有一处出口。
 *
 * <p>四条写路径（投放口扫描登记、上传收尾、store 认领、cache 认领）过去各写一份判定与补偿；
 * 这里守住它们只经 `server/CatalogWrites`，以后新增写路径不能再抄一份回滚 / 摘除 / 落账。
 */
public class CatalogWriteExitGateTest {

    private static final File SRC = SourceTree.mainJava();
    private static final String SERVER = "com/ginka/explainstone/server/";
    private static final String WRITES = SERVER + "CatalogWrites.java";
    private static final String REGISTRY = SERVER + "CatalogRegistry.java";
    private static final String ADOPTION = SERVER + "CatalogAdoption.java";
    private static final String UPLOAD = SERVER + "UploadStore.java";
    private static final String STORE = SERVER + "CatalogStore.java";

    @Test
    public void writeExitsAreDeclaredOnlyInCatalogWrites() throws IOException {
        Map<String, String> sources = sources();
        String[] patterns = {
            "\\bState\\s+decide\\s*\\(",
            "\\bRollback\\s+rollbackEntity\\s*\\(",
            "\\bvoid\\s+unlink\\s*\\(",
            "\\bvoid\\s+commitAdded\\s*\\(",
            "\\bboolean\\s+known\\s*\\("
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
            expected.add(WRITES);
            assertEquals("写路径统一出口只允许在 CatalogWrites 声明（" + pattern + "），实际="
                    + declaring,
                expected, declaring);
        }

        Set<String> removing = new TreeSet<String>();
        for (Map.Entry<String, String> file : sources.entrySet()) {
            if (!file.getKey().startsWith(SERVER)) {
                continue;
            }
            if (stripComments(file.getValue()).contains("IndexLedger.CATALOG.remove(")) {
                removing.add(file.getKey());
            }
        }
        Set<String> expectedRemove = new TreeSet<String>();
        expectedRemove.add(WRITES);
        assertEquals("索引条目摘除应只经 CatalogWrites.unlink", expectedRemove, removing);

        String writes = stripComments(sources.get(WRITES));
        assertFalse("新类不读索引加载 / 可信标记",
            writes.contains("IndexLedger.loaded") || writes.contains("IndexLedger.trusted"));
        assertFalse("禁写闸仍只有 CatalogPersistence.writesBlocked() 一处",
            writes.contains("writesBlocked"));
    }

    @Test
    public void fourWritePathsRouteThroughCatalogWrites() throws IOException {
        Map<String, String> sources = sources();
        String registry = stripComments(sources.get(REGISTRY));
        String adoption = stripComments(sources.get(ADOPTION));
        String upload = stripComments(sources.get(UPLOAD));
        String store = stripComments(sources.get(STORE));

        for (String call : Arrays.asList(
            "CatalogWrites.decide(", "CatalogWrites.rollbackEntity(",
            "CatalogWrites.unlink(", "CatalogWrites.commitAdded(")) {
            assertTrue("CatalogRegistry 应经统一出口（缺 " + call + "）", registry.contains(call));
        }
        assertFalse("旧内联回滚名应已删除", registry.contains("discardUnregisteredEntity"));
        assertFalse("旧内联记名应已删除", registry.contains("rememberFirstSeen"));

        assertTrue("UploadStore 应经统一判定", upload.contains("CatalogWrites.decide("));
        assertTrue("UploadStore 应经统一回滚", upload.contains("CatalogWrites.rollbackEntity("));
        assertFalse("UploadStore 不再保留旧回滚方法", upload.contains("rollbackFinalizedEntity"));
        assertFalse("UploadStore 不直接删收尾目标", upload.contains("job.target.delete()"));

        for (String call : Arrays.asList(
            "CatalogWrites.decide(", "CatalogWrites.known(",
            "CatalogWrites.rollbackEntity(", "CatalogWrites.commitAdded(")) {
            assertTrue("CatalogAdoption 应经统一出口（缺 " + call + "）", adoption.contains(call));
        }
        assertFalse("CatalogAdoption 登记不再内联写反查", adoption.contains("IndexLedger.IDS.put("));
        assertFalse("CatalogAdoption 登记不再内联写来源", adoption.contains("IndexLedger.OWNERS.put("));

        assertFalse("CatalogStore 不再声明写路径出口",
            Pattern.compile("\\bState\\s+decide\\s*\\(").matcher(store).find()
                || Pattern.compile("\\bRollback\\s+rollbackEntity\\s*\\(").matcher(store).find()
                || store.contains("IndexLedger.CATALOG.remove("));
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
