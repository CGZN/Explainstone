package com.ginka.explainstone.arch;

import static org.junit.Assert.assertEquals;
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
 * U50 批次 1：**服务端准入判据与命名规则只从一处进来**（决策 DK）。
 *
 * <p>批次 0 的行为测试只钉住了三入口对 {@code UNDECIDED} 的处置；这一层守结构：{@code server/}
 * 里除 {@code CatalogAdmission} 外不许直接 import / 调用 {@code logic/AdmissionRules}，
 * 也不许在别的类里再声明命名判据。以后谁想绕开单点直接写 {@code AdmissionRules.decide(...)}，
 * 这里会红。客户端的是上传前提示（不是准入决定），不在检查范围。
 */
public class CatalogAdmissionGateTest {

    private static final File SRC = SourceTree.mainJava();
    private static final String SERVER = "com/ginka/explainstone/server/";
    private static final String ADMISSION = SERVER + "CatalogAdmission.java";

    @Test
    public void serverUsesAdmissionRulesOnlyThroughCatalogAdmission() throws IOException {
        Map<String, String> sources = sources();
        Set<String> importers = new TreeSet<String>();
        Set<String> callers = new TreeSet<String>();
        for (Map.Entry<String, String> file : sources.entrySet()) {
            if (!file.getKey().startsWith(SERVER)) {
                continue;
            }
            String code = stripComments(file.getValue());
            if (code.contains("import com.ginka.explainstone.logic.AdmissionRules;")) {
                importers.add(file.getKey());
            }
            if (Pattern.compile("\\bAdmissionRules\\s*\\.").matcher(code).find()) {
                callers.add(file.getKey());
            }
        }
        Set<String> expected = new TreeSet<String>();
        expected.add(ADMISSION);
        assertEquals("server/ 里只允许 CatalogAdmission import AdmissionRules，实际=" + importers,
            expected, importers);
        assertEquals("server/ 里只允许 CatalogAdmission 调用 AdmissionRules，实际=" + callers,
            expected, callers);

        for (String entry : Arrays.asList("HashPipeline.java", "UploadStore.java", "CatalogStore.java")) {
            String code = stripComments(sources.get(SERVER + entry));
            assertTrue(entry + " 应经 CatalogAdmission 准入 / 配额入口",
                code.contains("CatalogAdmission."));
        }
    }

    @Test
    public void namingRulesAreDeclaredOnlyInCatalogAdmission() throws IOException {
        Map<String, String> sources = sources();
        String[] patterns = {
            "\\bboolean\\s+isEntityName\\s*\\(",
            "\\bboolean\\s+takenByOther\\s*\\(",
            "\\bString\\s+adoptedName\\s*\\(",
            "\\bString\\s+historyNameOf\\s*\\("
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
            expected.add(ADMISSION);
            assertEquals("命名规则只允许在 CatalogAdmission 声明（" + pattern + "），实际=" + declaring,
                expected, declaring);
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

    /** 去掉注释，只按代码文本判（文档里提到方法名不算调用）。保留字符串字面量。 */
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
