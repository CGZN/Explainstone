package com.ginka.explainstone.arch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * U50 批次 0：**禁写闸只有一处**（§4.14.7 四条不变量之一）。
 *
 * <p>这条不变量没法靠反射验（它是"代码怎么写"的约束），所以按文本扫源码：
 * <ol>
 *   <li>{@code writesAllowed} / {@code writesBlocked} 只在唯一拥有者一处声明，判定式
 *       {@code !writesBlocked()} 只出现一次；</li>
 *   <li>{@code IndexLedger.loaded} / {@code IndexLedger.trusted} 只由拥有者读——拆出去的类
 *       都调 {@code CatalogStore.writesAllowed()}，不许自己拼一份"可信吗、能写吗"的判据；</li>
 *   <li>三本账（{@code IndexLedger} / {@code DeletedLedger} / {@code HistoryLog}）落盘都只经
 *       {@code CatalogStore.writesAllowed()}。</li>
 * </ol>
 *
 * <p>U50 拆分时闸门实现搬到新类属于显式动作：搬了就同步改这里的名单，别让"多出一处禁写判断"
 * 静默发生。U50 批次 3 已把实现搬到 {@code CatalogPersistence}，{@code CatalogStore} 只留
 * {@code writesAllowed()} 一行转发，下面三条断言同步改为指向新拥有者。
 */
public class CatalogWriteGateTest {

    private static final File SRC = SourceTree.mainJava();

    @Test
    public void gateDecisionIsDeclaredInExactlyOneOwner() throws IOException {
        Map<String, String> sources = sources();
        Set<String> allowing = new TreeSet<String>();
        Set<String> blocking = new TreeSet<String>();
        Set<String> computingGate = new TreeSet<String>();
        Set<String> readingState = new TreeSet<String>();
        for (Map.Entry<String, String> file : sources.entrySet()) {
            String code = stripComments(file.getValue());
            if (Pattern.compile("\\bboolean\\s+writesAllowed\\s*\\(").matcher(code).find()) {
                allowing.add(file.getKey());
            }
            if (Pattern.compile("\\bboolean\\s+writesBlocked\\s*\\(").matcher(code).find()) {
                blocking.add(file.getKey());
            }
            if (code.contains("!writesBlocked()")) {
                computingGate.add(file.getKey());
            }
            if (code.contains("IndexLedger.loaded") || code.contains("IndexLedger.trusted")) {
                readingState.add(file.getKey());
            }
        }
        Set<String> allowingExpected = new TreeSet<String>();
        allowingExpected.add("com/ginka/explainstone/server/CatalogPersistence.java");
        allowingExpected.add("com/ginka/explainstone/server/CatalogStore.java");
        assertEquals("writesAllowed 只允许实现声明在 CatalogPersistence、CatalogStore 只留一行转发，实际=" + allowing,
            allowingExpected, allowing);
        assertEquals("writesBlocked 只允许在 CatalogPersistence 声明，实际=" + blocking,
            Collections.singleton("com/ginka/explainstone/server/CatalogPersistence.java"), blocking);
        String store = stripComments(sources.get("com/ginka/explainstone/server/CatalogStore.java"));
        assertEquals("CatalogStore.writesAllowed() 只允许一行转发到 CatalogPersistence，实际次数="
                + occurrences(store, "CatalogPersistence.writesAllowed()"),
            1, occurrences(store, "return CatalogPersistence.writesAllowed();"));
        assertEquals("!writesBlocked() 只允许出现一次（在拥有者里），实际=" + computingGate,
            Collections.singleton("com/ginka/explainstone/server/CatalogPersistence.java"), computingGate);
        assertEquals("IndexLedger.loaded / trusted 只允许禁写闸拥有者读，实际=" + readingState,
            Collections.singleton("com/ginka/explainstone/server/CatalogPersistence.java"), readingState);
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

    @Test
    public void ledgersWriteOnlyThroughCatalogStoreGate() throws IOException {
        Set<String> callers = new TreeSet<String>();
        for (Map.Entry<String, String> file : sources().entrySet()) {
            String code = stripComments(file.getValue());
            if (code.contains("CatalogStore.writesAllowed()")) {
                callers.add(file.getKey());
            }
        }
        Set<String> expected = new TreeSet<String>();
        expected.add("com/ginka/explainstone/server/DeletedLedger.java");
        expected.add("com/ginka/explainstone/server/HistoryLog.java");
        expected.add("com/ginka/explainstone/server/IndexLedger.java");
        assertEquals("三本账落盘只经 CatalogStore.writesAllowed()；新增调用方要先确认不是又加了一处禁写判断",
            expected, callers);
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

    /** 去掉注释与字符串字面量之外的干扰，只按代码文本判（避免文档里提到方法名被误算成调用）。 */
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
