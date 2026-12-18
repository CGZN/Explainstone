package com.ginka.explainstone.arch;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * 分层边界检查：**读源码文本，不反射、不加载类**。
 *
 * <p>为什么要有这条测试：边界写在 PLAN 里已经漂过一次（§4.12 记的是 6 个 {@code net} → {@code client}
 * 的入口，实际是 11 个）。靠自觉的约束，第三次改代码时就不成立了；这里让"改错了当场红"。
 *
 * <p>四条规则（PLAN §4.14.4）：
 * <ol>
 *   <li>{@code logic} / {@code media} / {@code playback} / {@code download} / {@code audio}（不含
 *       {@code audio.openal}）不许 import {@code net.minecraft} 或 {@code org.lwjgl}——
 *       这几个包的卖点就是"能在没有游戏的 JVM 里跑单测"；</li>
 *   <li>{@code server} / {@code tile} 不许 import {@code client}；</li>
 *   <li>{@code client} 不许 import {@code server}（共用常量放 {@code logic}）；</li>
 *   <li>{@code net} 不许 import {@code client}——S→C 的落点全在 {@code client.ClientPackets} 的注册表里。</li>
 * </ol>
 *
 * <p><b>规则只许收紧，不许放宽</b>：这里没有"豁免清单"。真需要破例时，先问"是不是分层放错了"，
 * 而不是往表里加一行。
 */
public class ImportRulesTest {

    /** 不再假设工作目录是工程根：{@link SourceTree} 从工作目录 / 类路径逐级找。 */
    private static final File SRC = SourceTree.mainJava();

    /** 纯逻辑包：不许碰 Minecraft / lwjgl。 */
    private static final String[] PURE = {
        "com.ginka.explainstone.logic",
        "com.ginka.explainstone.media",
        "com.ginka.explainstone.playback",
        "com.ginka.explainstone.download",
        "com.ginka.explainstone.audio",
    };

    @Test
    public void purePackagesStayFreeOfMinecraft() throws IOException {
        List<String> violations = new ArrayList<String>();
        for (SourceFile file : sources()) {
            if (!inPurePackage(file.packageName) || file.packageName.startsWith("com.ginka.explainstone.audio.openal")) {
                continue;
            }
            for (String imported : file.imports) {
                if (imported.startsWith("net.minecraft") || imported.startsWith("org.lwjgl")) {
                    violations.add(file.path + " -> " + imported);
                }
            }
        }
        assertTrue("纯逻辑包必须能脱离游戏跑单测，但发现：" + violations, violations.isEmpty());
    }

    @Test
    public void serverAndTileDoNotImportClient() throws IOException {
        assertNoImports("服务端不该依赖客户端（反向加载会炸专用服）：",
            new String[] {"com.ginka.explainstone.server", "com.ginka.explainstone.tile"},
            "com.ginka.explainstone.client");
    }

    @Test
    public void clientDoesNotImportServer() throws IOException {
        assertNoImports("客户端不该依赖服务端（共用常量放 logic）：",
            new String[] {"com.ginka.explainstone.client"},
            "com.ginka.explainstone.server");
    }

    /**
     * 网络层只放线格式：S→C 的落点写在 {@code client.ClientPackets}，C→S 的落点写在
     * {@code server.ServerPackets}，{@code net} 两边都不认识。
     */
    @Test
    public void netDoesNotImportClient() throws IOException {
        assertNoImports("net 只放线格式，S→C 的落点在 client/ClientPackets：",
            new String[] {"com.ginka.explainstone.net"},
            "com.ginka.explainstone.client");
    }

    /** 空的扫描结果会让上面四条全部"通过"——那是最坏的一种绿。 */
    @Test
    public void scanActuallyFoundTheSourceTree() throws IOException {
        List<SourceFile> files = sources();
        assertTrue("没扫到源码树，工作目录是 " + new File(".").getAbsolutePath()
            + "（定位到的源码目录 " + SRC.getAbsolutePath() + "）", files.size() > 100);
        int inNet = 0;
        for (SourceFile file : files) {
            if (file.packageName.equals("com.ginka.explainstone.net")) {
                inNet++;
            }
        }
        assertTrue("net 包一个文件都没扫到，规则 4 等于没查", inNet >= 20);
    }

    private static void assertNoImports(String message, String[] fromPackages, String forbidden)
        throws IOException {
        List<String> violations = new ArrayList<String>();
        for (SourceFile file : sources()) {
            boolean match = false;
            for (String prefix : fromPackages) {
                if (file.packageName.equals(prefix) || file.packageName.startsWith(prefix + ".")) {
                    match = true;
                    break;
                }
            }
            if (!match) {
                continue;
            }
            for (String imported : file.imports) {
                if (imported.equals(forbidden) || imported.startsWith(forbidden + ".")) {
                    violations.add(file.path + " -> " + imported);
                }
            }
        }
        assertTrue(message + violations, violations.isEmpty());
    }

    private static boolean inPurePackage(String packageName) {
        for (String prefix : PURE) {
            if (packageName.equals(prefix) || packageName.startsWith(prefix + ".")) {
                return true;
            }
        }
        return false;
    }

    /** 扫一遍 {@code src/main/java}，按包名排序（报错时同一份输入给出同一份输出）。 */
    private static List<SourceFile> sources() throws IOException {
        if (!SRC.isDirectory()) {
            fail("找不到源码目录：" + SRC.getAbsolutePath());
        }
        Map<String, SourceFile> byPath = new TreeMap<String, SourceFile>();
        collect(SRC, byPath);
        return new ArrayList<SourceFile>(byPath.values());
    }

    private static void collect(File dir, Map<String, SourceFile> out) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collect(child, out);
                continue;
            }
            if (!child.getName().endsWith(".java")) {
                continue;
            }
            out.put(child.getPath(), read(child));
        }
    }

    private static final class SourceFile {
        final String path;
        final String packageName;
        final List<String> imports;

        SourceFile(String path, String packageName, List<String> imports) {
            this.path = path;
            this.packageName = packageName;
            this.imports = imports;
        }
    }

    /**
     * 只认"行首就是 import"的行。
     *
     * <p>注释里写到的 {@code import net.minecraft...}（比如解释某条规则时引用一行）不算违规，
     * 而 {@code //import ...} 这类被注掉的旧依赖也不该因为"文本还在"就判红——判红的该是能编译进去的那行。
     */
    private static SourceFile read(File file) throws IOException {
        String packageName = "";
        List<String> imports = new ArrayList<String>();
        BufferedReader reader = new BufferedReader(new InputStreamReader(
            new FileInputStream(file), StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.startsWith("package ")) {
                    packageName = trimmed.substring("package ".length()).replace(";", "").trim();
                    continue;
                }
                if (trimmed.startsWith("import ")) {
                    imports.add(trimmed.substring("import ".length()).replace(";", "").trim());
                }
            }
        } finally {
            reader.close();
        }
        return new SourceFile(file.getPath(), packageName, imports);
    }
}
