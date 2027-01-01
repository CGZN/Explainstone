package com.ginka.explainstone.client.gui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

/**
 * lang 的四条一起守住：两种语言的键集合完全一致，占位符（{@code %1$s} 那套）三份一样，
 * 没有重复键，变体不为空。
 *
 * <p>口径：{@code .sp} 只在"确实要说另一句"时才写，两侧说法相同的一律并回兜底键。
 * 所以这里不要求每个键都有两份，反过来查——变体要是和兜底一字不差，就是白写，该合并掉。
 * 兜底键本身既是通用说法，也是多人那侧的说法。
 *
 * <p>为什么要一条测试：一个键写了变体却写错一句话，界面上不会崩，只会在某一侧静默换成另一句；
 * 占位符对不上更糟：{@code String.format} 少了参数会抛异常，界面上就是一片空白。
 */
public class LangCoverageTest {

    private static final String PREFIX = "gui.explainstone.";
    private static final String SP = ".sp";
    private static final String MP = ".mp";

    private static final String[] LANGS = {
        "assets/explainstone/lang/zh_cn.lang",
        "assets/explainstone/lang/en_us.lang",
    };

    /** {@code %1$s} / {@code %2$d}：整套格式化都走这一种写法（见 lang 文件）。 */
    private static final Pattern PLACEHOLDER = Pattern.compile("%(\\d+)\\$[sd]");

    /**
     * 两种语言的键必须一一对应：缺一条在中文客户端里就是空白或裸键，而英文那边看着一切正常。
     *
     * <p>{@code MessageKey} 还靠这条前提工作——服务端发聊天文案前只查 {@code en_us.lang}，
     * 认定中文那份有同样的键。
     */
    @Test
    public void keySetsMatchAcrossLanguages() throws IOException {
        Map<String, String> zh = read(LANGS[0]);
        Map<String, String> en = read(LANGS[1]);
        Set<String> onlyZh = new TreeSet<String>(zh.keySet());
        onlyZh.removeAll(en.keySet());
        Set<String> onlyEn = new TreeSet<String>(en.keySet());
        onlyEn.removeAll(zh.keySet());
        assertTrue(LANGS[1] + " 缺：" + onlyZh, onlyZh.isEmpty());
        assertTrue(LANGS[0] + " 缺：" + onlyEn, onlyEn.isEmpty());
    }

