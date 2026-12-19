package com.ginka.explainstone.server;

import com.ginka.explainstone.media.TestOggPages;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;

/**
 * 4.4.10 的哈希队列：**积压时两路并行，但登记必须按投出顺序**。
 *
 * <p>为什么这条值得单测：并行之后"谁先算完"取决于文件大小，若按完成顺序登记，一次拖进十首的
 * 目录次序就会随机；而这个次序会跟着列表提交进方块、进而决定顺序播放的先后。这里用
 * "第一首特意做得最大"来制造"后投的先算完"，断言登记顺序仍是目录列举顺序。
 *
 * <p>不起 Minecraft：{@code CatalogStore} 的状态机与 {@code music/}、{@code store/} 都用临时目录，
 * 与 {@code StoreAdoptTest} 同一套手法。
 */
public class CatalogHashPumpTest {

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

    @Test
    public void parallelPumpRegistersInSubmissionOrder() throws Exception {
        clean();
        File music = musicDir();
        // 第一首最大：两路并行时它先投出、后算完，正好逼出"完成顺序与投出顺序相反"
        Files.write(new File(music, "a-big.ogg").toPath(), vorbisPage(2 * 1024 * 1024, 1));
        Files.write(new File(music, "b-small.ogg").toPath(), vorbisPage(64, 2));
        Files.write(new File(music, "c-small.ogg").toPath(), vorbisPage(64, 3));

        assertTrue(CatalogStore.rescanNow().ok);
        pumpUntilIdle(true);

        assertEquals("三首都该登记上", 3, CatalogStore.size());
        assertEquals("登记顺序必须是目录列举顺序（a、b、c），不是谁先算完谁在前面",
            Arrays.asList("a-big.ogg", "b-small.ogg", "c-small.ogg"), names());
        assertTrue("跑空之后哈希队列应当空闲", CatalogStore.hashQueueIdle());
    }

    @Test
    public void singleFileStillWorksAndGoesIdle() throws Exception {
        clean();
        Files.write(new File(musicDir(), "only.ogg").toPath(), vorbisPage(64, 4));

        assertTrue(CatalogStore.rescanNow().ok);
        pumpUntilIdle(true);

        assertEquals(1, CatalogStore.size());
        assertEquals(Arrays.asList("only.ogg"), names());
        assertTrue(CatalogStore.hashQueueIdle());
    }

    /** 串行档（专用服）也要能把队列跑空：两路只是个上限，不是前提。 */
    @Test
    public void serialPumpDrainsQueue() throws Exception {
        clean();
        File music = musicDir();
        Files.write(new File(music, "one.ogg").toPath(), vorbisPage(64, 5));
        Files.write(new File(music, "two.ogg").toPath(), vorbisPage(64, 6));

        assertTrue(CatalogStore.rescanNow().ok);
        pumpUntilIdle(false);

        assertEquals(Arrays.asList("one.ogg", "two.ogg"), names());
        assertTrue(CatalogStore.hashQueueIdle());
    }

    /**
     * 投放口里的不合格文件不得进曲库。
     *
     * <p>登记链路在哈希阶段就探出了"确定不是可播音频"（页头里没有 Vorbis / Opus）：
     * 直接拒收、连刚落的实体一起清掉，**投放口原件保留**——服务端不替人删文件。
     *
     * <p>这条是"显示正在播放、实际不出声"的根因所在：一份认不出来的内容进了曲库，
     * 就会被选中播放，而每个客户端都建不出声源。
     */
    @Test
    public void notAudioFileIsRejectedAndNeverRegistered() throws Exception {
        clean();
        File source = new File(musicDir(), "fake.ogg");
        // 改名成 .ogg 的 mp3：扩展名对、大小对，只有内容不是可播的 Ogg
        Files.write(source.toPath(), new byte[] {'I', 'D', '3', 4, 0, 0, 0, 0, 0, 0, 0, 0});

        assertTrue(CatalogStore.rescanNow().ok);
        pumpUntilIdle(true);

        assertEquals("不合格文件不得进曲库", 0, CatalogStore.size());
        File entity = new File(StoreFiles.dir(), Hasher.sha1Of(source).hex() + ".ogg");
        assertTrue("不合格文件不得留下实体", !entity.exists());
        assertTrue("投放口原件应保留", source.exists());
    }

