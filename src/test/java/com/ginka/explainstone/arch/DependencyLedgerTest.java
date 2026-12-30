package com.ginka.explainstone.arch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * 依赖与许可证台账（PLAN 决策 DH / U51）：{@code libs/DEPENDENCY-LEDGER.md} 必须与 {@code libs/} 实物一致。
 *
 * <p>为什么要守：台账靠人手写，加了 jar 忘了记、改了 jar 忘改校验值、换了原 jar 忘同步，都会让台账变成假信息；
 * 这里让"改错了当场红"。只读文件与 jar 条目，不加载任何第三方类。
 */
public class DependencyLedgerTest {

    private static final File ROOT = SourceTree.root();
    private static final File LIBS = new File(ROOT, "libs");
    private static final File LEDGER = new File(LIBS, "DEPENDENCY-LEDGER.md");

    /** {@code libs/} 下每个 jar：文件名、字节数、SHA-256 都要在台账里出现（SHA-256 要求整串命中）。 */
    @Test
    public void everyLibsJarIsRecordedWithSizeAndSha256() throws Exception {
        String ledger = readText(LEDGER);
        File[] jars = LIBS.listFiles((dir, name) -> name.toLowerCase().endsWith(".jar"));
        assertTrue("libs/ 下没有 jar", jars != null && jars.length > 0);
        Arrays.sort(jars, (a, b) -> a.getName().compareTo(b.getName()));
        for (File jar : jars) {
            String name = jar.getName();
            assertTrue("台账缺少 " + name, ledger.contains("`libs/" + name + "`"));
            assertTrue("台账缺少 " + name + " 的字节数 " + jar.length(), ledger.contains(String.valueOf(jar.length())));
            String sha = sha256(jar);
            assertTrue("台账缺少 " + name + " 的 SHA-256 " + sha, ledger.contains(sha));
        }
    }

    /** 台账里点名的每个 {@code libs/*.jar} 都必须真实存在（防止复制粘贴留下不存在的文件）。 */
    @Test
    public void ledgerMentionsOnlyExistingLibsJars() throws Exception {
        String ledger = readText(LEDGER);
        Matcher matcher = Pattern.compile("libs/([A-Za-z0-9._-]+\\.jar)").matcher(ledger);
        Set<String> named = new LinkedHashSet<>();
        while (matcher.find()) {
            named.add(matcher.group(1));
        }
        assertTrue("台账没有列出 Concentus", named.contains("concentus-1.2.jar"));
        for (String name : named) {
            assertTrue("台账提到的 libs/" + name + " 不存在", new File(LIBS, name).isFile());
        }
    }

