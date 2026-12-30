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
 * U50 批次 2：**扫描与探测状态机各只住在新类一处**（决策 DK）。
 *
 * <p>批次 2 把周期扫描 / 手动重扫拆进 CatalogScanner、把时长 / 编码后台探测拆进
 * CatalogMediaProbe；CatalogStore 只保留对外 / 包级入口做一行转发。以后谁把扫描逻辑再写回
 * CatalogStore、或绕过新类另起一份探测队列，这里会红。
 *
 * <p>批次 6 已把扫描 / 探测的静态字段收进各自新类：CatalogStore 不再声明这些字段，
 * 这里守住字段只归各自拥有者，别再写回旧类或另起一份。
 */
public class CatalogScanProbeGateTest {

    private static final File SRC = SourceTree.mainJava();
    private static final String SERVER = "com/ginka/explainstone/server/";
    private static final String STORE = SERVER + "CatalogStore.java";
    private static final String SCANNER = SERVER + "CatalogScanner.java";
    private static final String PROBE = SERVER + "CatalogMediaProbe.java";

    @Test
    public void scanStateMachineLivesOnlyInCatalogScannerAndStoreForwards() throws IOException {
        Map<String, String> sources = sources();
        String[] patterns = {
            "\\bboolean\\s+scanOnce\\s*\\(",
            "\\bboolean\\s+submitScanLocked\\s*\\(",
            "\\bvoid\\s+submitPendingRescanLocked\\s*\\(",
            "\\bvoid\\s+deliverRescan\\s*\\(",
            "\\bScanResult\\s+takeValidScan\\s*\\(",
            "\\bboolean\\s+runDropGovernance\\s*\\(",
            "\\bvoid\\s+applyAsyncScanLocked\\s*\\(",
            "\\bRescanResult\\s+buildRescanResultLocked\\s*\\(",
            "\\bboolean\\s+enqueueChanges\\s*\\(",
            "\\bvoid\\s+invalidateBackgroundScan\\s*\\(",
            "\\bStoreView\\s+inspectStore\\s*\\(",
            "\\bvoid\\s+applyStoreView\\s*\\(",
            "\\bboolean\\s+isUnchanged\\s*\\(",
            "\\bvoid\\s+logSkipped\\s*\\(",
            "\\bvoid\\s+resetScanState\\s*\\("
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
            expected.add(SCANNER);
            assertEquals("扫描状态机只允许在 CatalogScanner 声明（" + pattern + "），实际=" + declaring,
                expected, declaring);
        }

        String store = stripComments(sources.get(STORE));
        assertTrue("CatalogStore 应保留扫描入口转发", store.contains("CatalogScanner.refreshIfChanged()"));
        assertTrue("CatalogStore 应保留扫描入口转发", store.contains("CatalogScanner.requestRefreshAsync()"));
        assertTrue("CatalogStore 应保留扫描入口转发", store.contains("CatalogScanner.rescanAsync(callback)"));
        assertTrue("CatalogStore 应保留扫描入口转发", store.contains("CatalogScanner.applyScanned()"));
        assertTrue("CatalogStore 应保留扫描入口转发", store.contains("CatalogScanner.ensureScanned()"));
        assertTrue("CatalogStore 应保留扫描入口转发", store.contains("CatalogScanner.requestEnsureScannedAsync()"));
        assertTrue("CatalogStore 应保留扫描入口转发", store.contains("CatalogScanner.rescanNow()"));
        String persistence = stripComments(sources.get(SERVER + "CatalogPersistence.java"));
        assertTrue("CatalogStore / CatalogPersistence 应仍经 CatalogScanner 列 store/ 与打放错提示",
            (store.contains("CatalogScanner.inspectStore(") || persistence.contains("CatalogScanner.inspectStore("))
                && (store.contains("CatalogScanner.applyStoreView(")
                    || persistence.contains("CatalogScanner.applyStoreView(")));
    }

