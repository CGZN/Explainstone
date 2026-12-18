package com.ginka.explainstone.server;

import com.ginka.explainstone.media.TestOggPages;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Map;
import java.util.Queue;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 实体补拷贝与索引时长的衔接：
 * <ul>
 *   <li>实体缺失时缓存过"时长 0"、索引里留了客户端首报值：后台把实体补回来并解析出真实时长后，
 *       主线程应把索引时长改正（而不是一直用被写坏的首报值）；</li>
 *   <li>后台拷贝期间条目被下架：迟到的补拷贝结果要把写回的孤儿实体删掉；</li>
 *   <li>摘掉条目（{@code dropEntity}）要同步清掉时长缓存。</li>
 * </ul>
 */
public class RestoreDurationTest {

    private static final String HEX_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String HEX_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String HEX_C = "cccccccccccccccccccccccccccccccccccccccc";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    @Before
    public void setUp() throws Exception {
        CatalogStore.reset();
        File dir = new File(CONFIG.root(), Explainstone.MODID);
        deleteTree(dir);
        dir.mkdirs();
    }

    @AfterClass
    public static void tearDown() {
        CatalogStore.reset();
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
     * 一页最小 Vorbis：采样率 44100、granule = 44100×5 → 时长 5000ms（与 {@code DurationReportTest} 同一构造）。
     */
    private static byte[] vorbisPage5s() {
        byte[] bytes = new byte[58];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;
        bytes[5] = 0x02;
        long granule = 44100L * 5L;
        for (int i = 0; i < 8; i++) {
            bytes[6 + i] = (byte) (granule >>> (8 * i));
        }
        bytes[14] = 1;
        bytes[26] = 1;
        bytes[27] = 30;
        bytes[28] = 1;
        byte[] magic = "vorbis".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, bytes, 29, magic.length);
        bytes[39] = 2;
        bytes[40] = (byte) 44100;
        bytes[41] = (byte) (44100 >>> 8);
        bytes[42] = (byte) (44100 >>> 16);
        bytes[43] = (byte) (44100 >>> 24);
        bytes[56] = (byte) 0xB8;
        bytes[57] = 1;
        return TestOggPages.seal(bytes);
    }

    private static TrackEntry entryOf(String name) {
        for (TrackEntry entry : CatalogStore.entries()) {
            if (entry.name().equals(name)) {
                return entry;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static void enqueueRestored(TrackId id, String name, File target, long durationMs)
        throws Exception {
        Field epochField = CatalogStore.class.getDeclaredField("restoreEpoch");
        epochField.setAccessible(true);
        int epoch = epochField.getInt(null);
        Class<?> restoredType = Class.forName("com.ginka.explainstone.server.CatalogStore$Restored");
        Constructor<?> ctor = restoredType.getDeclaredConstructor(
            int.class, TrackId.class, String.class, File.class, long.class);
        ctor.setAccessible(true);
        Object restored = ctor.newInstance(epoch, id, name, target, durationMs);
        Field queueField = CatalogStore.class.getDeclaredField("RESTORED");
        queueField.setAccessible(true);
        ((Queue<Object>) queueField.get(null)).add(restored);
    }

    @SuppressWarnings("unchecked")
    private static Map<TrackId, Long> serverDurations() throws Exception {
        Field field = CatalogStore.class.getDeclaredField("SERVER_DURATIONS");
        field.setAccessible(true);
        return (Map<TrackId, Long>) field.get(null);
    }

    @Test
    public void restoredEntityReparsesDurationAndRevisesIndex() throws Exception {
        TrackId id = TrackId.parseOrNull(HEX_A);
        byte[] page = vorbisPage5s();
        File musicDir = CatalogStore.musicDir();
        assertTrue(musicDir.isDirectory() || musicDir.mkdirs());
        Files.write(new File(musicDir, "heal.ogg").toPath(), page);

        // 登记时 store 实体不存在：服务端读不出时长（0），索引条目先落成 0
        CatalogStore.registerUploaded(id, "heal.ogg", page.length, "alice", "uuid-a", 1L, true);
        assertEquals(0L, entryOf("heal.ogg").durationMs());
        // 此时服务端读不出文件时长：客户端上报也不得写进全局索引（索引保持 0）
        assertFalse(CatalogStore.syncDurationFromFile("heal.ogg"));
        assertEquals(0L, entryOf("heal.ogg").durationMs());

        // 后台补拷贝把实体补回来并解析出真实时长 5000ms，主线程收口时改正索引
        assertTrue(CatalogStore.ensureEntity(id, "heal.ogg"));
        long deadline = System.currentTimeMillis() + 5000L;
        boolean revised = false;
        while (System.currentTimeMillis() < deadline) {
            CatalogStore.applyRestoredEntities();
            TrackEntry entry = entryOf("heal.ogg");
            if (entry != null && entry.durationMs() == 5_000L) {
                revised = true;
                break;
            }
            Thread.sleep(10L);
        }
        assertTrue("补回实体后索引时长应被服务端解析值改正为 5000ms", revised);
        assertEquals(100, CatalogStore.durationTicksOf("heal.ogg"));
        // 改正后再同步也只认文件：保持 5000ms
        assertTrue(CatalogStore.syncDurationFromFile("heal.ogg"));
        assertEquals(5_000L, entryOf("heal.ogg").durationMs());
    }

    @Test
    public void restoredResultForDeletedEntryDeletesOrphan() throws Exception {
        TrackId id = TrackId.parseOrNull(HEX_B);
        File storeDir = CatalogStore.audioDir();
        assertTrue(storeDir.isDirectory() || storeDir.mkdirs());
        File orphan = new File(storeDir, id.hex() + ".ogg");
        Files.write(orphan.toPath(), new byte[] {1, 2, 3});

        // 模拟"后台拷贝刚写完，条目已经被下架"：结果交回主线程时实体应被当作孤儿删掉
        enqueueRestored(id, "gone.ogg", orphan, 5_000L);
        CatalogStore.applyRestoredEntities();
        assertFalse("下架后迟到的补拷贝实体应被删掉", orphan.isFile());
    }

    @Test
    public void droppedEntityClearsDurationCache() throws Exception {
        TrackId id = TrackId.parseOrNull(HEX_C);
        byte[] page = vorbisPage5s();
        File storeDir = CatalogStore.audioDir();
        assertTrue(storeDir.isDirectory() || storeDir.mkdirs());
        Files.write(new File(storeDir, id.hex() + ".ogg").toPath(), page);

        CatalogStore.registerUploaded(id, "cached.ogg", page.length, "bob", "uuid-b", 1L, true);
        Map<TrackId, Long> cache = serverDurations();
        assertTrue("登记时应已解析并缓存时长", cache.containsKey(id));

        Method drop = CatalogStore.class.getDeclaredMethod("dropEntity", TrackId.class, String.class);
        drop.setAccessible(true);
        assertTrue((Boolean) drop.invoke(null, id, "cached.ogg"));
        assertFalse("摘掉条目时时长缓存必须一起清掉", cache.containsKey(id));
    }
}
