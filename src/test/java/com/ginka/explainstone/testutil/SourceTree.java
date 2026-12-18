package com.ginka.explainstone.testutil;

import java.io.File;

/**
 * 测试用的**源码树定位**：不依赖"Gradle 恰好把工作目录设成工程根"。
 *
 * <p>以前几处测试直接写 {@code new File("src/main/java")}：从 IDE 单跑、从子目录跑、
 * 或把测试工作目录改到临时目录时，它们要么"扫到 0 个文件也算通过"（分层规则静默失效），
 * 要么抱着一串相对路径报找不到。这里按固定顺序找，找不到就明确报错：
 * <ol>
 *   <li>系统属性 {@code explainstone.source.root}（显式指定时优先）；</li>
 *   <li>从 {@code user.dir} 开始逐级向上，找含 {@code src/main/java/com/ginka/explainstone} 的目录；</li>
 *   <li>从本测试类被编译到的位置（{@code build/classes/java/test}）逐级向上同样判断。</li>
 * </ol>
 *
 * <p>只做路径查找与存在性判断，不读文件内容（读什么由调用测试自己决定）。
 */
public final class SourceTree {

    private static final String MARKER = "src/main/java/com/ginka/explainstone";

    private SourceTree() {
    }

    /** 源码树根目录（含 {@code src/main/java} 的工程根）。 */
    public static File root() {
        String configured = System.getProperty("explainstone.source.root");
        if (configured != null && !configured.trim().isEmpty()) {
            File candidate = new File(configured.trim());
            if (isRoot(candidate)) {
                return candidate.getAbsoluteFile();
            }
            throw new AssertionError("-Dexplainstone.source.root 指向的目录不是工程根：" + candidate.getAbsolutePath()
                + "（缺少 " + MARKER + "）");
        }
        File fromUserDir = walkUp(new File(System.getProperty("user.dir", ".")).getAbsoluteFile());
        if (fromUserDir != null) {
            return fromUserDir;
        }
        File fromCode = walkUp(codeSourceLocation());
        if (fromCode != null) {
            return fromCode;
        }
        throw new AssertionError("找不到工程根（缺少 " + MARKER + "）。user.dir="
            + new File(System.getProperty("user.dir", ".")).getAbsolutePath()
            + "，可设 -Dexplainstone.source.root=<工程根> 指定");
    }

    /** {@code src/main/java} 目录。 */
    public static File mainJava() {
        return new File(root(), "src/main/java");
    }

    private static File codeSourceLocation() {
        try {
            File classes = new File(SourceTree.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return classes.getAbsoluteFile();
        } catch (Exception e) {
            return null;
        }
    }

    private static File walkUp(File start) {
        File dir = start;
        for (int depth = 0; dir != null && depth < 12; depth++) {
            if (isRoot(dir)) {
                return dir;
            }
            dir = dir.getParentFile();
        }
        return null;
    }

    private static boolean isRoot(File dir) {
        return dir != null && new File(dir, MARKER).isDirectory();
    }
}
