package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.ginka.explainstone.util.Log;

/**
 * U66：`CatalogAdoption` 两套认领流水线合并后的公共骨架等价性。
 *
 * <p>只验合并后两条路径（store 认领 / cache 收缓存）在公共步骤上的判定一致：
 * <ul>
 *   <li>扫描列举顺序与逐项探针 / 准入判定（排序、0 字节不探、读不到只跳过）；</li>
 *   <li>命名规则（历史最后一次用名）与登记条目组装（体积 / 时长 / 编码）一致；</li>
 *   <li>异步入口立即结果与后台完成结果的回调排队 / 交付顺序一致，且回调都在类锁外执行。</li>
 * </ul>
 *
 * <p>后台调度走 {@link ManualTasks.ManualQueue} 手动推进，不依赖真实线程与 sleep。
 */
public class CatalogAdoptionPipelineTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";
    private static final String HEX_C = "3df9795bd8d6601be1da1cc98c69667da9f76bc5";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.setAdmissionProbeForTest(null);
        Log.clearSinkForTest();
        DropStore.reset();
        ServerSettings.reset();
        CatalogStore.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
    }

    @After
    public void tearDown() {
        Log.clearSinkForTest();
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.setAdmissionProbeForTest(null);
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        WriteQueue.flushAndWait(5000L);
    }

    /**
     * 同一批名字在两条路径上的探针顺序与判定口径：
     * A 合规、B 读不到、C 0 字节；探针只按文件名排序对非空文件调用，读不到只跳过不删。
     */
    @Test
    public void bothPathsShareProbeOrderAndAdmissionVerdicts() throws Exception {
        File store = new File(configDir(), "store");
        write(new File(store, HEX_B + ".ogg"), vorbisPage5s());
        write(new File(store, HEX_C + ".ogg"), new byte[0]);
        write(new File(store, HEX_A + ".ogg"), vorbisPage5s());
        RecordingProbe storeProbe = new RecordingProbe(HEX_B + ".ogg");
        CatalogStore.setAdmissionProbeForTest(storeProbe);

        CatalogStore.AdoptResult storeResult = CatalogStore.adoptStore();
        assertTrue(storeResult.ok);
        assertEquals(1, storeResult.adopted);
        assertEquals("0 字节判不合规当场删；读不到跳过不删", 1, storeResult.dropped);
        assertTrue("读不到的实体不得删", new File(store, HEX_B + ".ogg").isFile());
        assertFalse("0 字节实体按 store 认领口径删除", new File(store, HEX_C + ".ogg").isFile());
        assertEquals(Arrays.asList(HEX_A + ".ogg", HEX_B + ".ogg"), storeProbe.probed);
        assertNotNull(CatalogStore.idOf(HEX_A + ".ogg"));

        clean();
        File cache = new File(configDir(), "cache");
        write(new File(cache, HEX_B + ".ogg"), vorbisPage5s());
        write(new File(cache, HEX_C + ".ogg"), new byte[0]);
        write(new File(cache, HEX_A + ".ogg"), vorbisPage5s());
        RecordingProbe cacheProbe = new RecordingProbe(HEX_B + ".ogg");
        CatalogStore.setAdmissionProbeForTest(cacheProbe);

        CatalogStore.CacheAdoptResult cacheResult = CatalogStore.adoptCache();
        assertTrue(cacheResult.ok);
        assertEquals("cache 扫描到 3 条名字像实体的普通文件", 3, cacheResult.scanned);
        assertEquals(1, cacheResult.adopted);
        assertEquals(1, cacheResult.moved);
        assertEquals("读不到 + 0 字节都只跳过不删", 2, cacheResult.skipped);
        assertTrue(new File(cache, HEX_B + ".ogg").isFile());
        assertTrue(new File(cache, HEX_C + ".ogg").isFile());
        assertEquals("两条路径探针调用清单（排序 + 0 字节不探）应一致",
            storeProbe.probed, cacheProbe.probed);
        assertNotNull(CatalogStore.idOf(HEX_A + ".ogg"));
        assertEquals(1, CatalogStore.size());
    }

    /** 同一份历史名与字节在两条路径上应得到同一个登记条目（命名 / 体积 / 时长 / 编码）。 */
    @Test
    public void bothPathsResolveHistoryNameAndBuildTheSameEntry() throws Exception {
        String history = "{\"op\":\"ev\",\"id\":\"" + HEX_A + "\",\"earlier\":0,"
            + "\"at\":1700000000000,\"kind\":\"uploaded\",\"name\":\"晴天.ogg\","
            + "\"who\":\"steve\"}\n";

        writeText(new File(configDir(), "history.ndjson"), history);
        write(new File(configDir(), "store/" + HEX_A + ".ogg"), vorbisPage5s());
        CatalogStore.AdoptResult storeResult = CatalogStore.adoptStore();
        assertTrue(storeResult.ok);
        assertEquals(1, storeResult.adopted);
        assertEquals("历史名应被捡回", 1, storeResult.named);
        TrackEntry storeEntry = entryNamed("晴天.ogg");
        assertNotNull("store 认领应按历史名登记", storeEntry);

        clean();
        writeText(new File(configDir(), "history.ndjson"), history);
        write(new File(configDir(), "cache/" + HEX_A + ".ogg"), vorbisPage5s());
        CatalogStore.CacheAdoptResult cacheResult = CatalogStore.adoptCache();
        assertTrue(cacheResult.ok);
        assertEquals(1, cacheResult.scanned);
        assertEquals(1, cacheResult.adopted);
        assertEquals(1, cacheResult.moved);
        assertEquals("取了历史名就不算哈希名", 0, cacheResult.hashNamed);
        TrackEntry cacheEntry = entryNamed("晴天.ogg");
        assertNotNull("cache 认领应按同一规则取历史名", cacheEntry);

        assertEquals(storeEntry.id().hex(), cacheEntry.id().hex());
        assertEquals(storeEntry.name(), cacheEntry.name());
        assertEquals(storeEntry.sizeBytes(), cacheEntry.sizeBytes());
        assertEquals(storeEntry.durationMs(), cacheEntry.durationMs());
        assertEquals(storeEntry.codec(), cacheEntry.codec());
        assertTrue("后台解析出的 5 秒时长应进同一份条目", cacheEntry.durationMs() > 0L);
    }

    /** 两条异步入口的立即结果 / 后台完成回调必须按同一顺序交付，且回调都在类锁外执行。 */
    @Test
    public void bothAsyncPipelinesQueueAndDeliverCallbacksInTheSameOrder() throws Exception {
        List<String> storeOrder = new ArrayList<String>();
        List<Boolean> storeLocks = new ArrayList<Boolean>();
        runStoreCallbackOrder(storeOrder, storeLocks);
        assertEquals(Arrays.asList("busy-2", "busy-3", "done-ok-1"), storeOrder);
        assertFalse("回调不得在 CatalogStore 类锁内执行", storeLocks.contains(Boolean.TRUE));

        clean();
        List<String> cacheOrder = new ArrayList<String>();
        List<Boolean> cacheLocks = new ArrayList<Boolean>();
        runCacheCallbackOrder(cacheOrder, cacheLocks);
        assertEquals(Arrays.asList("busy-2", "busy-3", "done-ok-1"), cacheOrder);
        assertEquals("两条路径的回调排队 / 交付顺序必须等价", storeOrder, cacheOrder);
        assertFalse("回调不得在 CatalogStore 类锁内执行", cacheLocks.contains(Boolean.TRUE));
    }

    private static void runStoreCallbackOrder(final List<String> order,
                                              final List<Boolean> lockHeld) throws Exception {
        File store = new File(configDir(), "store");
        write(new File(store, HEX_A + ".ogg"), vorbisPage5s());
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        CatalogStore.adoptStoreAsync(new Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
                lockHeld.add(Boolean.valueOf(Thread.holdsLock(CatalogStore.class)));
                order.add(result.ok ? "done-ok-" + result.adopted : "done-other");
            }
        });
        assertTrue(CatalogAdoption.storeAdoptRunning);
        assertEquals(1, queue.size());
        CatalogStore.adoptStoreAsync(new Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
                lockHeld.add(Boolean.valueOf(Thread.holdsLock(CatalogStore.class)));
                order.add(result.busy ? "busy-2" : "other-2");
            }
        });
        CatalogStore.adoptStoreAsync(new Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
                lockHeld.add(Boolean.valueOf(Thread.holdsLock(CatalogStore.class)));
                order.add(result.busy ? "busy-3" : "other-3");
            }
        });
        assertEquals("忙分支不排后台任务", 1, queue.size());

        CatalogStore.applyAdoptions();
        assertEquals("立即结果按提交顺序交付，不等后台扫描",
            Arrays.asList("busy-2", "busy-3"), order);

        queue.runNext();
        CatalogStore.applyAdoptions();
        assertEquals(Arrays.asList("busy-2", "busy-3", "done-ok-1"), order);
    }

    private static void runCacheCallbackOrder(final List<String> order,
                                              final List<Boolean> lockHeld) throws Exception {
        File cache = new File(configDir(), "cache");
        write(new File(cache, HEX_B + ".ogg"), vorbisPage5s());
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        CatalogStore.adoptCacheAsync(new Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult result) {
                lockHeld.add(Boolean.valueOf(Thread.holdsLock(CatalogStore.class)));
                order.add(result.ok ? "done-ok-" + result.adopted : "done-other");
            }
        });
        assertTrue(CatalogAdoption.cacheAdoptRunning);
        assertEquals(1, queue.size());
        CatalogStore.adoptCacheAsync(new Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult result) {
                lockHeld.add(Boolean.valueOf(Thread.holdsLock(CatalogStore.class)));
                order.add(result.busy ? "busy-2" : "other-2");
            }
        });
        CatalogStore.adoptCacheAsync(new Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult result) {
                lockHeld.add(Boolean.valueOf(Thread.holdsLock(CatalogStore.class)));
                order.add(result.busy ? "busy-3" : "other-3");
            }
        });
        assertEquals("忙分支不排后台任务", 1, queue.size());

        CatalogStore.applyAdoptions();
        assertEquals("立即结果按提交顺序交付，不等后台扫描",
            Arrays.asList("busy-2", "busy-3"), order);

        queue.runNext();
        CatalogStore.applyAdoptions();
        assertEquals("扫描完成只排复制任务，不提前回调",
            Arrays.asList("busy-2", "busy-3"), order);
        assertEquals("扫描出候选后应排一个后台复制任务", 1, queue.size());

        queue.runNext();
        CatalogStore.applyAdoptions();
        assertEquals(Arrays.asList("busy-2", "busy-3", "done-ok-1"), order);
    }

    /** 记录探针调用清单；指定名字模拟"读不到"（探一个不存在的路径，结论是 UNDECIDED）。 */
    private static final class RecordingProbe implements CatalogStore.AdmissionProbe {
        final List<String> probed = new ArrayList<String>();
        private final String unreadableName;

        RecordingProbe(String unreadableName) {
            this.unreadableName = unreadableName;
        }

        @Override
        public OggCodec.Head probe(File file) {
            probed.add(file.getName());
            if (file.getName().equals(unreadableName)) {
                return OggCodec.probe(new File(file.getParentFile(), "no-such-head"));
            }
            return OggCodec.probe(file);
        }
    }

    private static void clean() {
        CatalogStore.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
    }

    private static File configDir() {
        return new File(root, Explainstone.MODID);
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

    private static void write(File file, byte[] content) throws Exception {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content);
    }

    private static void writeText(File file, String content) throws Exception {
        write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static TrackEntry entryNamed(String name) {
        List<TrackEntry> entries = CatalogStore.entries();
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).name().equals(name)) {
                return entries.get(i);
            }
        }
        return null;
    }

    /** 一页最小 Vorbis：采样率 44100、granule = 44100x5 -> 5000ms。 */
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
        byte[] magic = "vorbis".getBytes(StandardCharsets.US_ASCII);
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
}
