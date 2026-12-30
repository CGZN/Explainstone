package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * G.9 服务端状态机的低危稳健性修复：
 * <ul>
 *   <li>G9-S7：旧代次的实体补拷贝任务结束时，不能删掉新世界同 id 的在途登记；</li>
 *   <li>G9-S9：重扫回调抛异常只吞掉并记日志，不能重复交付或带走 applyScanned；</li>
 *   <li>G9-S10：CatalogTicker 子系统逐个隔离，finally 里的 audioEndTick 必跑；</li>
 *   <li>G9-S11：登记时实体缺失不做同步复制，清时间戳并重新排队由后台哈希补上。</li>
 * </ul>
 */
public class CatalogRobustnessTest {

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
    }

    private static final class ManualHashQueue implements HashPipeline.TaskQueue {
        final List<Runnable> tasks = new ArrayList<Runnable>();

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }

        void runNext() {
            assertFalse("没有待执行的哈希任务", tasks.isEmpty());
            tasks.remove(0).run();
        }

        int size() {
            return tasks.size();
        }
    }

    @BeforeClass
    public static void setUpClass() {
        root = CONFIG.root();
    }

    @After
    public void tearDown() {
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        CatalogStore.reset();
        WriteQueue.flushAndWait(5000L);
    }

    @AfterClass
    public static void tearDownClass() {
        CatalogStore.reset();
    }

    @Test
    public void staleRestoreTaskDoesNotRemoveNewWorldEntry() throws Exception {
        clean();
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        write(new File(music, "orig.ogg"), vorbisPage5s());
        CatalogStore.reset();
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        TrackId id = idOf(vorbisPage5s());
        assertTrue(CatalogStore.ensureEntity(id, "orig.ogg"));
        assertEquals(1, queue.size());

        CatalogStore.reset();
        assertTrue("reset 后应能重新排一次", CatalogStore.ensureEntity(id, "orig.ogg"));
        assertEquals(2, queue.size());

        queue.runNext();
        assertTrue("旧代次的 finally 不能删掉新世界同 id 的在途标记",
            restorePending().containsKey(id.hex()));

        queue.runNext();
        assertFalse("新代次自己的 finally 仍要清掉在途标记",
            restorePending().containsKey(id.hex()));
    }

    @Test
    public void throwingRescanCallbackIsDeliveredOnceAndSwallowed() throws Exception {
        clean();
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        ManualQueue queue = new ManualQueue();
        CatalogStore.setTaskQueueForTest(queue);

        final int[] calls = {0};
        CatalogStore.rescanAsync(new Consumer<CatalogStore.RescanResult>() {
            @Override
            public void accept(CatalogStore.RescanResult result) {
                calls[0]++;
                throw new IllegalStateException("callback boom");
            }
        });
        assertEquals(1, queue.size());
        queue.runNext();
        CatalogStore.applyScanned();
        assertEquals("回调只交付一次", 1, calls[0]);

        CatalogStore.applyScanned();
        assertEquals("之后再 apply 不能重复交付", 1, calls[0]);
    }

    @Test
    public void runStepIsolatesFailuresAndRunWithEndAlwaysRunsEnd() {
        final int[] steps = {0};
        CatalogTicker.runWithEnd(new Runnable() {
            @Override
            public void run() {
                CatalogTicker.runStep("boom", new Runnable() {
                    @Override
                    public void run() {
                        throw new IllegalStateException("step boom");
                    }
                });
                CatalogTicker.runStep("after", new Runnable() {
                    @Override
                    public void run() {
                        steps[0] += 1;
                    }
                });
                throw new IllegalStateException("body boom");
            }
        }, new Runnable() {
            @Override
            public void run() {
                steps[0] += 10;
            }
        });
        assertEquals("后续步骤与 end 都要执行", 11, steps[0]);

        CatalogTicker.runWithEnd(new Runnable() {
            @Override
            public void run() {
            }
        }, new Runnable() {
            @Override
            public void run() {
                throw new IllegalStateException("end boom");
            }
        });
    }

    @Test
    public void registerRequeuesWhenEntityMissingInsteadOfCopyingOnTick() throws Exception {
        clean();
        byte[] page = vorbisPage5s();
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        write(new File(music, "late.ogg"), page);
        CatalogStore.reset();

        ManualHashQueue hashes = new ManualHashQueue();
        HashPipeline.setTaskQueueForTest(hashes);
        assertTrue(CatalogStore.refreshIfChanged());
        CatalogStore.pumpHashQueue(true);
        assertEquals(1, hashes.size());
        hashes.runNext();

        TrackId id = idOf(page);
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        assertTrue("哈希任务应已落出实体", target.isFile());
        assertTrue("在登记前把实体删掉", target.delete());

        CatalogStore.pumpHashQueue(true);
        assertEquals("实体缺失时不能登记", 0, CatalogStore.size());
        assertFalse("缺失的实体不能由 tick 线程同步复制", target.isFile());
        assertTrue("应重新排队再算一遍", hashPipeline().isQueuedOrRunning("late.ogg"));
        assertEquals("重新排队的任务要立刻投出", 1, hashes.size());

        hashes.runNext();
        CatalogStore.pumpHashQueue(true);
        assertEquals("重跑后应正常登记", 1, CatalogStore.size());
        assertTrue(target.isFile());
        assertTrue(CatalogStore.hashQueueIdle());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Integer> restorePending() throws Exception {
        Field field = CatalogRegistry.class.getDeclaredField("RESTORES");
        field.setAccessible(true);
        return (Map<String, Integer>) field.get(null);
    }

    private static HashPipeline hashPipeline() throws Exception {
        Field field = CatalogStore.class.getDeclaredField("HASH");
        field.setAccessible(true);
        return (HashPipeline) field.get(null);
    }

    private static TrackId idOf(byte[] data) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(data);
        return Hasher.finish(digest);
    }

    private static File configDir() {
        return new File(root, Explainstone.MODID);
    }

    private static void clean() {
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        File dir = configDir();
        deleteTree(dir);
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

    private static void write(File file, byte[] content) throws Exception {
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), content);
    }

    /** 一页最小 Vorbis：采样率 44100、granule = 44100×5 → 5000ms。 */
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
