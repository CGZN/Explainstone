package com.ginka.explainstone.client;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

import com.ginka.explainstone.logic.LocalPlayability;

/**
 * 本机轴文案键的覆盖：每个枚举值都必须有对应兜底键，且键真实存在于两份 lang 里。
 *
 * <p>只测纯映射（不调 {@code GuiText} / I18n，离线单测不需要启动游戏）。
 */
public class LocalStatusTextTest {

    private static final String[] LANGS = {
        "assets/explainstone/lang/zh_cn.lang",
        "assets/explainstone/lang/en_us.lang",
    };

    @Test
    public void everyPlayabilityHasItsOwnLangKey() throws IOException {
        Set<String> keys = new HashSet<String>();
        for (LocalPlayability.Playability value : LocalPlayability.Playability.values()) {
            String key = LocalStatusText.playabilityKey(value);
            assertTrue("可播性缺少键：" + value, key != null && key.startsWith("msg.explainstone.local."));
            assertTrue("可播性键不能重复：" + key, keys.add(key));
            assertInLangs(key);
        }
    }

    @Test
    public void everyFailureHasItsOwnLangKey() throws IOException {
        Set<String> keys = new HashSet<String>();
        for (LocalPlayability.Failure value : LocalPlayability.Failure.values()) {
            String key = LocalStatusText.failureKey(value);
            assertTrue("失败原因缺少键：" + value, key != null && key.startsWith("msg.explainstone.local.failure."));
            assertTrue("失败原因键不能重复：" + key, keys.add(key));
            assertInLangs(key);
        }
    }

    @Test
    public void everySilenceHasItsOwnLangKey() throws IOException {
        Set<String> keys = new HashSet<String>();
        for (LocalPlayability.Silence value : LocalPlayability.Silence.values()) {
            String key = LocalStatusText.silenceKey(value);
            assertTrue("静音原因缺少键：" + value, key != null && key.startsWith("msg.explainstone.local.silence."));
            assertTrue("静音原因键不能重复：" + key, keys.add(key));
            assertInLangs(key);
        }
    }

    @Test
    public void formattedPlayabilityKeysKeepTheirPlaceholders() throws IOException {
        String unplayable = readValue(LANGS[0], LocalStatusText.playabilityKey(LocalPlayability.Playability.UNPLAYABLE));
        String downloading = readValue(LANGS[0], LocalStatusText.playabilityKey(LocalPlayability.Playability.DOWNLOADING));
        assertTrue("打不开要带失败原因占位符", unplayable.contains("%1$s"));
        assertTrue("下载中要带百分比占位符", downloading.contains("%1$s"));
    }

    private static void assertInLangs(String key) throws IOException {
        for (String lang : LANGS) {
            assertFalse(lang + " 缺少键 " + key, readValue(lang, key) == null);
        }
    }

    private static String readValue(String resource, String wanted) throws IOException {
        InputStream in = LocalStatusTextTest.class.getClassLoader().getResourceAsStream(resource);
        if (in == null) {
            throw new IOException("classpath 上没有 " + resource);
        }
        try {
            byte[] buf = new byte[8192];
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            String text = new String(out.toByteArray(), "UTF-8");
            if (text.startsWith("\uFEFF")) {
                text = text.substring(1);
            }
            for (String line : text.split("\n", -1)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.indexOf('=') < 0) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (trimmed.substring(0, eq).trim().equals(wanted)) {
                    return trimmed.substring(eq + 1);
                }
            }
            return null;
        } finally {
            in.close();
        }
    }
}
