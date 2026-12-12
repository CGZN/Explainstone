package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * {@link DropStore#purge()}：一次清空**投放口与拒收区两处**。
 *
 * <p>守的是三条边界（其余判据在 {@code DropCapacity} 的单测里）：
 * <ul>
 *   <li>两处都要清——只清投放口，拒收区里的失败品会一直占到它自己的上限；</li>
 *   <li>投放口只删受管文件（{@code .ogg} / {@code .ogg.copy}），管理员放的说明书不碰；</li>
 *   <li>拒收区删全部普通文件、**不递归**——子目录不是我们放的，也不在上限统计口径里。</li>
 * </ul>
 */
public class DropStorePurgeTest {

    private File root;

    /** configDir 指到临时目录，类跑完还原原值并删掉（原来每用例建一个、再删掉）。 */
    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    @Before
    public void setUp() throws IOException {
        root = CONFIG.root();
    }

    @After
    public void tearDown() {
        // 只清这个测试自己造的两层目录（不递归进任何别的地方）
        File mod = new File(root, Explainstone.MODID);
        clearDirectFiles(new File(mod, "music"));
        File reject = new File(mod, "rejected");
        clearDirectFiles(reject);
        File[] subs = reject.listFiles();
        if (subs != null) {
            for (File sub : subs) {
                clearDirectFiles(sub);
                sub.delete();
            }
        }
        // 目录本身留着：下一个用例还要用同一个 root（目录与 configDir 由 CONFIG 收）
    }

    /** 只删这一层里的普通文件；子目录留给调用方自己处理。 */
    private static void clearDirectFiles(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file.isFile()) {
                file.delete();
            }
        }
    }

    private static File file(File dir, String name, String content) throws IOException {
        assertTrue("测试目录应当能建出来：" + dir, dir.isDirectory() || dir.mkdirs());
        File target = new File(dir, name);
        Files.write(target.toPath(), content.getBytes("UTF-8"));
        return target;
    }

    private static File musicDir() {
        return CatalogStore.musicDir();
    }

    private static File rejectDir() {
        return DropStore.rejectDir();
    }

    @Test
    public void purgeClearsBothDropAndReject() throws Exception {
        File a = file(musicDir(), "a.ogg", "aaa");
        File b = file(musicDir(), "b.ogg.copy", "bbbb");
        File notes = file(musicDir(), "notes.txt", "read me");
        File x = file(rejectDir(), "x.mp3", "xxxxx");
        File y = file(rejectDir(), "y.ogg", "yyyyyy");

        DropStore.PurgeResult result = DropStore.purge();

        assertEquals("投放口删掉 .ogg 与 .ogg.copy 两份", 2, result.files);
        assertEquals("拒收区删掉全部普通文件", 2, result.rejectFiles);
        assertEquals("字节按实际删掉的那几份算", 3L + 4L, result.bytes);
        assertEquals("拒收区字节同样只算删掉的", 5L + 6L, result.rejectBytes);
        assertFalse("投放口的 .ogg 应当没了", a.exists());
        assertFalse("半成品 .ogg.copy 也受管", b.exists());
        assertTrue("管理员放的说明书不归我们管，必须留着", notes.exists());
        assertFalse("拒收区的 mp3 也要清掉", x.exists());
        assertFalse("拒收区的 ogg 同样清掉", y.exists());
    }

    @Test
    public void purgeOnMissingDirectoriesIsNoOp() {
        // 两处目录都不存在：命令不该因为"没东西"而失败
        DropStore.PurgeResult result = DropStore.purge();

        assertTrue(result.clearedNothing());
        assertEquals(0, result.files);
        assertEquals(0, result.rejectFiles);
    }

    @Test
    public void purgeRejectDoesNotRecurseIntoSubdirectories() throws Exception {
        File keep = new File(rejectDir(), "keep");
        File inner = file(keep, "inner.ogg", "inner");
        File top = file(rejectDir(), "top.ogg", "top");

        DropStore.PurgeResult result = DropStore.purge();

        assertEquals("只数这一层的普通文件", 1, result.rejectFiles);
        assertFalse("这一层的文件被删掉", top.exists());
        assertTrue("子目录本身不是我们放的，不删", keep.isDirectory());
        assertTrue("子目录里的东西更不该动", inner.exists());
    }
}
