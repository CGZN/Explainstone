package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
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
 * {@code limit.json} 的读取契约：**字段名、缺项取默认、坏文件回默认、越界抬到下限**。
 *
 * <p>这个文件是管理员唯一会手改的东西，而它的失败方式全是"静默"——写错一个字段名，服务端
 * 就当没写；把上限调得比下限还小，服务端会抬回去（并告警）。这两件事在游戏里都看不出来，
 * 只有"某天投放口突然满了"或者"明明设了 100G 还是 1G"时才被发现。所以在这里钉住。
 *
 * <p>测的是真文件：写进临时目录，改 {@code Explainstone.configDir} 再让
 * {@link DropLimit#reset()} 重新读一次。不走反射去调私有方法——那样测的是实现，不是契约。
 */
public class LimitJsonTest {

    private File originalConfigDir;
    private Path tempDir;

    @Before
    public void setUp() throws Exception {
        originalConfigDir = Explainstone.configDir;
        tempDir = Files.createTempDirectory("explainstone-limit");
        Explainstone.configDir = tempDir.toFile();
        DropLimit.reset();
    }

    @After
    public void tearDown() throws Exception {
        Explainstone.configDir = originalConfigDir;
        DropLimit.reset();
        delete(tempDir.toFile());
    }

    @Test
    public void fullFileIsHonoured() throws Exception {
        write("{ \"dropLimitBytes\": 2147483648, \"rejectLimitBytes\": 1073741824,"
            + " \"dropFormats\": [\"ogg\", \"opus\"] }");
        assertEquals(2147483648L, DropLimit.bytes());
        assertEquals(1073741824L, DropLimit.rejectBytes());
        assertEquals(DropFormats.DEFAULTS, DropLimit.formats());
    }

    /** 缺项取默认：4.2.5 之前写下的文件里没有 rejectLimitBytes 与 dropFormats。 */
    @Test
    public void missingFieldsFallBackToDefaults() throws Exception {
        write("{ \"dropLimitBytes\": 3221225472 }");
        assertEquals(3221225472L, DropLimit.bytes());
        assertEquals(DropCapacity.DEFAULT_REJECT_BYTES, DropLimit.rejectBytes());
        assertEquals(DropFormats.DEFAULTS, DropLimit.formats());
    }

    /** 填得比下限还小：抬到下限（否则投放口一启动就"满"）。 */
    @Test
    public void tooSmallLimitIsRaisedToTheFloor() throws Exception {
        write("{ \"dropLimitBytes\": 1, \"rejectLimitBytes\": 1 }");
        assertEquals(DropCapacity.MIN_BYTES, DropLimit.bytes());
        assertEquals(DropCapacity.MIN_REJECT_BYTES, DropLimit.rejectBytes());
    }

    /** 坏 JSON 不让服务端起不来：三项都回默认。 */
    @Test
    public void corruptFileFallsBackToDefaults() throws Exception {
        write("{ this is not json");
        assertEquals(DropCapacity.DEFAULT_BYTES, DropLimit.bytes());
        assertEquals(DropCapacity.DEFAULT_REJECT_BYTES, DropLimit.rejectBytes());
        assertEquals(DropFormats.DEFAULTS, DropLimit.formats());
    }

    /** 写了本构建不认的格式：收窄到能做的那些，而不是"全都不收"。 */
    @Test
    public void unknownFormatsAreNarrowed() throws Exception {
        write("{ \"dropFormats\": [\"mp3\", \"ogg\"] }");
        List<String> formats = DropLimit.formats();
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
        write("{ \"hashThreads\": 4 }");
        assertEquals(4, DropLimit.hashThreads());

        write("{ \"hashThreads\": 0 }");
        assertEquals("0 = 自动", 0, DropLimit.hashThreads());

        write("{ \"hashThreads\": -3 }");
        assertEquals("负数当自动", 0, DropLimit.hashThreads());

        write("{ \"hashThreads\": 99 }");
        assertEquals("上限 8：再多只会让磁盘排队", 8, DropLimit.hashThreads());

        write("{ \"dropLimitBytes\": 1073741824 }");
        assertEquals("缺项 = 自动", 0, DropLimit.hashThreads());
    }

    /** 文件不存在：写一份默认出来（管理员第一次打开就知道有哪些字段）。 */
    @Test
    public void missingFileIsWrittenWithDefaults() throws Exception {
        assertEquals(DropCapacity.DEFAULT_BYTES, DropLimit.bytes());
        File file = new File(new File(tempDir.toFile(), Explainstone.MODID), "limit.json");
        assertTrue("首次读取应该落一份默认文件：" + file.getAbsolutePath(), file.isFile());
        String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        assertTrue(text.contains("dropLimitBytes"));
        assertTrue(text.contains("rejectLimitBytes"));
        assertTrue(text.contains("dropFormats"));
    }

    private void write(String json) throws Exception {
        File dir = new File(tempDir.toFile(), Explainstone.MODID);
        assertTrue(dir.isDirectory() || dir.mkdirs());
        Files.write(new File(dir, "limit.json").toPath(), json.getBytes(StandardCharsets.UTF_8));
        DropLimit.reset();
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

    /**
     * 曲库上限：**缺项是 0（不限）**。
     *
     * <p>这条是给"老 limit.json"的：文件里没有 storeLimitBytes 时，绝不能悄悄当成某个默认上限——
     * 那会让升级后突然"谁也传不上去"，而管理员什么也没改。
     */
    @Test
    public void storeLimitDefaultsToUnlimited() throws Exception {
        write("{ \"dropLimitBytes\": 1073741824 }");
        assertEquals(0L, DropLimit.storeBytes());
    }

    /** 写了就认（5 GiB），与投放口的 san 化分开：曲库不套 1 GiB 的下限。 */
    @Test
    public void storeLimitIsHonoured() throws Exception {
        write("{ \"storeLimitBytes\": 5368709120 }");
        assertEquals(5368709120L, DropLimit.storeBytes());
    }

    /**
     * 负数按 0（不限）：那是想写"不限"多敲了一个负号，不能因此变成"一首也传不上去"。
     * 服务端会记一行 WARN（`store limit negative`），但行为是放开而不是收紧。
     */
    @Test
    public void negativeStoreLimitMeansUnlimited() throws Exception {
        write("{ \"storeLimitBytes\": -1 }");
        assertEquals(0L, DropLimit.storeBytes());
    }
}
