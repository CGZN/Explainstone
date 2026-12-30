package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.DropFormats;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@code settings.json} 的读取契约：**字段名、缺项取默认、坏文件回默认、越界抬到下限 / 封顶、
 * 旧 `limit.json` 首次读取时迁移**。
 *
 * <p>这个文件是管理员唯一会手改的东西，而它的失败方式全是"静默"——写错一个字段名，服务端
 * 就当没写；把上限调得比下限还小，服务端会抬回去（并告警）。这两件事在游戏里都看不出来，
 * 只有"某天投放口突然满了"或者"明明设了 100G 还是 1G"时才被发现。所以在这里钉住。
 *
 * <p>测的是真文件：写进临时目录，改 {@code Explainstone.configDir} 再让
 * {@link ServerSettings#reset()} 重新读一次。不走反射去调私有方法——那样测的是实现，不是契约。
 */
public class SettingsJsonTest {

    private File originalConfigDir;
    private Path tempDir;
    private ManualTasks.ManualQueue queue;

    @Before
    public void setUp() throws Exception {
        originalConfigDir = Explainstone.configDir;
        tempDir = Files.createTempDirectory("explainstone-settings");
        Explainstone.configDir = tempDir.toFile();
        queue = new ManualTasks.ManualQueue();
        ServerSettings.setTaskQueueForTest(queue);
        ServerSettings.reset();
    }

    @After
    public void tearDown() throws Exception {
        ServerSettings.setTaskQueueForTest(null);
        ServerSettings.reset();
        Explainstone.configDir = originalConfigDir;
        delete(tempDir.toFile());
    }

    /** 异步加载的一次完整收口：入队 → 后台任务读盘 → 主线程应用（与启动后的 tick 同构）。 */
    private void reload() {
        ServerSettings.reset();
        ServerSettings.loadAsync();
        queue.runAll();
        ServerSettings.applyLoaded();
    }

    @Test
    public void fullFileIsHonoured() throws Exception {
        writeSettings("{ \"dropLimitBytes\": 2147483648, \"rejectLimitBytes\": 1073741824,"
            + " \"dropFormats\": [\"ogg\", \"opus\"] }");
        assertEquals(2147483648L, ServerSettings.bytes());
        assertEquals(1073741824L, ServerSettings.rejectBytes());
        assertEquals(DropFormats.DEFAULTS, ServerSettings.formats());
    }

    /** 缺项取默认：4.2.5 之前写下的文件里没有 rejectLimitBytes 与 dropFormats。 */
    @Test
    public void missingFieldsFallBackToDefaults() throws Exception {
        writeSettings("{ \"dropLimitBytes\": 3221225472 }");
        assertEquals(3221225472L, ServerSettings.bytes());
        assertEquals(DropCapacity.DEFAULT_REJECT_BYTES, ServerSettings.rejectBytes());
        assertEquals(DropFormats.DEFAULTS, ServerSettings.formats());
    }

    /** 填得比下限还小：抬到下限（否则投放口一启动就"满"）。 */
    @Test
    public void tooSmallLimitIsRaisedToTheFloor() throws Exception {
        writeSettings("{ \"dropLimitBytes\": 1, \"rejectLimitBytes\": 1 }");
        assertEquals(DropCapacity.MIN_BYTES, ServerSettings.bytes());
        assertEquals(DropCapacity.MIN_REJECT_BYTES, ServerSettings.rejectBytes());
    }

    /** 坏 JSON 不让服务端起不来：三项都回默认。 */
    @Test
    public void corruptFileFallsBackToDefaults() throws Exception {
        writeSettings("{ this is not json");
        assertEquals(DropCapacity.DEFAULT_BYTES, ServerSettings.bytes());
        assertEquals(DropCapacity.DEFAULT_REJECT_BYTES, ServerSettings.rejectBytes());
        assertEquals(DropFormats.DEFAULTS, ServerSettings.formats());
        assertEquals(0, ServerSettings.scanIntervalSeconds());
    }

    /** 写了本构建不认的格式：收窄到能做的那些，而不是"全都不收"。 */
    @Test
    public void unknownFormatsAreNarrowed() throws Exception {
        writeSettings("{ \"dropFormats\": [\"mp3\", \"ogg\"] }");
        List<String> formats = ServerSettings.formats();
        assertEquals(DropFormats.DEFAULTS, formats);
        assertTrue("至少得剩下一种能收的格式", !formats.isEmpty());
    }

    /**
     * `hashThreads`：缺项 / 0 / 负数都是"自动"（0），超过 8 按 8 算。
     *
     * <p>为什么它在这份文件里：不值得为"导入时几路并行"再开一个配置文件。它是服主按自己的盘
     * 该改的那一栏（机械盘 1、NVMe 4–8），所以和容量放在一起。
     */
    @Test
    public void hashThreadsIsOptionalAndCapped() throws Exception {
        writeSettings("{ \"hashThreads\": 4 }");
        assertEquals(4, ServerSettings.hashThreads());

        writeSettings("{ \"hashThreads\": 0 }");
        assertEquals("0 = 自动", 0, ServerSettings.hashThreads());

        writeSettings("{ \"hashThreads\": -3 }");
        assertEquals("负数当自动", 0, ServerSettings.hashThreads());

        writeSettings("{ \"hashThreads\": 99 }");
        assertEquals("上限 8：再多只会让磁盘排队", 8, ServerSettings.hashThreads());

        writeSettings("{ \"dropLimitBytes\": 1073741824 }");
        assertEquals("缺项 = 自动", 0, ServerSettings.hashThreads());
    }

    /**
     * `scanIntervalSeconds`：秒数，缺项 / 0 / 负数都是"自动"（0），超过 300 按 300 算。
     *
     * <p>为什么单独钉这一条：扫描跑在服务端 tick 线程上，且一轮对 `music/` 做多趟目录列举加逐文件
     * stat；管理员往大调是"几千首 / 网络盘别把 tick 卡住"的正经出路，缺项或写错时必须回默认而不是
     * 变成"每次 tick 都扫一遍"。
     */
    @Test
    public void scanIntervalSecondsIsOptionalAndCapped() throws Exception {
        writeSettings("{ \"scanIntervalSeconds\": 7 }");
        assertEquals(7, ServerSettings.scanIntervalSeconds());

        writeSettings("{ \"scanIntervalSeconds\": 0 }");
        assertEquals("0 = 自动", 0, ServerSettings.scanIntervalSeconds());

        writeSettings("{ \"scanIntervalSeconds\": -3 }");
        assertEquals("负数当自动", 0, ServerSettings.scanIntervalSeconds());

        writeSettings("{ \"scanIntervalSeconds\": 301 }");
        assertEquals("上限 300 秒", ServerSettings.MAX_SCAN_INTERVAL_SECONDS,
            ServerSettings.scanIntervalSeconds());

        writeSettings("{ \"dropLimitBytes\": 1073741824 }");
        assertEquals("缺项 = 自动", 0, ServerSettings.scanIntervalSeconds());
    }

    /** 自动档按两端分：集成服务端 1 秒（20 tick）、专用服 2 秒（40 tick）；手填秒数 × 20。 */
    @Test
    public void scanIntervalTicksFollowsDefaultsAndOverride() {
        assertEquals(20, CatalogTicker.scanIntervalTicks(false, 0));
        assertEquals(40, CatalogTicker.scanIntervalTicks(true, 0));
        assertEquals(140, CatalogTicker.scanIntervalTicks(false, 7));
        assertEquals(140, CatalogTicker.scanIntervalTicks(true, 7));
        assertEquals(6000, CatalogTicker.scanIntervalTicks(true, 300));
    }

    /** 文件不存在：写一份默认的 `settings.json` 出来（管理员第一次打开就知道有哪些字段）。 */
    @Test
    public void missingFileIsWrittenWithDefaults() throws Exception {
        reload();
        assertEquals(DropCapacity.DEFAULT_BYTES, ServerSettings.bytes());
        File file = new File(configDir(), "settings.json");
        assertTrue("首次读取应该落一份默认文件：" + file.getAbsolutePath(), file.isFile());
        assertFalse("不应再写旧文件名", new File(configDir(), "limit.json").exists());
        String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        assertTrue(text.contains("dropLimitBytes"));
        assertTrue(text.contains("rejectLimitBytes"));
        assertTrue(text.contains("dropFormats"));
        assertTrue(text.contains("hashThreads"));
        assertTrue(text.contains("scanIntervalSeconds"));
    }

    /**
     * 迁移：只有旧 `limit.json` 时，首次读取把**原文件**改名为 `settings.json`（内容逐字节不动），
     * 旧值照旧生效，旧文件消失；再 reset 读一次仍是同一份值。
     */
    @Test
    public void legacyLimitJsonIsMigratedToSettingsJson() throws Exception {
        String legacyJson = "{ \"dropLimitBytes\": 2147483648, \"storeLimitBytes\": 123456789,"
            + " \"rejectLimitBytes\": 1073741824, \"hashThreads\": 3, \"dropFormats\": [\"ogg\"] }";
        File legacy = new File(configDir(), "limit.json");
        assertTrue(configDir().isDirectory() || configDir().mkdirs());
        Files.write(legacy.toPath(), legacyJson.getBytes(StandardCharsets.UTF_8));
        reload();

        assertEquals(2147483648L, ServerSettings.bytes());
        assertEquals(123456789L, ServerSettings.storeBytes());
        assertEquals(1073741824L, ServerSettings.rejectBytes());
        assertEquals(3, ServerSettings.hashThreads());
        assertEquals("老文件没有 scanIntervalSeconds：按自动走", 0, ServerSettings.scanIntervalSeconds());
        File settings = new File(configDir(), "settings.json");
        assertTrue("旧文件应改名为 settings.json", settings.isFile());
        assertFalse("迁移后旧文件不应还在", legacy.exists());
        assertEquals("迁移不改内容（注释与旧字段都留着）", legacyJson,
            new String(Files.readAllBytes(settings.toPath()), StandardCharsets.UTF_8));

        reload();
        assertEquals("再次读取仍从 settings.json 取到同一个值", 2147483648L, ServerSettings.bytes());
        assertEquals(3, ServerSettings.hashThreads());
    }

    /** 两份都在：以 `settings.json` 为准，旧文件不被删、也不覆盖新文件。 */
    @Test
    public void bothFilesExistPrefersSettingsJson() throws Exception {
        assertTrue(configDir().isDirectory() || configDir().mkdirs());
        Files.write(new File(configDir(), "limit.json").toPath(),
            "{ \"dropLimitBytes\": 2147483648 }".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(configDir(), "settings.json").toPath(),
            "{ \"dropLimitBytes\": 3221225472 }".getBytes(StandardCharsets.UTF_8));
        reload();

        assertEquals(3221225472L, ServerSettings.bytes());
        assertTrue("旧文件留着不删", new File(configDir(), "limit.json").isFile());
        assertEquals("新文件不被旧文件覆盖", "{ \"dropLimitBytes\": 3221225472 }",
            new String(Files.readAllBytes(new File(configDir(), "settings.json").toPath()),
                StandardCharsets.UTF_8));
    }

    /**
     * 曲库上限：**缺项是 0（不限）**。
     *
     * <p>这条是给"老配置文件"的：文件里没有 storeLimitBytes 时，绝不能悄悄当成某个默认上限——
     * 那会让升级后突然"谁也传不上去"，而管理员什么也没改。
     */
    @Test
    public void storeLimitDefaultsToUnlimited() throws Exception {
        writeSettings("{ \"dropLimitBytes\": 1073741824 }");
        assertEquals(0L, ServerSettings.storeBytes());
    }

    /** 写了就认（5 GiB），与投放口的 san 化分开：曲库不套 1 GiB 的下限。 */
    @Test
    public void storeLimitIsHonoured() throws Exception {
        writeSettings("{ \"storeLimitBytes\": 5368709120 }");
        assertEquals(5368709120L, ServerSettings.storeBytes());
    }

    /**
     * 负数按 0（不限）：那是想写"不限"多敲了一个负号，不能因此变成"一首也传不上去"。
     * 服务端会记一行 WARN（`store limit negative`），但行为是放开而不是收紧。
     */
    @Test
    public void negativeStoreLimitMeansUnlimited() throws Exception {
        writeSettings("{ \"storeLimitBytes\": -1 }");
        assertEquals(0L, ServerSettings.storeBytes());
    }

    private File configDir() {
        return new File(tempDir.toFile(), Explainstone.MODID);
    }

    private void writeSettings(String json) throws Exception {
        File dir = configDir();
        assertTrue(dir.isDirectory() || dir.mkdirs());
        Files.write(new File(dir, "settings.json").toPath(), json.getBytes(StandardCharsets.UTF_8));
        reload();
    }

    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                delete(child);
            }
        }
        // 临时目录里的东西没有保留价值；删除失败也不该让测试红
        file.delete();
    }
}
