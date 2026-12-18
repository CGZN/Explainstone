package com.ginka.explainstone.server;

import com.ginka.explainstone.media.TestOggPages;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 4.3.14：`store/` 的孤儿清扫——**挪进 `rejected/`，不是删**。
 *
 * <p>三类文件是这条路的全部输入，各自都要有一条"不挪"的边界：
 * <ul>
 *   <li>索引引用着的实体：留着（挪走等于下架一首歌）；</li>
 *   <li>没被引用的实体 / 半成品 / 怪名字：挪进 `rejected/`（可能是事故现场，管理员还要看）；</li>
 *   <li>正在写（mtime 在 settle 窗口内）与"索引不可信"：一个都不碰。</li>
 * </ul>
 */
public class StoreOrphanSweepTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";

    /** 把文件 mtime 往前拨，绕过 `DropStore.isSettling` 的"可能还在写"窗口。 */
    private static final long OLD_MS = 60L * 1000L;

    private static File root;

    /** configDir 指到临时目录，类跑完还原原值并删掉（原来各自置 null + 删目录）。 */
    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    @BeforeClass
    public static void setUp() throws Exception {
        root = CONFIG.root();
    }

    @AfterClass
    public static void tearDown() {
        // 临时目录与 configDir 由 CONFIG 收：它还原成**原值**，而不是置 null
        CatalogStore.reset();
    }

    /** 每个用例自己开局：清空这个临时目录里的数据文件，再把内存状态归零。 */
    private static void clean() {
        CatalogStore.reset();
        File dir = configDir();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isDirectory()) {
                    deleteTree(file);
                } else {
                    file.delete();
                }
            }
        }
        dir.mkdirs();
    }

    /** 只删这个测试自己造的目录（不在系统目录上做递归删除）。 */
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

    private static File configDir() {
        return new File(root, Explainstone.MODID);
    }

    private static File storeDir() {
        return new File(configDir(), "store");
    }

    private static File rejectDir() {
        return new File(configDir(), "rejected");
    }

    /** 一页能被 {@code OggCodec.detect} 认出来的最小 Vorbis 页。 */
    private static byte[] vorbisPage() {
        byte[] bytes = new byte[64];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;
        bytes[26] = 1;
        bytes[27] = 7;
        byte[] packet = {1, 'v', 'o', 'r', 'b', 'i', 's'};
        System.arraycopy(packet, 0, bytes, 28, packet.length);
        return TestOggPages.seal(bytes, 35);
    }

    private static File storeFile(String name, byte[] content) throws Exception {
        File dir = storeDir();
        assertTrue(dir.isDirectory() || dir.mkdirs());
        File file = new File(dir, name);
        Files.write(file.toPath(), content);
        return file;
    }

    /** 写一份只有一条 `put` 的索引：A 是"被引用"的那一首。 */
    private static void indexWithA() throws Exception {
        Files.write(CatalogIndex.file().toPath(),
            ("{\"op\":\"v\",\"v\":1}\n"
                + "{\"op\":\"put\",\"id\":\"" + HEX_A + "\",\"name\":\"a.ogg\",\"size\":64,"
                + "\"durationMs\":0,\"codec\":\"vorbis\",\"mtimeMs\":0,\"addedAt\":0}\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    private static boolean hasFileNamed(File dir, String name) {
        String[] names = dir.list();
        return names != null && Arrays.asList(names).contains(name);
    }

    /**
     * 索引引用着的留着；没人引用的实体、复制中间文件、`store/` 里不该出现的怪文件都挪走。
     */
    @Test
    public void sweepKeepsIndexedEntityAndMovesOrphans() throws Exception {
        clean();
        long old = System.currentTimeMillis() - OLD_MS;
        storeFile(HEX_A + ".ogg", vorbisPage());                 // 索引里有 → 留
        File orphan = storeFile(HEX_B + ".ogg", vorbisPage());   // 没引用 → 挪
        File copy = storeFile(HEX_A + ".ogg.copy", vorbisPage());// 复制残片 → 挪
        File stray = storeFile("backup.mp3", new byte[] {1, 2}); // 怪名字 → 挪
        // 三份都要"老"到不在 settle 窗口里：否则会被当成"可能还在写"，这一轮跳过
        orphan.setLastModified(old);
        copy.setLastModified(old);
        stray.setLastModified(old);
        indexWithA();
        CatalogStore.reset();

        assertTrue(CatalogStore.isTrusted());
        assertEquals(1, CatalogStore.size());

        CatalogStore.OrphanSweep result = CatalogStore.sweepOrphans("test");
        assertEquals("B / copy / backup.mp3 三份都该进 rejected/", 3, result.moved);
        assertEquals("只有 A 该留下", 1, result.kept);
        assertEquals(0, result.failed);

        assertTrue("被索引引用的实体不能挪走", new File(storeDir(), HEX_A + ".ogg").isFile());
        assertFalse(orphan.isFile());
        assertFalse(copy.isFile());
        assertFalse(stray.isFile());
        assertTrue(hasFileNamed(rejectDir(), HEX_B + ".ogg"));
        assertTrue(hasFileNamed(rejectDir(), HEX_A + ".ogg.copy"));
        assertTrue(hasFileNamed(rejectDir(), "backup.mp3"));
        // 列表不受影响：这是清扫，不是下架
        assertEquals(1, CatalogStore.size());
    }

    /**
     * 索引丢了（`indexMissing`）时**一个实体都不挪**：那时"索引里没有"不等于"没人要"。
     *
     * <p>残片与索引无关，照常挪——它们在什么状态下都不是数据。
     */
    @Test
    public void sweepLeavesEntitiesAloneWhenIndexIsLost() throws Exception {
        clean();
        File one = storeFile(HEX_A + ".ogg", vorbisPage());
        File two = storeFile(HEX_B + ".ogg", vorbisPage());
        File part = storeFile(HEX_A + ".abcdef12.ogg.part", vorbisPage());
        part.setLastModified(System.currentTimeMillis() - OLD_MS);

        CatalogStore.reset();
        assertFalse("索引不在、store 有实体：闸必须触发", CatalogStore.isTrusted());
        assertTrue(CatalogStore.indexMissing());

        CatalogStore.OrphanSweep result = CatalogStore.sweepOrphans("test");
        assertEquals("只该挪走那个残片", 1, result.moved);
        assertEquals("两份实体都必须原地留着", 2, result.kept);
        assertTrue(one.isFile());
        assertTrue(two.isFile());
        assertFalse(part.isFile());
        assertTrue(hasFileNamed(rejectDir(), part.getName()));
    }

    /** 正在写的半成品不碰：挪走就是把一次复制 / 上传打断（mtime 在窗口内）。 */
    @Test
    public void sweepLeavesFilesThatAreStillBeingWritten() throws Exception {
        clean();
        storeFile(HEX_A + ".ogg", vorbisPage());
        File copy = storeFile(HEX_A + ".ogg.copy", vorbisPage()); // mtime = 现在
        indexWithA();
        CatalogStore.reset();
        assertTrue(CatalogStore.isTrusted());

        CatalogStore.OrphanSweep result = CatalogStore.sweepOrphans("test");
        assertEquals(0, result.moved);
        assertTrue("还在写的中间文件不能动", copy.isFile());
        assertFalse("没有任何东西该被挪走", rejectDir().isDirectory() && hasFileNamed(rejectDir(), copy.getName()));
    }
}
