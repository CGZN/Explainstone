package com.ginka.explainstone.testutil;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;

import java.io.File;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.junit.runner.Description;
import org.junit.runners.model.Statement;

import com.ginka.explainstone.Explainstone;

/**
 * {@link ConfigDirRule} 的契约：跑的时候指到临时目录，跑完**还原成原值**（不是置 null）并删掉目录。
 *
 * <p>为什么值得钉：这个规则存在的唯一理由是"别把别人的设置抹了"。如果哪天有人把
 * {@code finally} 里的"还原"改成 {@code configDir = null}、或者忘了删目录，单看被测的那些
 * 用例是发现不了的（它们各自都不在乎原值），只有这里会红。
 */
public class ConfigDirRuleTest {

    @Test
    public void pointsAtTempDirThenRestoresAndDeletes() throws Throwable {
        final File previous = Explainstone.configDir;
        final AtomicReference<File> seen = new AtomicReference<File>();

        Statement base = new Statement() {
            @Override
            public void evaluate() {
                seen.set(Explainstone.configDir);
            }
        };

        new ConfigDirRule().apply(base, Description.EMPTY).evaluate();

        assertNotNull("跑的时候必须有一个目录", seen.get());
        assertFalse("跑完这个临时目录要删掉", seen.get().exists());
        assertSame("收尾必须还原成原值，而不是置 null", previous, Explainstone.configDir);
    }
}