    /**
     * G9-S1：哈希完成后、结果登记前源文件被覆盖——结果里的 (length, mtime) 快照与当前文件不一致。
     * 不能把新文件的属性写进索引，也不能留下旧实体；必须回滚实体并重新入队，第二次哈希登记新内容。
     */
    @Test
    public void sourceChangedAfterHashRollsBackAndRequeues() throws Exception {
        clean();
        File source = new File(musicDir(), "changing.ogg");
        Files.write(source.toPath(), vorbisPage(64, 11));
        final TrackId oldId = Hasher.sha1Of(source);
        assertTrue(CatalogStore.rescanNow().ok);

        final List<Runnable> tasks = new ArrayList<Runnable>();
        HashPipeline.setTaskQueueForTest(new HashPipeline.TaskQueue() {
            @Override
            public void execute(Runnable task) {
                tasks.add(task);
            }
        });
        try {
            CatalogStore.pumpHashQueue(false);
            assertEquals("应投出一个哈希任务", 1, tasks.size());
            tasks.remove(0).run();   // 把旧内容落成 store/<oldId>.ogg

            // 覆盖源文件并显式改 mtime，保证与哈希时快照不同
            Files.write(source.toPath(), vorbisPage(128, 12));
            assertTrue(source.setLastModified(source.lastModified() + 5000L));

            CatalogStore.pumpHashQueue(false);
            assertEquals("源文件变化后不得登记旧结果", 0, CatalogStore.size());
            assertTrue("旧实体应被回滚删除",
                !new File(StoreFiles.dir(), oldId.hex() + ".ogg").exists());
            assertEquals("应重新入队并投出新的哈希任务", 1, tasks.size());
            assertTrue("重新入队后队列不应空闲", !CatalogStore.hashQueueIdle());

            tasks.remove(0).run();
            CatalogStore.pumpHashQueue(false);
            assertEquals(1, CatalogStore.size());
            TrackEntry entry = CatalogStore.entries().get(0);
            assertEquals("changing.ogg", entry.name());
            assertEquals("条目大小必须是快照对应的当前文件", source.length(), entry.sizeBytes());
            assertEquals("登记的内容 id 必须是新内容的哈希", Hasher.sha1Of(source), entry.id());
            assertTrue("登记完成后队列应跑空", CatalogStore.hashQueueIdle());
        } finally {
            HashPipeline.setTaskQueueForTest(null);
        }
    }

    /**
     * 反复推进队列直到它跑空。
     *
     * <p>真实的驱动是每 tick 一次（50ms），这里按 5ms 轮询把测试从"等 3 秒"压到"等几十毫秒"。
     */
    private static void pumpUntilIdle(boolean allowParallel) throws Exception {
        long deadline = System.currentTimeMillis() + 15000L;
        while (System.currentTimeMillis() < deadline) {
            CatalogStore.pumpHashQueue(allowParallel);
            if (CatalogStore.hashQueueIdle()) {
                return;
            }
            Thread.sleep(5L);
        }
        fail("哈希队列 15 秒内没跑空");
    }

    private static List<String> names() {
        List<String> out = new ArrayList<String>();
        for (TrackEntry entry : CatalogStore.entries()) {
            out.add(entry.name());
        }
        return out;
    }

    private static File musicDir() {
        File dir = new File(configDir(), "music");
        if (!dir.isDirectory()) {
            assertTrue(dir.mkdirs());
        }
        return dir;
    }

    private static File configDir() {
        return new File(root, Explainstone.MODID);
    }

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

    /**
     * 一个能被 {@code OggCodec.detect} 认出是 Vorbis 的文件：第一页是合法页头，其余补零。
     *
     * <p>大小可控是为了造出"大的先投、后算完"的时序；{@code marker} 让每份内容不同——
     * 内容一样的两首会被判成同一条（内容寻址），测"几首"就永远差一首。
     */
    private static byte[] vorbisPage(int size, int marker) {
        byte[] bytes = new byte[Math.max(size, 64)];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;            // 页版本必须是 0
        bytes[26] = 1;           // 段表长度
        bytes[27] = 30;          // 第一个包 30 字节（完整 Vorbis 标识头），且在本页内结束
        byte[] packet = TestOggPages.vorbisHead();
        System.arraycopy(packet, 0, bytes, 28, packet.length);
        bytes[60] = (byte) marker;   // 只改页头之后的字节：编码判定不受影响，内容哈希各不相同
        return TestOggPages.seal(bytes, 58);
    }
}