    @Test
    public void probeStateMachineLivesOnlyInCatalogMediaProbeAndStoreForwards() throws IOException {
        Map<String, String> sources = sources();
        String[] patterns = {
            "\\bvoid\\s+requestDurationParse\\s*\\(",
            "\\bvoid\\s+scheduleCodecProbes\\s*\\(",
            "\\bvoid\\s+correctDuration\\s*\\(",
            "\\bvoid\\s+resetDurationProbeState\\s*\\(",
            "\\bvoid\\s+resetCodecProbeState\\s*\\("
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
            expected.add(PROBE);
            assertEquals("探测状态机只允许在 CatalogMediaProbe 声明（" + pattern + "），实际=" + declaring,
                expected, declaring);
        }

        String store = stripComments(sources.get(STORE));
        String persistence = stripComments(sources.get(SERVER + "CatalogPersistence.java"));
        String registry = stripComments(sources.get(SERVER + "CatalogRegistry.java"));
        for (String call : Arrays.asList(
            "CatalogMediaProbe.syncDurationFromFile(name)",
            "CatalogMediaProbe.applyDurationSyncs()",
            "CatalogMediaProbe.applyCodecProbes()")) {
            assertTrue("CatalogStore 应经转发调用探测入口：" + call, store.contains(call));
        }
        assertTrue("CatalogStore 或 CatalogRegistry 应调用探测入口：CatalogMediaProbe.correctDuration(",            store.contains("CatalogMediaProbe.correctDuration(")
                || registry.contains("CatalogMediaProbe.correctDuration("));
        for (String call : Arrays.asList(
            "CatalogMediaProbe.scheduleCodecProbes(",
            "CatalogMediaProbe.resetDurationProbeState()",
            "CatalogMediaProbe.resetCodecProbeState()")) {
            assertTrue("CatalogStore 或 CatalogPersistence 应调用探测入口：" + call,
                store.contains(call) || persistence.contains(call));
        }
    }

    @Test
    public void stateFieldsLiveInTheirOwnersAfterBatchSix() throws IOException {
        Map<String, String> sources = sources();
        String store = stripComments(sources.get(STORE));
        String scanner = stripComments(sources.get(SCANNER));
        String probe = stripComments(sources.get(PROBE));
        assertTrue("CatalogScanner 应存在", scanner.contains("final class CatalogScanner"));
        assertTrue("CatalogMediaProbe 应存在", probe.contains("final class CatalogMediaProbe"));

        for (String field : Arrays.asList(
            "SCAN_EXECUTOR", "scanInFlight", "scanSeq", "SCAN_RESULTS",
            "PENDING_RESCANS", "lastFingerprint", "lastSkippedLog", "lastStrayLog",
            "scanCount", "AUDIT_EVERY_SCANS", "lastScanFiles")) {
            Pattern declared = Pattern.compile(
                "\\bstatic\\s+(?:final\\s+|volatile\\s+)*[A-Za-z0-9_.<>\\[\\], ]+\\s+" + field + "\\b");
            assertTrue("扫描状态字段批次 6 起应住在 CatalogScanner：" + field,
                declared.matcher(scanner).find());
            assertFalse("CatalogStore 不该再声明扫描状态字段：" + field,
                declared.matcher(store).find());
        }
        for (String field : Arrays.asList(
            "SERVER_DURATIONS", "PROBE_EXECUTOR", "DURATION_PENDING", "DURATION_DONE",
            "CODEC_PENDING", "CODEC_DONE", "codecProbe")) {
            Pattern declared = Pattern.compile(
                "\\bstatic\\s+(?:final\\s+|volatile\\s+)*[A-Za-z0-9_.<>\\[\\], ]+\\s+" + field + "\\b");
            assertTrue("探测状态字段与时长缓存批次 6 起应住在 CatalogMediaProbe：" + field,
                declared.matcher(probe).find());
            assertFalse("CatalogStore 不该再声明探测状态字段：" + field,
                declared.matcher(store).find());
        }
        assertTrue("CodecProbe 注入口类型仍留在 CatalogStore 门面",
            store.contains("interface CodecProbe"));
        assertTrue("CatalogStore 的 codec 注入口应转发给 CatalogMediaProbe",
            store.contains("CatalogMediaProbe.setCodecProbeForTest(probe)"));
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
