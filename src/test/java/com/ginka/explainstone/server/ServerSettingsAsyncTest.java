package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.DropFormats;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 决策 DN 第 4 批：{@code ServerSettings} 首次加载移出主线程。
 *
 * <p>钉住四件事：加载完成前 getter 只返回默认值、不隐式读盘；后台加载只入队任务，
 * 结果必须由 {@link ServerSettings#applyLoaded()} 在主线程应用；reset / 会话代次推进后旧任务
 * 既不写默认文件也不改当前值；迁移与写默认文件都在加载任务里完成。
 */
public class ServerSettingsAsyncTest {

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;
    private File configDir;
    private ManualTasks.ManualQueue queue;

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        configDir = new File(root, Explainstone.MODID);
        deleteTree(configDir);
        assertTrue(configDir.isDirectory() || configDir.mkdirs());
        queue = new ManualTasks.ManualQueue();
        ServerSettings.setTaskQueueForTest(queue);
        ServerSettings.reset();
    }

    @After
    public void tearDown() {
        ServerSettings.setTaskQueueForTest(null);
        ServerSettings.reset();
    }

    @Test
    public void gettersUseDefaultsAndNeverTouchDiskBeforeLoad() throws Exception {
        File settings = new File(configDir, "settings.json");
        assertEquals(DropCapacity.DEFAULT_BYTES, ServerSettings.bytes());
        assertEquals(0L, ServerSettings.storeBytes());
        assertEquals(DropCapacity.DEFAULT_REJECT_BYTES, ServerSettings.rejectBytes());
        assertEquals(DropFormats.DEFAULTS, ServerSettings.formats());
        assertEquals(0, ServerSettings.hashThreads());
        assertEquals(0, ServerSettings.scanIntervalSeconds());
        assertFalse("加载完成前 getter 不得隐式创建 settings.json", settings.exists());

        ServerSettings.loadAsync();
        assertEquals("loadAsync 只排任务，不读盘", 1, queue.size());
        assertFalse(settings.exists());

        queue.runAll();
        assertTrue("默认文件由后台加载任务写出", settings.isFile());
        assertEquals("applyLoaded 之前仍按默认值运行", DropCapacity.DEFAULT_BYTES,
            ServerSettings.bytes());

        ServerSettings.applyLoaded();
        assertEquals(DropCapacity.DEFAULT_BYTES, ServerSettings.bytes());
    }

    @Test
    public void loadedValuesOnlyApplyOnMainThreadApplyLoaded() throws Exception {
        writeSettings("{ \"dropLimitBytes\": 2147483648, \"storeLimitBytes\": 123456789,"
            + " \"rejectLimitBytes\": 1073741824, \"hashThreads\": 3,"
            + " \"scanIntervalSeconds\": 7 }");
        ServerSettings.reset();
        ServerSettings.loadAsync();
        assertEquals(1, queue.size());

        queue.runAll();
        assertEquals("后台读完但未 applyLoaded，仍返回默认值", DropCapacity.DEFAULT_BYTES,
            ServerSettings.bytes());
        assertEquals(0, ServerSettings.hashThreads());
        assertEquals(0, ServerSettings.scanIntervalSeconds());

        ServerSettings.applyLoaded();
        assertEquals(2147483648L, ServerSettings.bytes());
        assertEquals(123456789L, ServerSettings.storeBytes());
        assertEquals(1073741824L, ServerSettings.rejectBytes());
        assertEquals(3, ServerSettings.hashThreads());
        assertEquals(7, ServerSettings.scanIntervalSeconds());
    }

    @Test
    public void resetDiscardsPendingLoadWithoutWritingDefaultFile() throws Exception {
        File settings = new File(configDir, "settings.json");
        ServerSettings.loadAsync();
        assertEquals(1, queue.size());
        // 加载任务还没跑就换存档：旧代次任务必须放弃，连默认文件都不能写
        ServerSettings.reset();
        queue.runAll();
        ServerSettings.applyLoaded();
        assertFalse("旧代次加载不得写默认文件", settings.exists());
        assertEquals(DropCapacity.DEFAULT_BYTES, ServerSettings.bytes());
    }

    @Test
    public void resetAfterLoadCompletedDiscardsStaleResult() throws Exception {
        writeSettings("{ \"dropLimitBytes\": 2147483648, \"hashThreads\": 3 }");
        ServerSettings.reset();
        ServerSettings.loadAsync();
        queue.runAll();
        ServerSettings.reset();
        ServerSettings.applyLoaded();
        assertEquals("reset 后应用旧结果必须被丢弃", DropCapacity.DEFAULT_BYTES,
            ServerSettings.bytes());
        assertEquals(0, ServerSettings.hashThreads());
    }

    @Test
    public void epochAdvanceDiscardsStaleResultAndNewLoadStillWorks() throws Exception {
        writeSettings("{ \"dropLimitBytes\": 2147483648, \"hashThreads\": 3 }");
        ServerSettings.reset();
        ServerSettings.loadAsync();
        queue.runAll();
        ServerSessionEpoch.advance();
        ServerSettings.applyLoaded();
        assertEquals("旧会话代次的结果不得应用", DropCapacity.DEFAULT_BYTES,
            ServerSettings.bytes());

        ServerSettings.reset();
        ServerSettings.loadAsync();
        queue.runAll();
        ServerSettings.applyLoaded();
        assertEquals("新会话代次的加载正常生效", 2147483648L, ServerSettings.bytes());
        assertEquals(3, ServerSettings.hashThreads());
    }

    @Test
    public void legacyMigrationRunsInsideQueuedLoad() throws Exception {
        String legacyJson = "{ \"dropLimitBytes\": 2147483648, \"hashThreads\": 3 }";
        File legacy = new File(configDir, "limit.json");
        Files.write(legacy.toPath(), legacyJson.getBytes(StandardCharsets.UTF_8));
        ServerSettings.reset();

        ServerSettings.loadAsync();
        assertTrue("入队后还没迁移", legacy.isFile());
        assertFalse(new File(configDir, "settings.json").exists());
        assertEquals("迁移前仍按默认值", DropCapacity.DEFAULT_BYTES, ServerSettings.bytes());

        queue.runAll();
        File settings = new File(configDir, "settings.json");
        assertTrue("迁移在后台加载任务里完成", settings.isFile());
        assertFalse("旧文件迁移后消失", legacy.exists());
        assertEquals("未 applyLoaded 前仍按默认值", DropCapacity.DEFAULT_BYTES,
            ServerSettings.bytes());

        ServerSettings.applyLoaded();
        assertEquals(2147483648L, ServerSettings.bytes());
        assertEquals(3, ServerSettings.hashThreads());
    }

    @Test
    public void realWorkerIsNamedDaemonAndCompletesLoad() throws Exception {
        assertEquals("explainstone-settings", ServerSettings.THREAD_NAME);
        writeSettings("{ \"dropLimitBytes\": 2147483648, \"hashThreads\": 3 }");
        ServerSettings.setTaskQueueForTest(null);
        ServerSettings.reset();
        ServerSettings.loadAsync();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            ServerSettings.applyLoaded();
            if (ServerSettings.bytes() == 2147483648L) {
                break;
            }
            Thread.sleep(10L);
        }
        assertEquals("固定名后台线程应完成加载", 2147483648L, ServerSettings.bytes());
        assertEquals(3, ServerSettings.hashThreads());
    }

    private void writeSettings(String json) throws Exception {
        assertTrue(configDir.isDirectory() || configDir.mkdirs());
        Files.write(new File(configDir, "settings.json").toPath(),
            json.getBytes(StandardCharsets.UTF_8));
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    deleteTree(child);
                } else {
                    child.delete();
                }
            }
        }
        file.delete();
    }
}
