package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TrackId;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * `StoreFiles` 的落点与收尾：临时名、同卷、原子改名、重复内容不留第二份。
 *
 * <p>这几条钉住"算哈希"与"写副本"合成一遍之后的契约：先写临时名、算完才知道正式名，
 * 于是多了两个动作——"临时名唯一"与"收尾时目标可能已经有同一份内容"。这两处出错都不会崩，只会让 `store/` 里
 * 悄悄多出或丢掉文件，**列表照常**——正是那种"过几个月才发现盘里全是垃圾"的问题。
 */
public class StoreFilesTest {

    private static final String SHA1 = "0123456789abcdef0123456789abcdef01234567";

    private File originalConfigDir;
    private File tempDir;
    private TrackId id;

    @Before
    public void setUp() throws Exception {
        originalConfigDir = Explainstone.configDir;
        tempDir = Files.createTempDirectory("explainstone-storefiles").toFile();
        Explainstone.configDir = tempDir;
        id = TrackId.parseOrNull(SHA1);
        assertTrue(id != null);
    }

    @After
    public void tearDown() {
        Explainstone.configDir = originalConfigDir;
        delete(tempDir);
    }

    /** 临时文件必须落在 store/ 里、名字里带 `.ogg.copy`、两次取到的名字不能撞。 */
    @Test
    public void incomingIsUniqueAndSitsInStore() throws Exception {
        File first = StoreFiles.incoming();
        File second = StoreFiles.incoming();

        assertEquals("必须与最终落点同卷", StoreFiles.dir(), first.getParentFile());
        assertTrue("后缀要让扫描看不见", first.getName().endsWith(".ogg.copy"));
        assertNotEquals("并发时不能撞名", first.getName(), second.getName());
        assertTrue("store/ 目录要先建好（否则 FileOutputStream 直接失败）",
            StoreFiles.dir().isDirectory());
    }

    /** 收尾：临时文件变成 `store/<id>.ogg`，内容原样。 */
    @Test
    public void settleMovesTempToCanonicalName() throws Exception {
        File tmp = StoreFiles.incoming();
        Files.write(tmp.toPath(), "audio-bytes".getBytes(StandardCharsets.UTF_8));

        StoreFiles.settle(id, tmp);

        File target = new File(StoreFiles.dir(), SHA1 + ".ogg");
        assertTrue("临时文件必须已经变成正式名", target.isFile());
        assertFalse("临时文件不该留下", tmp.exists());
        assertEquals("audio-bytes", new String(Files.readAllBytes(target.toPath()),
            StandardCharsets.UTF_8));
    }

    /** 目标已经有同一份内容（同曲多块 / 内容已在库里）：只丢掉临时文件，不再多存一份。 */
    @Test
    public void settleDiscardsWhenTargetAlreadyThere() throws Exception {
        assertTrue(StoreFiles.dir().mkdirs() || StoreFiles.dir().isDirectory());
        File target = new File(StoreFiles.dir(), SHA1 + ".ogg");
        Files.write(target.toPath(), "already".getBytes(StandardCharsets.UTF_8));

        File tmp = StoreFiles.incoming();
        Files.write(tmp.toPath(), "already".getBytes(StandardCharsets.UTF_8));
        StoreFiles.settle(id, tmp);

        assertTrue("原有那份必须还在", target.isFile());
        assertFalse("临时文件必须被丢掉", tmp.exists());
        assertEquals("store/ 里这份内容只能有一个文件", 1, countEntitiesNamedLikeId());
    }

    /** 目标文件是 0 字节（上次崩在半路）：按"没有"处理，用新的盖上。 */
    @Test
    public void settleReplacesEmptyTarget() throws Exception {
        assertTrue(StoreFiles.dir().mkdirs() || StoreFiles.dir().isDirectory());
        File target = new File(StoreFiles.dir(), SHA1 + ".ogg");
        Files.write(target.toPath(), new byte[0]);

        File tmp = StoreFiles.incoming();
        byte[] payload = "fresh".getBytes(StandardCharsets.UTF_8);
        Files.write(tmp.toPath(), payload);
        StoreFiles.settle(id, tmp);

        assertEquals(payload.length, target.length());
        assertFalse(tmp.exists());
    }

    private int countEntitiesNamedLikeId() {
        String[] names = StoreFiles.dir().list();
        int count = 0;
        if (names != null) {
            for (String name : names) {
                if (name.startsWith(SHA1)) {
                    count++;
                }
            }
        }
        return count;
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
