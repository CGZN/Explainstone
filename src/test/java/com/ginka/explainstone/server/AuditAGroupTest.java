package com.ginka.explainstone.server;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.AdminAction;
import com.ginka.explainstone.media.CatalogScan;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.ginka.explainstone.util.Log;

import net.minecraft.command.ICommandSender;

/**
 * 附录 G.14 A 组（D/S 级审计项）的定向回归：
 * S1-1 / S1-2 / S1-3 / S1-5 / S1-6 / S1-7 / S2-3 / S2-6 / S2-10 / S3-5。
 */
public class AuditAGroupTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

    private static final class ManualQueue implements CatalogStore.TaskQueue {
        final List<Runnable> tasks = new ArrayList<Runnable>();

        @Override
        public void execute(ExecutorService fallback, Runnable task) {
            tasks.add(task);
        }

        void runNext() {
            assertFalse("没有待执行的后台任务", tasks.isEmpty());
            tasks.remove(0).run();
        }

        int size() {
            return tasks.size();
        }

        boolean isEmpty() {
            return tasks.isEmpty();
        }
    }

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.setAdmissionProbeForTest(null);
        CatalogStore.setCodecProbeForTest(null);
        CatalogStore.reset();
        UploadStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
    }

    @After
    public void tearDown() throws Exception {
        Log.clearSinkForTest();
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.setAdmissionProbeForTest(null);
        CatalogStore.setCodecProbeForTest(null);
        UploadStore.reset();
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        WriteQueue.flushAndWait(5000L);
    }

    // ------------------------------------------------------------------ S1-1

    /** 预置实体已由另一条路径落成（同内容）：源快照失效时回滚不得删掉它。 */
    @Test
    public void sourceChangedRollbackKeepsPreexistingEntity() throws Exception {
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        File source = new File(music, "changing.ogg");
        byte[] first = vorbisPage(128, 11);
        Files.write(source.toPath(), first);
        TrackId oldId = Hasher.sha1Of(source);
        assertTrue(CatalogStore.rescanNow().ok);

        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());
        File preexisting = new File(store, oldId.hex() + ".ogg");
        Files.write(preexisting.toPath(), first);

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
            tasks.remove(0).run();

            Files.write(source.toPath(), vorbisPage(128, 12));
            assertTrue(source.setLastModified(source.lastModified() + 5000L));

            CatalogStore.pumpHashQueue(false);
            assertEquals("源文件变化后不得登记旧结果", 0, CatalogStore.size());
            assertTrue("别条路径已落成的实体不得被回滚删除（AUD-S1-1）",
                preexisting.isFile());
            assertArrayEquals(first, Files.readAllBytes(preexisting.toPath()));
            assertTrue("应重新投出新的哈希任务", tasks.size() >= 1);
        } finally {
            HashPipeline.setTaskQueueForTest(null);
        }
    }

    // ------------------------------------------------------------------ S1-2 / S1-7

    /** 收 cache 期间主线程登记了同名另一首：认领失败只回滚本次复制，不摘新条目。 */
    @Test
    public void cacheAdoptNameTakenKeepsNewEntryAndRollsBackClaim() throws Exception {
        File cache = new File(configDir(), "cache");
        assertTrue(cache.isDirectory() || cache.mkdirs());
        File cached = new File(cache, HEX_A + ".ogg");
        Files.write(cached.toPath(), vorbisPage5s());
        String history = "{\"op\":\"ev\",\"id\":\"" + HEX_A
            + "\",\"earlier\":0,\"at\":1700000000000,"
            + "\"kind\":\"uploaded\",\"name\":\"x.ogg\",\"who\":\"steve\"}\n";
        Files.write(new File(configDir(), "history.ndjson").toPath(),
            history.getBytes(StandardCharsets.UTF_8));

        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        final AtomicReference<CatalogStore.CacheAdoptResult> ref =
            new AtomicReference<CatalogStore.CacheAdoptResult>();
        CatalogStore.adoptCacheAsync(new java.util.function.Consumer<CatalogStore.CacheAdoptResult>() {
            @Override
            public void accept(CatalogStore.CacheAdoptResult result) {
                ref.set(result);
            }
        });
        assertEquals(1, queue.size());
        queue.runNext();
        CatalogStore.applyAdoptions();
        assertEquals("扫描出候选后应排复制任务", 1, queue.size());

        // 复制完成前主线程用同名登记另一首
        TrackId other = TrackId.parseOrNull(HEX_B);
        CatalogRegistry.registerUploadedKnown(other, "x.ogg", 58L, "alice", "uuid-a",
            1L, true, Codec.VORBIS, 5000L);
        assertNotNull(CatalogStore.entryOf(other));

        queue.runNext();
        CatalogStore.applyAdoptions();

        CatalogStore.CacheAdoptResult result = ref.get();
        assertNotNull("应交付结果", result);
        assertTrue(result.ok);
        assertEquals("本次认领失败", 0, result.adopted);
        assertEquals(1, result.failed);
        assertEquals("失败不计入 hashNamed（AUD-S1-7）", 0, result.hashNamed);
        assertTrue("同名新条目必须保留（AUD-S1-2）", CatalogStore.entryOf(other) != null);
        assertEquals(other, CatalogStore.idOf("x.ogg"));
        assertFalse("本次复制的实体应回滚删除",
            new File(configDir(), "store/" + HEX_A + ".ogg").isFile());
        assertTrue("缓存原件应保留", cached.isFile());
        assertNull(CatalogStore.entryOf(TrackId.parseOrNull(HEX_A)));
    }

    // ------------------------------------------------------------------ S1-3

    /** store 认领遇到读不到页头的实体：不关闭索引缺口、不压缩空索引，孤儿清扫不得挪走实体。 */
    @Test
    public void storeAdoptSkippedKeepsGapAndProtectsEntityFromOrphanSweep() throws Exception {
        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());
        File entity = new File(store, HEX_A + ".ogg");
        byte[] page = vorbisPage5s();
        Files.write(entity.toPath(), page);
        CatalogStore.reset();

        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        CatalogStore.setAdmissionProbeForTest(unreadableProbe());
        final AtomicReference<CatalogStore.AdoptResult> ref =
            new AtomicReference<CatalogStore.AdoptResult>();
        CatalogStore.adoptStoreAsync(new java.util.function.Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
                ref.set(result);
            }
        });
        while (!queue.isEmpty()) {
            queue.runNext();
            CatalogStore.applyAdoptions();
        }

        CatalogStore.AdoptResult result = ref.get();
        assertNotNull(result);
        assertTrue(result.ok);
        assertEquals(0, result.adopted);
        assertEquals(0, result.dropped);
        assertTrue("读不到的实体必须保留", entity.isFile());
        assertEquals(page.length, entity.length());
        assertFalse("存在 skipped 时不得关闭缺口（adoptBaseline / 压缩索引）",
            CatalogIndex.file().isFile());
        assertFalse("基线不可信不得被翻成可信", CatalogStore.isTrusted());

        CatalogStore.OrphanSweep sweep = CatalogStore.sweepOrphans("login");
        assertEquals("索引不可信时孤儿清扫不得挪实体", 0, sweep.moved);
        assertTrue("被跳过的合法实体仍在 store/", entity.isFile());
    }

    // ------------------------------------------------------------------ S1-5

    /** 读线程查询不触发 bootstrap / loadFrom；主线程入口仍会正常加载。 */
    @Test
    public void readerQueriesDoNotTriggerLoadFrom() throws Exception {
        writeIndexFixture(1000L);
        CatalogStore.reset();
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        TrackId id = TrackId.parseOrNull(HEX_A);
        synchronized (CatalogStore.class) {
            assertFalse("前提：尚未加载", IndexLedger.loaded);
        }
        assertNull(CatalogStore.nameOfForReader(id));
        assertFalse(CatalogStore.containsIdForReader(id));
        assertNull(CatalogStore.idOfForReader("old.ogg"));

        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        File source = new File(music, "old.ogg");
        Files.write(source.toPath(), vorbisPage5s());
        assertTrue("读线程版补拷贝受理仍只排后台任务",
            CatalogStore.ensureEntityForReader(id, "old.ogg"));
        assertEquals("后台补拷贝任务应入队", 1, queue.size());
        synchronized (CatalogStore.class) {
            assertFalse("读线程路径不得触发 loadFrom", IndexLedger.loaded);
        }

        CatalogStore.bootstrap();
        synchronized (CatalogStore.class) {
            assertTrue("主线程入口仍会加载", IndexLedger.loaded);
        }
        assertEquals("old.ogg", CatalogStore.nameOfForReader(id));
        assertTrue(CatalogStore.containsIdForReader(id));
        assertEquals(id, CatalogStore.idOfForReader("old.ogg"));
    }

    // ------------------------------------------------------------------ S1-6

    /** 迟到的 0 时长结果不覆盖已有正时长；cached<=0 允许重新排队解析。 */
    @Test
    public void lateZeroDurationDoesNotOverwritePositiveAndZeroAllowsRequeue() throws Exception {
        writeIndexFixture(1000L);
        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());
        Files.write(new File(store, HEX_A + ".ogg").toPath(), vorbisPage5s());
        CatalogStore.reset();
        CatalogStore.bootstrap();
        TrackId id = TrackId.parseOrNull(HEX_A);

        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);
        assertFalse(CatalogStore.syncDurationFromFile("old.ogg"));
        assertEquals(1, queue.size());

        // 补拷贝先解析出正时长写进缓存，随后迟到的 0 结果到达
        synchronized (CatalogStore.class) {
            CatalogMediaProbe.SERVER_DURATIONS.put(id, Long.valueOf(5000L));
        }
        CatalogMediaProbe.DURATION_DONE.add(
            new CatalogMediaProbe.DurationDone(ServerSessionEpoch.current(), id, 0L));
        CatalogStore.applyDurationSyncs();

        assertEquals("0 结果不得覆盖已有正值（AUD-S1-6）",
            Long.valueOf(5000L), CatalogMediaProbe.SERVER_DURATIONS.get(id));
        assertTrue("应用到 0 结果后 pending 应释放", CatalogMediaProbe.DURATION_PENDING.isEmpty());
        assertTrue("缓存已正：应返回 true 并校正索引",
            CatalogStore.syncDurationFromFile("old.ogg"));
        assertEquals(5000L, CatalogStore.entryOf(id).durationMs());

        // cached<=0 不是终局：应允许带去重重探
        synchronized (CatalogStore.class) {
            CatalogMediaProbe.SERVER_DURATIONS.put(id, Long.valueOf(0L));
        }
        assertFalse(CatalogStore.syncDurationFromFile("old.ogg"));
        assertEquals("cached<=0 应重新排解析", 2, queue.size());
    }

    // ------------------------------------------------------------------ S1-4 / S2-3 / S2-6

    /** audit 自取类锁（Ops 全程持锁）；store 名单读不出时已摘的可疑条也要 flush 并计入 lastDropped。 */
    @Test
    public void auditHoldsLockAndFlushesSuspectedDropWhenStoreListingFails() throws Exception {
        TrackId id = writeAuditFixture();
        EntityAuditor.suspect(id);

        final int[] drops = new int[1];
        final int[] flushes = new int[1];
        final boolean[] locked = {true};
        EntityAuditor.Ops ops = fakeOps(drops, flushes, locked, false);

        EntityAuditor.audit(ops, null, ops);
        assertEquals("可疑通道应摘除 1 条", 1, drops[0]);
        assertEquals("store 名单读不出也要落盘（AUD-S2-3）", 1, flushes[0]);
        assertEquals("lastDropped 应计入已摘可疑条", 1, EntityAuditor.lastDropped());
        assertTrue("audit 及其 Ops 回调必须位于 CatalogStore 类锁内（AUD-S1-4）", locked[0]);
    }

    /** 正常路径下 lastDropped = dropped + suspected（AUD-S2-6）。 */
    @Test
    public void auditLastDroppedIncludesSuspectedOnNormalPath() throws Exception {
        TrackId id = writeAuditFixture();
        EntityAuditor.suspect(id);

        final int[] drops = new int[1];
        final int[] flushes = new int[1];
        final boolean[] locked = {true};
        EntityAuditor.Ops ops = fakeOps(drops, flushes, locked, false);

        EntityAuditor.audit(ops, new String[] {HEX_A + ".ogg"}, ops);
        assertEquals(1, drops[0]);
        assertEquals(1, flushes[0]);
        assertEquals("lastDropped 应反映实际下架（含 suspected）", 1, EntityAuditor.lastDropped());
        assertEquals(0, EntityAuditor.lastMissing());
        assertTrue(locked[0]);
    }

    // ------------------------------------------------------------------ S2-10

    /** 只有 .ogg.copy 撑过上限：不淘汰、也不得打「没有可淘汰的」WARN。 */
    @Test
    public void copyOnlyOverLimitDoesNotLogNoEvictableWarn() throws Exception {
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        writeSparse(new File(music, "a.ogg.copy"), 600L * 1024L);
        writeSparse(new File(music, "b.ogg.copy"), 600L * 1024L);
        List<CatalogScan.FileInfo> facts = CatalogScan.listFiles(music);
        assertNotNull(facts);

        final List<String> lines = new ArrayList<String>();
        Log.setSinkForTest(new Log.Sink() {
            @Override
            public void log(String level, String message, Throwable error) {
                lines.add(level + "|" + message);
            }
        });
        DropStore.Eviction eviction;
        try {
            eviction = DropStore.enforceLimit(facts, 1024L * 1024L);
        } finally {
            Log.clearSinkForTest();
        }
        assertEquals("半成品不参与淘汰", 0, eviction.files);
        for (String line : lines) {
            assertFalse("仅有 .ogg.copy 超限时不得打「没有可淘汰的」WARN（AUD-S2-10）: " + line,
                line.contains("drop over limit but nothing evictable"));
        }
    }

    // ------------------------------------------------------------------ S3-5

    /** adopt 无可认领状态：审计记 NOTHING_TO_DO（info），不记 FAILED。 */
    @Test
    public void adminAdoptNothingToDoAuditsNothingToDo() throws Exception {
        final List<Object> replies = new ArrayList<Object>();
        ICommandSender sender = (ICommandSender) Proxy.newProxyInstance(
            ICommandSender.class.getClassLoader(), new Class<?>[] {ICommandSender.class},
            new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if (method.getDeclaringClass() == Object.class) {
                        if ("toString".equals(name)) {
                            return "FakeSender";
                        }
                        if ("hashCode".equals(name)) {
                            return Integer.valueOf(System.identityHashCode(proxy));
                        }
                        if ("equals".equals(name)) {
                            return Boolean.valueOf(proxy == args[0]);
                        }
                    }
                    if ("canUseCommand".equals(name)) {
                        int level = args != null && args.length > 0 && args[0] instanceof Integer
                            ? ((Integer) args[0]).intValue() : 0;
                        return Boolean.valueOf(level <= 4);
                    }
                    if ("sendMessage".equals(name) && args != null && args.length > 0) {
                        replies.add(args[0]);
                        return null;
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == Boolean.TYPE) {
                        return Boolean.FALSE;
                    }
                    if (rt == Integer.TYPE) {
                        return Integer.valueOf(0);
                    }
                    if (rt == Long.TYPE) {
                        return Long.valueOf(0L);
                    }
                    if (rt == Float.TYPE) {
                        return Float.valueOf(0.0F);
                    }
                    if (rt == Double.TYPE) {
                        return Double.valueOf(0.0D);
                    }
                    return null;
                }
            });

        final List<String> logs = new ArrayList<String>();
        Log.setSinkForTest(new Log.Sink() {
            @Override
            public void log(String level, String message, Throwable error) {
                logs.add(level + "|" + message);
            }
        });
        try {
            AdminService.run(sender, AdminAction.ADOPT.id(), null);
            CatalogStore.applyAdoptions();
        } finally {
            Log.clearSinkForTest();
        }

        assertFalse("adopt 空跑也应回复玩家", replies.isEmpty());
        boolean found = false;
        for (String line : logs) {
            if (line.contains("admin actor=console action=" + AdminAction.ADOPT.id()
                + " result=nothing_to_do detail=not-applicable")) {
                found = true;
            }
            assertFalse("adopt 空跑不得记成 failed：" + line,
                line.contains("action=" + AdminAction.ADOPT.id() + " result=failed"));
        }
        assertTrue("adopt 空跑应审计为 NOTHING_TO_DO（AUD-S3-5），实际日志=" + logs, found);
    }

    // ------------------------------------------------------------------ helpers

    private static EntityAuditor.Ops fakeOps(final int[] drops, final int[] flushes,
                                             final boolean[] locked, final boolean restoreResult) {
        return new EntityAuditor.Ops() {
            @Override
            public boolean restore(TrackId id, String name) {
                if (!Thread.holdsLock(CatalogStore.class)) {
                    locked[0] = false;
                }
                return restoreResult;
            }

            @Override
            public boolean drop(TrackId id, String name) {
                if (!Thread.holdsLock(CatalogStore.class)) {
                    locked[0] = false;
                }
                drops[0]++;
                return true;
            }

            @Override
            public void flush() {
                if (!Thread.holdsLock(CatalogStore.class)) {
                    locked[0] = false;
                }
                flushes[0]++;
            }

            @Override
            public Boolean has(String name) {
                if (!Thread.holdsLock(CatalogStore.class)) {
                    locked[0] = false;
                }
                return Boolean.FALSE;
            }
        };
    }

    /** 一份索引夹具 + store/<HEX_A>.ogg（0 字节，待审计可疑通道处理）。 */
    private static TrackId writeAuditFixture() throws Exception {
        writeIndexFixture(1000L);
        File store = new File(configDir(), "store");
        assertTrue(store.isDirectory() || store.mkdirs());
        Files.write(new File(store, HEX_A + ".ogg").toPath(), new byte[0]);
        CatalogStore.reset();
        CatalogStore.bootstrap();
        return TrackId.parseOrNull(HEX_A);
    }

    /** 写一份含 A=old.ogg 的索引（时长由参数决定）。 */
    private static void writeIndexFixture(long durationMs) throws Exception {
        File dir = configDir();
        assertTrue(dir.isDirectory() || dir.mkdirs());
        String entry = "{\"op\":\"put\",\"id\":\"" + HEX_A + "\",\"name\":\"old.ogg\","
            + "\"size\":58,\"durationMs\":" + durationMs
            + ",\"codec\":\"vorbis\",\"mtimeMs\":0,\"addedAt\":0}\n";
        String index = "{\"op\":\"v\",\"v\":1}\n" + entry;
        Files.write(new File(dir, "index.ndjson").toPath(),
            index.getBytes(StandardCharsets.UTF_8));
    }

    private static CatalogStore.AdmissionProbe unreadableProbe() {
        return new CatalogStore.AdmissionProbe() {
            @Override
            public OggCodec.Head probe(File file) {
                return OggCodec.probe(new File(file.getParentFile(), "no-such-head"));
            }
        };
    }

    private static void writeSparse(File file, long size) throws Exception {
        file.getParentFile().mkdirs();
        RandomAccessFile raf = new RandomAccessFile(file, "rw");
        try {
            raf.setLength(size);
        } finally {
            raf.close();
        }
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

    /** 一页最小 Vorbis：采样率 44100、granule = 44100x5 → 5000ms。 */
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

    /** 一页 Vorbis：marker 只改页头之后字节，内容哈希各不相同。 */
    private static byte[] vorbisPage(int size, int marker) {
        byte[] bytes = new byte[Math.max(size, 64)];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;
        bytes[26] = 1;
        bytes[27] = 30;
        byte[] packet = TestOggPages.vorbisHead();
        System.arraycopy(packet, 0, bytes, 28, packet.length);
        bytes[60] = (byte) marker;
        return TestOggPages.seal(bytes, 58);
    }
}