    /** Concentus 1.2 发布 jar：版本、内容形态（只含 MANIFEST 与 org/concentus）与主资源里的许可正文。 */
    @Test
    public void concentusReleaseJarShapeAndLicense() throws Exception {
        File jar = new File(LIBS, "concentus-1.2.jar");
        assertTrue("libs/concentus-1.2.jar 不存在", jar.isFile());
        try (ZipFile zip = new ZipFile(jar)) {
            ZipEntry manifestEntry = zip.getEntry("META-INF/MANIFEST.MF");
            assertTrue("Concentus jar 缺少 META-INF/MANIFEST.MF", manifestEntry != null);
            String manifest = new String(readAll(zip.getInputStream(manifestEntry)), StandardCharsets.UTF_8);
            assertTrue("MANIFEST 没有写 Implementation-Version: 1.2",
                manifest.contains("Implementation-Version: 1.2"));
            assertTrue("Concentus jar 缺少 org/concentus/OpusDecoder.class",
                zip.getEntry("org/concentus/OpusDecoder.class") != null);
            assertTrue("Concentus jar 不应再含补丁标记",
                zip.getEntry("META-INF/explainstone/concentus-patch.txt") == null);
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                assertFalse("Concentus jar 不应再含旧包名: " + name,
                    name.startsWith("io/github/jaredmdobson/"));
                assertTrue("Concentus jar 只应含 MANIFEST / 目录 / org/concentus 类: " + name,
                    name.equals("META-INF/") || name.equals("META-INF/MANIFEST.MF")
                        || name.equals("org/") || name.startsWith("org/concentus/"));
            }
        }
        String ledger = readText(LEDGER);
        assertTrue("台账没有指向 libs/CONCENTUS-PATCHES.md", ledger.contains("CONCENTUS-PATCHES.md"));
        assertTrue("台账没有写 LICENSE-concentus.txt", ledger.contains("LICENSE-concentus.txt"));
        File license = new File(ROOT, "src/main/resources/LICENSE-concentus.txt");
        assertTrue("随主 jar 分发的 Concentus 许可正文缺失", license.isFile() && license.length() > 0);
        String licenseText = readText(license);
        assertTrue("许可正文里没有 BSD 条款", licenseText.contains("Redistribution and use in source and binary forms"));
        assertTrue("许可正文没有写 Concentus 1.2", licenseText.contains("Concentus 1.2"));
        assertFalse("许可正文不应再声称本地修改补丁 P1", licenseText.contains("patch P1"));
    }

    /** JOrbis 0.0.17：上游原样 jar、仅包名重定位的派生 jar、许可正文与 credits、embed 配置。 */
    @Test
    public void jorbisRelocatedJarShapeAndLicense() throws Exception {
        File upstream = new File(LIBS, "jorbis-0.0.17.jar");
        File relocated = new File(LIBS, "jorbis-0.0.17-relocated.jar");
        assertTrue("libs/jorbis-0.0.17.jar 不存在", upstream.isFile());
        assertTrue("libs/jorbis-0.0.17-relocated.jar 不存在", relocated.isFile());
        String ledger = readText(LEDGER);
        assertTrue("台账缺少 JOrbis 上游 SHA-256", ledger.contains(sha256(upstream)));
        assertTrue("台账缺少 JOrbis 派生 SHA-256", ledger.contains(sha256(relocated)));
        assertTrue("台账没有指向 libs/JORBIS-RELOCATED.md", ledger.contains("JORBIS-RELOCATED.md"));
        assertTrue("台账没有写 LICENSE-jorbis.txt", ledger.contains("LICENSE-jorbis.txt"));
        assertTrue("台账没有写 JOrbis 的 LGPL 许可", ledger.contains("LGPL-2.1"));
        assertEquals("上游 JOrbis 0.0.17 应为 46 个类", 46, countClasses(upstream));
        assertEquals("派生 JOrbis 0.0.17 应保留全部 46 个类", 46, countClasses(relocated));
        try (ZipFile zip = new ZipFile(relocated)) {
            assertTrue("派生 jar 缺少 MANIFEST", zip.getEntry("META-INF/MANIFEST.MF") != null);
            assertTrue("派生 jar 缺少重定位后的 SyncState",
                zip.getEntry("com/ginka/explainstone/audio/jcraft/jogg/SyncState.class") != null);
            assertTrue("派生 jar 缺少重定位后的 DspState",
                zip.getEntry("com/ginka/explainstone/audio/jcraft/jorbis/DspState.class") != null);
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                assertFalse("派生 jar 不应再含旧包名: " + name, name.startsWith("com/jcraft/"));
                assertTrue("派生 jar 只应含 MANIFEST / 目录 / 重定位包类: " + name,
                    name.equals("META-INF/") || name.equals("META-INF/MANIFEST.MF")
                        || name.startsWith("com/ginka/explainstone/audio/jcraft/"));
            }
        }
        File license = new File(ROOT, "src/main/resources/LICENSE-jorbis.txt");
        assertTrue("随主 jar 分发的 JOrbis 许可正文缺失", license.isFile() && license.length() > 0);
        String licenseText = readText(license);
        assertTrue("许可正文里没有 LGPL 条款标题", licenseText.contains("GNU LESSER GENERAL PUBLIC LICENSE"));
        assertTrue("许可正文没有写 JOrbis 0.0.17", licenseText.contains("JOrbis 0.0.17"));
        String credits = readText(new File(ROOT, "src/main/resources/mcmod.info"));
        assertTrue("mcmod.info credits 未提 JOrbis 0.0.17", credits.contains("JOrbis 0.0.17"));
        String build = readText(new File(ROOT, "build.gradle"));
        assertTrue("build.gradle 未 embed 重定位后的 JOrbis",
            build.contains("embed files('libs/jorbis-0.0.17-relocated.jar')"));
        assertFalse("build.gradle 不得 embed 上游原包名 JOrbis",
            build.contains("embed files('libs/jorbis-0.0.17.jar')"));
    }

    private static int countClasses(File jar) throws IOException {
        int count = 0;
        try (ZipFile zip = new ZipFile(jar)) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                if (entries.nextElement().getName().endsWith(".class")) {
                    count++;
                }
            }
        }
        return count;
    }

    /** 随原版分发、我们不持有副本的依赖：坐标与版本（取自 Minecraft 1.12.2 的库清单）要写全。 */
    @Test
    public void vanillaProvidedDependenciesAreRecorded() throws Exception {
        String ledger = readText(LEDGER);
        String[] coordinates = {
            "com.paulscode:codecjorbis:20101023",
            "com.google.code.gson:gson:2.8.0",
            "org.apache.logging.log4j:log4j-api:2.8.1",
            "org.lwjgl.lwjgl:lwjgl:2.9.4-nightly-20150209"
        };
        for (String coordinate : coordinates) {
            assertTrue("台账缺少原版依赖 " + coordinate, ledger.contains(coordinate));
        }
    }

    private static String readText(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stream.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file.toPath())) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : digest.digest()) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }
}
