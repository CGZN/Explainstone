package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.UUID;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TrackId;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * 上传临时文件的**落点契约**：`store/<id>.<上传者 8 位>.ogg.part`。
 *
 * <p>为什么单独钉它：这里出过错，而且是"两个人同时传同一首歌"才会踩到的那种——只按内容哈希
 * 命名时两人的 `.part` 会撞在一起，一个 `begin()` 先删掉对方的文件、先完成的那次再 `move` 走，
 * Windows 上对方的 move 失败（莫名其妙的 IO_ERROR），Linux 上对方最后找不到残片（NOT_OGG）。
 * 内容本身不会错，错的是两个人的回话。所以这里把"每人一份"这件事钉死。
 *
 * <p>另外两条也靠它：文件名以 `.ogg.part` 结尾（扫描看不见它、清扫把它当半成品），以及
 * 落在 `store/` 里（同一个卷，收尾时才能原子改名成 `<id>.ogg`）。
 */
public class UploadPartFileTest {

    private static final String SHA1 = "0123456789abcdef0123456789abcdef01234567";

    private File originalConfigDir;
    private File tempDir;
    private TrackId id;

    @Before
    public void setUp() throws Exception {
        originalConfigDir = Explainstone.configDir;
        tempDir = Files.createTempDirectory("explainstone-part").toFile();
        Explainstone.configDir = tempDir;
        id = TrackId.parseOrNull(SHA1);
        assertTrue("测试用的 sha1 必须能解析", id != null);
    }

    @After
    public void tearDown() {
        Explainstone.configDir = originalConfigDir;
        delete(tempDir);
    }

    @Test
    public void partLivesInStoreWithOwnerTag() {
        UUID owner = UUID.fromString("11111111-2222-3333-4444-555555555555");
        File part = UploadStore.partFile(id, owner);

        assertEquals("落点必须是 store/（收尾时同卷原子改名）",
            CatalogStore.audioDir(), part.getParentFile());
        assertEquals("文件名 = <id>.<上传者 8 位>.ogg.part",
            SHA1 + ".11111111.ogg.part", part.getName());
        assertTrue("必须以 .ogg.part 结尾：扫描看不见、清扫当半成品",
            part.getName().endsWith(".ogg.part"));
    }

    /** 两个玩家同时传同一首歌：两份临时文件不能撞。 */
    @Test
    public void differentOwnersNeverCollide() {
        File a = UploadStore.partFile(id, UUID.randomUUID());
        File b = UploadStore.partFile(id, UUID.randomUUID());
        assertNotEquals("同一首、不同上传者必须落到不同文件", a.getName(), b.getName());
    }

    /** 同一个上传者重传同一首：必须是同一个文件（续传要能接上自己那份）。 */
    @Test
    public void sameOwnerIsStable() {
        UUID owner = UUID.randomUUID();
        assertEquals(UploadStore.partFile(id, owner).getPath(),
            UploadStore.partFile(id, owner).getPath());
    }

    /** 没有上传者（旧会话 / 异常路径）：不许 NPE，落到确定的占位名。 */
    @Test
    public void nullOwnerFallsBackToAPlaceholder() {
        File part = UploadStore.partFile(id, null);
        assertTrue("空上传者也要给出确定名字", part.getName().endsWith(".unknown0.ogg.part"));
        assertFalse(part.getName().contains("-"));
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
