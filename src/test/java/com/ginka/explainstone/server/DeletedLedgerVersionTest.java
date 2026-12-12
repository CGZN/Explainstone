package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DeletedTracks;
import com.ginka.explainstone.media.TrackId;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * 删过账本的**版本语义**：什么时候是 0、什么时候是 1、抹掉之后怎么走。
 *
 * <p>为什么要单独钉：版本号决定"客户端要不要重新要一份账本"。读盘时那条规则很微妙——
 * **文件里本来有东西，第一份推送就该发出去**，所以版本一开始就是 1 而不是 0；反过来，
 * 空账本必须是 0，否则每个客户端一进服就白问一次。这条规则原来散在
 * `CatalogStore.ensureLoaded` 里，前两轮把它收进了 `DeletedLedger.load()`，这里把它钉住。
 */
public class DeletedLedgerVersionTest {

    private static final String SHA1 = "0123456789abcdef0123456789abcdef01234567";

    private File originalConfigDir;
    private File tempDir;
    private TrackId id;

    @Before
    public void setUp() throws Exception {
        originalConfigDir = Explainstone.configDir;
        tempDir = Files.createTempDirectory("explainstone-deleted").toFile();
        Explainstone.configDir = tempDir;
        id = TrackId.parseOrNull(SHA1);
        assertTrue(id != null);
        DeletedLedger.clear();
    }

    @After
    public void tearDown() {
        DeletedLedger.clear();
        Explainstone.configDir = originalConfigDir;
        delete(tempDir);
    }

    /** 空账本：版本 0（客户端不必问）。 */
    @Test
    public void emptyLedgerStartsAtZero() {
        DeletedLedger.load(new DeletedTracks());
        assertEquals(0, DeletedLedger.version());
        assertTrue(DeletedLedger.isEmpty());
    }

    /** 读盘读到非空账本：版本**从 1 起**，第一份推送才会发出去。 */
    @Test
    public void loadedLedgerStartsAtOne() {
        DeletedTracks loaded = new DeletedTracks();
        loaded.record(id, "gone.ogg");
        DeletedLedger.load(loaded);

        assertEquals("文件里本来有东西，第一份推送就该发", 1, DeletedLedger.version());
        assertFalse(DeletedLedger.isEmpty());
        assertTrue(DeletedLedger.contains(id));
    }

    /** 记一条 / 抹一条 / 显式 bump：版本只由 bump 推，与内容变没变无关（内容变化由调用方决定何时 bump）。 */
    @Test
    public void versionMovesOnlyWhenBumped() {
        DeletedLedger.load(new DeletedTracks());
        DeletedLedger.record(id, "gone.ogg");
        assertEquals("记一条不自动推版本——推送时机由调用方决定", 0, DeletedLedger.version());

        DeletedLedger.bump();
        assertEquals(1, DeletedLedger.version());

        assertTrue("同一份内容以同名回来了，抹得掉", DeletedLedger.forget(id));
        assertFalse(DeletedLedger.contains(id));
    }

    /** 换存档：整份作废，版本回到 0（否则下一个世界的客户端会白问一次）。 */
    @Test
    public void clearResetsVersion() {
        DeletedTracks loaded = new DeletedTracks();
        loaded.record(id, "gone.ogg");
        DeletedLedger.load(loaded);
        DeletedLedger.bump();

        DeletedLedger.clear();

        assertEquals(0, DeletedLedger.version());
        assertTrue(DeletedLedger.isEmpty());
    }

    private static void delete(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                delete(child);
            }
        }
        file.delete();
    }
}
