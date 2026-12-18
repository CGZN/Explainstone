package com.ginka.explainstone.server;

import com.ginka.explainstone.media.TestOggPages;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * `/es adoptcache`（U34）：**把 `cache/` 里曲库没有的内容收进 `store/`**。
 *
 * <p>这条路上有三件事必须一起成立，缺一条就白做：
 * <ol>
 *   <li>登记：曲库里多出这个 id（名字取自历史，没有就挂 `<sha1>.ogg`）；</li>
 *   <li>实体在 `store/`：否则下一次 {@code sweepOrphans} 会把它当孤儿挪进 {@code rejected/}；</li>
 *   <li>缓存那份删掉（"移动"）：否则同一份内容占两处，命令的语义就变成"复制"。</li>
 * </ol>
 *
 * <p>反向的两条同样必须成立：**曲库已有的不重复登记**（也不删缓存）、
 * **不合规的留在原地**（{@code cache/} 不是我们的目录，替玩家删是越界）。
 */
public class CacheAdoptTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";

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

    private static File cacheDir() {
        return new File(configDir(), Explainstone.CACHE_DIR);
    }

    private static File storeDir() {
        return new File(configDir(), Explainstone.STORE_DIR);
    }

    private static File musicDir() {
        return new File(configDir(), Explainstone.MUSIC_DIR);
    }

    /**
     * 一个能被 {@code OggCodec.detect} 认出是 Vorbis 的最小文件；{@code marker} 让每份内容不同。
     *
     * <p>内容一样的两份字节会被内容寻址判成同一首（同一个 sha1），测"两首"就永远差一首。
     * 标志字节写在页头之后，不影响编码判定。
     */
    private static byte[] vorbisPage(int marker) {
        byte[] bytes = new byte[64];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;            // 页版本必须是 0
        bytes[26] = 1;           // 段表长度
        bytes[27] = 30;          // 第一个包 30 字节（完整 Vorbis 标识头），且在本页内结束
        byte[] packet = TestOggPages.vorbisHead();
        System.arraycopy(packet, 0, bytes, 28, packet.length);
        bytes[60] = (byte) marker;
        return TestOggPages.seal(bytes, 58);
    }

    private static File put(File dir, String name, byte[] content) throws Exception {
        if (!dir.isDirectory() && !dir.mkdirs()) {
            fail("建不出目录 " + dir);
        }
        File file = new File(dir, name);
        Files.write(file.toPath(), content);
        return file;
    }

    /** 反复推进哈希队列直到它跑空（真实驱动是每 tick 一次，这里按 5ms 轮询把等待压短）。 */
    private static void pumpUntilIdle() throws Exception {
        long deadline = System.currentTimeMillis() + 15000L;
        while (System.currentTimeMillis() < deadline) {
            CatalogStore.pumpHashQueue(false);
            if (CatalogStore.hashQueueIdle()) {
                return;
            }
            Thread.sleep(5L);
        }
        fail("哈希队列 15 秒内没跑空");
    }

    @Test
    public void adoptsCacheOnlyContentsIntoStore() throws Exception {
        clean();
        put(cacheDir(), HEX_A + ".ogg", vorbisPage(1));
        // 形状对但内容不合规：0 字节 / 页头认不出。两份都该留在原地
        put(cacheDir(), HEX_B + ".ogg", new byte[0]);
        put(cacheDir(), "random.ogg", new byte[] {1, 2, 3, 4, 5});

        CatalogStore.CacheAdoptResult result = CatalogStore.adoptCache();
        assertTrue(result.ok);
        assertEquals("A 与 0 字节那份算扫描到的内容，random 不是内容寻址名字", 2, result.scanned);
        assertEquals(1, result.adopted);
        assertEquals(1, result.moved);
        assertEquals(0, result.already);
        assertEquals(2, result.skipped);
        assertEquals(0, result.failed);
        assertEquals("没有历史可查，名字只能挂哈希", 1, result.hashNamed);

        // ① 进了列表，名字就是 `<sha1>.ogg`
        assertNotNull(CatalogStore.idOf(HEX_A + ".ogg"));
        assertEquals(HEX_A, CatalogStore.idOf(HEX_A + ".ogg").hex());
        assertEquals(1, CatalogStore.size());

        // ② 实体落在 store/（否则下一次 sweepOrphans 会把它当孤儿）
        File entity = new File(storeDir(), HEX_A + ".ogg");
        assertTrue(entity.isFile());
        assertEquals(64L, entity.length());

        // ③ 缓存那份已经移走；不合规的两份一个字节都没动
        assertFalse(new File(cacheDir(), HEX_A + ".ogg").isFile());
        assertTrue(new File(cacheDir(), HEX_B + ".ogg").isFile());
        assertTrue(new File(cacheDir(), "random.ogg").isFile());
    }

    @Test
    public void keepsContentsThatAreAlreadyInTheLibrary() throws Exception {
        clean();
        put(musicDir(), "song.ogg", vorbisPage(2));
        CatalogStore.refreshIfChanged();
        pumpUntilIdle();
        assertEquals(1, CatalogStore.size());
        String hex = CatalogStore.idOf("song.ogg").hex();
        int versionBefore = CatalogStore.version();
        // 同一份内容也从别人的服取回来过：cache/ 里有它的副本
        File cached = put(cacheDir(), hex + ".ogg", vorbisPage(2));

        CatalogStore.CacheAdoptResult result = CatalogStore.adoptCache();
        assertTrue(result.ok);
        assertEquals(1, result.scanned);
        assertEquals(0, result.adopted);
        assertEquals(1, result.already);
        assertEquals("已经是库里的内容，缓存那份不该删", 0, result.moved);
        assertTrue(cached.isFile());
        assertEquals("不涨版本：列表没有任何变化", versionBefore, CatalogStore.version());
        assertEquals("名字与容量都没被改写（扫描不替玩家改名）", "song.ogg",
            CatalogStore.entries().get(0).name());
    }

    @Test
    public void refusesWhenNothingUsableIsThere() throws Exception {
        clean();
        // 目录不存在 / 只有杂物：一律零动作，不抛
        CatalogStore.CacheAdoptResult empty = CatalogStore.adoptCache();
        assertTrue(empty.ok);
        assertEquals(0, empty.scanned);
        assertEquals(0, empty.adopted);

        put(cacheDir(), "notes.txt", new byte[] {1});
        CatalogStore.CacheAdoptResult junk = CatalogStore.adoptCache();
        assertTrue(junk.ok);
        assertEquals(0, junk.scanned);
        assertEquals(1, junk.skipped);
        assertEquals(0, CatalogStore.size());
    }
}