    /**
     * 变体不许和兜底一字不差——那是白写一行，等于没分叉。
     *
     * <p>按"这一对（两种语言）里至少有一种真的不同"判：中文分了、英文不必分，那条变体就该留着，
     * 英文那份跟着写一样的字属于正常。
     */
    @Test
    public void variantsAreNotCopiesOfBase() throws IOException {
        Map<String, String> zh = read(LANGS[0]);
        Map<String, String> en = read(LANGS[1]);
        Map<String, String> redundant = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> e : zh.entrySet()) {
            String key = e.getKey();
            if (!isVariant(key)) {
                continue;
            }
            String base = key.substring(0, key.length() - 3);
            if (!zh.containsKey(base)) {
                continue; // 缺原键由下一条管
            }
            if (e.getValue().equals(zh.get(base)) && en.containsKey(key)
                    && en.get(key).equals(en.get(base))) {
                redundant.put(key, e.getValue());
            }
        }
        assertTrue("这些变体和兜底一样，该并回原键：" + redundant, redundant.isEmpty());
    }

    @Test
    public void everyVariantHasItsBaseKey() throws IOException {
        for (String lang : LANGS) {
            Map<String, String> entries = read(lang);
            List<String> orphans = new ArrayList<String>();
            for (String key : entries.keySet()) {
                if (!isVariant(key)) {
                    continue; // 变体不分命名空间：msg. 那几条也要能找到原键
                }
                String base = key.substring(0, key.length() - 3);
                if (!entries.containsKey(base)) {
                    orphans.add(key);
                }
            }
            assertTrue(lang + " 里有找不到原键的变体：" + orphans, orphans.isEmpty());
        }
    }

    @Test
    public void variantsKeepTheSamePlaceholders() throws IOException {
        for (String lang : LANGS) {
            Map<String, String> entries = read(lang);
            Map<String, String> wrong = new TreeMap<String, String>();
            for (Map.Entry<String, String> e : entries.entrySet()) {
                String key = e.getKey();
                if (isVariant(key)) {
                    continue;
                }
                List<String> base = placeholders(e.getValue());
                for (String suffix : new String[] {SP, MP}) {
                    String variant = key + suffix;
                    if (!entries.containsKey(variant)) {
                        continue; // 缺键由上面两条管
                    }
                    List<String> got = placeholders(entries.get(variant));
                    if (!base.equals(got)) {
                        wrong.put(variant, base + " -> " + got);
                    }
                }
            }
            assertTrue(lang + " 的占位符对不上：" + wrong, wrong.isEmpty());
        }
    }

    /** 同一份文件里不能有重复键：后一行会静默盖掉前一行，改文案时极难发现。 */
    @Test
    public void noDuplicateKeys() throws IOException {
        for (String lang : LANGS) {
            List<String> lines = readLines(lang);
            Map<String, Integer> seen = new HashMap<String, Integer>();
            List<String> dup = new ArrayList<String>();
            for (int i = 0; i < lines.size(); i++) {
                String key = keyOf(lines.get(i));
                if (key == null) {
                    continue;
                }
                Integer first = seen.put(key, i);
                if (first != null) {
                    dup.add(key + "（第 " + (first + 1) + " 行与第 " + (i + 1) + " 行）");
                }
            }
            assertTrue(lang + " 有重复键：" + dup, dup.isEmpty());
        }
    }

    /** s / m 两份都要有实际内容：空值在界面上是空白，比缺键更难查。 */
    @Test
    public void variantsAreNotEmpty() throws IOException {
        for (String lang : LANGS) {
            Map<String, String> entries = read(lang);
            List<String> empty = new ArrayList<String>();
            for (Map.Entry<String, String> e : entries.entrySet()) {
                if (isVariant(e.getKey()) && e.getValue().isEmpty()) {
                    empty.add(e.getKey());
                }
            }
            assertTrue(lang + " 里有空的变体：" + empty, empty.isEmpty());
        }
    }

    private static boolean isVariant(String key) {
        return key.endsWith(SP) || key.endsWith(MP);
    }

    private static List<String> placeholders(String value) {
        List<String> out = new ArrayList<String>();
        Matcher m = PLACEHOLDER.matcher(value);
        while (m.find()) {
            out.add(m.group());
        }
        // 位置参数与顺序无关：中文里把 %2$s 挪到前面照样对，只要求"同样的几个、各几次"
        java.util.Collections.sort(out);
        return out;
    }

    private static Map<String, String> read(String resource) throws IOException {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (String line : readLines(resource)) {
            String key = keyOf(line);
            if (key != null) {
                out.put(key, line.substring(key.length() + 1));
            }
        }
        return out;
    }

    /** 键那一行返回键，注释与空行返回 null。 */
    private static String keyOf(String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.indexOf('=') < 0) {
            return null;
        }
        return trimmed.substring(0, trimmed.indexOf('=')).trim();
    }

    private static List<String> readLines(String resource) throws IOException {
        InputStream in = LangCoverageTest.class.getClassLoader().getResourceAsStream(resource);
        if (in == null) {
            throw new IOException("classpath 上没有 " + resource);
        }
        try {
            byte[] buf = new byte[8192];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            String text = new String(out.toByteArray(), "UTF-8");
            if (text.startsWith("\uFEFF")) {
                text = text.substring(1);
            }
            List<String> lines = new ArrayList<String>();
            for (String line : text.split("\n", -1)) {
                lines.add(line.endsWith("\r") ? line.substring(0, line.length() - 1) : line);
            }
            return lines;
        } finally {
            in.close();
        }
    }

    /** 顺带钉住键的数量：99 条 gui 文案（86 + 4.4.11 的拒收区 5 条 + 本机状态行 1 条 + 左栏翻页 2 条 + U48 需改名 5 条），别有人手滑删掉一整段。 */
    @Test
    public void guiKeyCountStaysWhatTheScreensUse() throws IOException {
        for (String lang : LANGS) {
            Map<String, String> entries = read(lang);
            int base = 0;
            for (String key : entries.keySet()) {
                if (key.startsWith(PREFIX) && !isVariant(key)) {
                    base++;
                }
            }
            assertEquals(lang + " 的 gui 键数变了；删段或加段都该是显式的决定", 99, base);
        }
    }

    /**
     * 键的总数与变体数一起钉住：**322 键 = 257 兜底 + 65 {@code .sp}`**（本机轴 U54 文案在 {@code msg.explainstone.local.*}：可播性 7 条 + 失败原因 9 条 + 静音原因 6 条，另加状态 3 条（{@code status.local_playability} / {@code status.local_silence} / {@code status.device_position}）与界面 1 条（{@code gui.explainstone.simple.local}）；手动取回命令 5 条 {@code msg.explainstone.fetch.*}；主界面不设取回入口，未下载行复用 {@code gui.explainstone.status.pending}；左栏翻页 2 条 {@code gui.explainstone.sidebar.page_prev} / {@code .page_next}；U48 需改名文案 5 个基键（状态词 1 + 点击说明 2 + 全部上传提示 2）与 4 个 {@code .sp}），{@code .mp} 一条不剩。
     *
     * <p>**两条文案各只回答一件事**：`edit.list_empty` 是"列表是空的"、`edit.unchanged` 是"列表里
     * 没有这首"。不要合成一句，也不要加 `edit.now`——它要报的是发送前本地算的数，与紧随其后的
     * 列表回显必然自相矛盾。
     *
     * <p>**曲库那三条只谈"服务端曲库"**：`admin.usage_store` / `admin.usage_store_unlimited` /
     * `upload.store_full`，不要与每人配额（`upload.quota_*`）混用。
     *
     * <p>为什么钉总数：{@link #keySetsMatchAcrossLanguages} 只保证"中英一致"——两边一起删掉
     * 一段也是绿的，而那就是玩家看到的一整片裸键。变体数单独钉，是因为 {@code .sp} 的取舍
     * 有明确口径（只在"确实要说另一句"时才写），数量突然变了说明有人按感觉加/删了。
     */
    @Test
    public void keyCountsStayWhatTheScreensUse() throws IOException {
        for (String lang : LANGS) {
            Map<String, String> entries = read(lang);
            int sp = 0;
            int mp = 0;
            for (String key : entries.keySet()) {
                if (key.endsWith(SP)) {
                    sp++;
                } else if (key.endsWith(MP)) {
                    mp++;
                }
            }
            assertEquals(lang + " 的总键数变了", 322, entries.size());
            assertEquals(lang + " 的 .sp 条数变了", 65, sp);
            assertEquals(lang + " 出现了 .mp 变体（4.4.8 起并回兜底键）", 0, mp);
        }
    }
}
