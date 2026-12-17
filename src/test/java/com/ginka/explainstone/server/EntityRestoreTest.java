package com.ginka.explainstone.server;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 实体补拷贝走后台线程，但对外契约不变：
 * <ul>
 *   <li>实体缺失、投放口有原件：{@link CatalogStore#ensureEntity} 受理并最终把
 *       `store/<id>.ogg` 补成与原件相同的内容，临时文件不留下；</li>
 *   <li>没有原件 / 原件是 0 字节 / id 为空：不受理，也不生成实体。</li>
 * </ul>
 *
 * <p>「不在 tick 线程上拷贝」由实现里的 {@code RESTORE_EXECUTOR} 保证；这里钉的是它接管后
 * 调用方仍能看到的最终结果（补上、不补、就绪后再问）。
 */
public class EntityRestoreTest {

    private static final String HEX_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String HEX_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String HEX_C = "cccccccccccccccccccccccccccccccccccccccc";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    @Before
    public void setUp() throws Exception {
        clean();
    }

    @AfterClass
    public static void tearDown() {
        CatalogStore.reset();
    }

    private static File configDir() {
        return new File(CONFIG.root(), Explainstone.MODID);
    }

    private static void clean() {
        CatalogStore.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
    }

    private static void deleteTree(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isDirectory()) {
                    deleteTree(file);
                }
                file.delete();
            }
        }
        dir.delete();
    }

    private static File writeMusic(String name, byte[] bytes) throws Exception {
        File dir = CatalogStore.musicDir();
        dir.mkdirs();
        File file = new File(dir, name);
        Files.write(file.toPath(), bytes);
        return file;
    }

    private static boolean waitFor(File file, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile() && file.length() > 0L) {
                return true;
            }
            Thread.sleep(10L);
        }
        return file.isFile() && file.length() > 0L;
    }

    private static int countCopies() {
        File store = CatalogStore.audioDir();
        String[] names = store.isDirectory() ? store.list() : null;
        if (names == null) {
            return 0;
        }
        int count = 0;
        for (String name : names) {
            if (name.endsWith(".ogg.copy")) {
                count++;
            }
        }
        return count;
    }

    /** 有原件：受理后后台补出同字节实体，临时 `.copy` 不留下；就绪后再问直接 true。 */
    @Test
    public void restoresEntityInBackgroundAndLeavesNoTemp() throws Exception {
        byte[] bytes = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
        writeMusic("restore.ogg", bytes);
        TrackId id = TrackId.parseOrNull(HEX_A);
        File target = new File(CatalogStore.audioDir(), HEX_A + ".ogg");

        assertTrue("有原件时受理补拷贝", CatalogStore.ensureEntity(id, "restore.ogg"));
        assertTrue("后台应把实体补出来", waitFor(target, 5000L));
        assertArrayEquals("补出来的字节应与原件相同", bytes, Files.readAllBytes(target.toPath()));
        waitCopiesGone();
        assertTrue("实体已就绪时再问仍为 true", CatalogStore.ensureEntity(id, "restore.ogg"));
    }

    /** 没有原件 / 0 字节原件 / id 为空：不受理，也不生成实体。 */
    @Test
    public void refusesWithoutUsableSource() throws Exception {
        TrackId missingId = TrackId.parseOrNull(HEX_B);
        assertFalse(CatalogStore.ensureEntity(missingId, "nope.ogg"));
        assertFalse(new File(CatalogStore.audioDir(), HEX_B + ".ogg").isFile());

        writeMusic("empty.ogg", new byte[0]);
        TrackId emptyId = TrackId.parseOrNull(HEX_C);
        assertFalse("0 字节当还在拷贝，不补", CatalogStore.ensureEntity(emptyId, "empty.ogg"));
        assertFalse(new File(CatalogStore.audioDir(), HEX_C + ".ogg").isFile());

        assertFalse(CatalogStore.ensureEntity(null, "restore.ogg"));
    }

    private static void waitCopiesGone() throws Exception {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline && countCopies() > 0) {
            Thread.sleep(10L);
        }
        assertTrue("拷贝结束不应留下 .copy 临时文件", countCopies() == 0);
    }
}
