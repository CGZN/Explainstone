package com.ginka.explainstone.testutil;

import java.io.File;
import java.nio.file.Files;

import org.junit.rules.TestRule;
import org.junit.runner.Description;
import org.junit.runners.model.Statement;

import com.ginka.explainstone.Explainstone;

/**
 * 把 {@link Explainstone#configDir} 指到一个临时目录，**跑完还原成原来的值并删掉**。
 *
 * <p>为什么要用规则而不是各写一遍 {@code @BeforeClass} / {@code @AfterClass}：那些类的收尾都是
 * 「把 {@code configDir} 置成 {@code null}、再删临时目录」。置空只对「原来就是 null」成立——
 * 一旦外层（别的用例、将来的套件）已经指过一个目录，置空就把别人的设置抹了；而删目录若中途失败，
 * 静态字段还指着它，下一个用例就会看见一个不存在的目录（症状是"时好时坏"的写盘失败）。
 * 这个规则保存 / 还原原值，删不掉也只留一条临时目录，不动全局状态。
 *
 * <p>用 {@code @ClassRule}（每个测试类一次）而不是 {@code Rule}（每个用例一次）：
 * 这些类的夹具是在 {@code @BeforeClass} 里建好的，用例之间要共用同一个目录。
 *
 * <pre>
 * &#64;ClassRule
 * public static final ConfigDirRule CONFIG = new ConfigDirRule();
 * </pre>
 */
public final class ConfigDirRule implements TestRule {

    private File previous;
    private File root;

    /** 本类共用的临时目录；{@code @BeforeClass} 里用它建夹具。 */
    public File root() {
        return root;
    }

    @Override
    public Statement apply(final Statement base, Description description) {
        return new Statement() {
            @Override
            public void evaluate() throws Throwable {
                previous = Explainstone.configDir;
                root = Files.createTempDirectory("explainstone-test").toFile();
                Explainstone.configDir = root;
                try {
                    base.evaluate();
                } finally {
                    Explainstone.configDir = previous;
                    deleteTree(root);
                    root = null;
                }
            }
        };
    }

    /** 只删这个规则自己建的临时目录（不跟随符号链接、不做任何越界删除）。 */
    private static void deleteTree(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    deleteTree(child);
                } else if (!child.delete()) {
                    child.deleteOnExit();
                }
            }
        }
        if (!file.delete()) {
            file.deleteOnExit();
        }
    }
}
