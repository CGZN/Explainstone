package com.ginka.explainstone.client;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

import org.junit.After;
import org.junit.Test;

import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ChunkPlan;

/**
 * 第 2 批 {@link CacheStore}：按偏移写片、连续片序与摘要收尾、旧成品安全替换、新任务写入失败 /
 * 摘要不符 / 改名失败、令牌与缓存代次撤销、旧任务迟到、旧清理不误删新 {@code .part}。
 */
public class CacheStoreTest {

    private static final class Env {
        final File dir;
        final List<Runnable> io = new ArrayList<Runnable>();
        final List<Runnable> main = new ArrayList<Runnable>();

        Env(File dir) {
            this.dir = dir;
        }
    }

    @After
    public void tearDown() {
        CacheStore.clearForTest();
        ClientThreads.clearForTest();
        TrackLibrary.setCacheDir(null);
    }

    @Test
    public void writesChunksInOrderAndCompletesAfterChecksum() throws Exception {
        Env e = env("explainstone-cache");
        try {
            byte[] first = pattern(ChunkPlan.CHUNK_BYTES, 5, 1);
            byte[] second = pattern(256, 11, 7);
            byte[] whole = concat(first, second);
            TrackId id = idOf(whole);
            final List<CacheStore.Result> results = new ArrayList<CacheStore.Result>();
            CacheStore.Listener listener = collect(results);

            long epoch = CacheStore.begin(7L, id);
            assertTrue(epoch >= 0L);
            assertEquals(epoch, CacheStore.epoch());

            CacheStore.writeChunk(7L, id, 0, first, false, listener);
            CacheStore.writeChunk(7L, id, 1, second, true, listener);
            assertEquals(2, e.io.size());

            File target = new File(e.dir, id.hex() + ".ogg");
            File part = new File(e.dir, id.hex() + ".ogg.part");
            e.io.remove(0).run();
            assertTrue("首片写入后应存在 .part", part.isFile());
            assertFalse("未收齐不得落地目标", target.exists());
            assertTrue("非末片成功不回主线程", e.main.isEmpty());

            e.io.remove(0).run();
            assertFalse("收尾后 .part 应随改名消失", part.exists());
            assertTrue("摘要一致后改名落地", target.isFile());
            assertArrayEquals(whole, Files.readAllBytes(target.toPath()));
            assertEquals("收尾完成交主线程一条结论", 1, e.main.size());

            e.main.remove(0).run();
            assertEquals(1, results.size());
            CacheStore.Result result = results.get(0);
            assertEquals(CacheStore.ResultType.COMPLETED, result.type());
            assertTrue(result.success());
            assertEquals(7L, result.token());
            assertEquals(epoch, result.epoch());
            assertEquals(id, result.id());
            assertEquals(1, result.index());
            assertTrue(result.last());
        } finally {
            cleanup(e);
        }
    }

    @Test
    public void digestMismatchDeletesPartAndKeepsExistingTarget() throws Exception {
        Env e = env("explainstone-cache");
        try {
            byte[] expected = pattern(128, 3, 1);
            byte[] wrong = pattern(128, 3, 2);
            TrackId id = idOf(expected);
            File target = new File(e.dir, id.hex() + ".ogg");
            File part = new File(e.dir, id.hex() + ".ogg.part");
            writeFile(target, expected);
            final List<CacheStore.Result> results = new ArrayList<CacheStore.Result>();
            CacheStore.Listener listener = collect(results);
            CacheStore.begin(8L, id);
            CacheStore.writeChunk(8L, id, 0, wrong, true, listener);

            e.io.remove(0).run();
            assertFalse("内容不符必须删除 .part", part.exists());
            assertTrue("原本有效的目标不得删除", target.isFile());
            assertArrayEquals(expected, Files.readAllBytes(target.toPath()));

            assertEquals(1, e.main.size());
            e.main.remove(0).run();
            assertEquals(1, results.size());
            CacheStore.Result result = results.get(0);
            assertEquals(CacheStore.ResultType.FINALIZE_FAILED, result.type());
            assertFalse(result.success());
            assertTrue("失败原因应指出内容校验", result.reason().contains("内容校验失败"));
        } finally {
            cleanup(e);
        }
    }

    @Test
    public void renameFailureRestoresOldTargetAndDeletesPart() throws Exception {
        Env e = env("explainstone-cache");
        try {
            byte[] data = pattern(64, 7, 5);
            byte[] oldBytes = pattern(32, 2, 1);
            TrackId id = idOf(data);
            File target = new File(e.dir, id.hex() + ".ogg");
            File backup = new File(e.dir, id.hex() + ".ogg.old");
            writeFile(target, oldBytes);
            final List<CacheStore.Result> results = new ArrayList<CacheStore.Result>();
            CacheStore.Listener listener = collect(results);
            long epoch = CacheStore.begin(111L, id);
            assertTrue(epoch >= 0L);

            File failingPart = new File(e.dir, id.hex() + ".ogg.part") {
                @Override
                public boolean renameTo(File dest) {
                    return false;
                }

                @Override
                public boolean exists() {
                    return false;
                }
            };
            MessageDigest digest = Hasher.newDigest();
            digest.update(data);
            Class<?> sessionClass = Class.forName("com.ginka.explainstone.client.CacheStore$Session");
            Constructor<?> constructor = sessionClass.getDeclaredConstructors()[0];
            constructor.setAccessible(true);
            Object session = constructor.newInstance(Long.valueOf(111L), id, Long.valueOf(epoch),
                target, failingPart, null, digest);
            Method finalizeMethod = CacheStore.class.getDeclaredMethod("finalizeSession",
                sessionClass, int.class, CacheStore.Listener.class);
            finalizeMethod.setAccessible(true);
            finalizeMethod.invoke(null, session, Integer.valueOf(0), listener);

            assertEquals(1, e.main.size());
            e.main.remove(0).run();
            assertEquals(1, results.size());
            CacheStore.Result result = results.get(0);
            assertEquals(CacheStore.ResultType.FINALIZE_FAILED, result.type());
            assertFalse(result.success());
            assertTrue("改名失败原因应明确", result.reason().contains("改名失败"));
            assertTrue("改名失败必须恢复原本有效的目标", target.isFile());
            assertArrayEquals(oldBytes, Files.readAllBytes(target.toPath()));
            assertFalse("备份文件不应残留", backup.exists());
        } finally {
            cleanup(e);
        }
    }

    @Test
    public void writeFailureReportsAndCreatesNoFiles() throws Exception {
        Env e = env("explainstone-cache");
        try {
            File notDir = new File(e.dir, "cache-as-file");
            writeFile(notDir, new byte[] { 1, 2, 3 });
            TrackLibrary.setCacheDir(notDir);
            byte[] data = pattern(64, 13, 2);
            TrackId id = idOf(data);
            final List<CacheStore.Result> results = new ArrayList<CacheStore.Result>();
            CacheStore.Listener listener = collect(results);
            CacheStore.begin(91L, id);
            CacheStore.writeChunk(91L, id, 0, data, false, listener);

            e.io.remove(0).run();
            assertEquals(1, e.main.size());
            e.main.remove(0).run();
            assertEquals(1, results.size());
            CacheStore.Result result = results.get(0);
            assertEquals(CacheStore.ResultType.WRITE_FAILED, result.type());
            assertFalse(result.success());
            assertTrue(result.reason().contains("无法写入音频文件目录"));
            assertFalse(new File(e.dir, id.hex() + ".ogg").exists());
            assertFalse(new File(e.dir, id.hex() + ".ogg.part").exists());
        } finally {
            cleanup(e);
        }
    }

    @Test
    public void outOfOrderAndShortNonLastChunksFailAndCleanPart() throws Exception {
        Env e = env("explainstone-cache");
        try {
            byte[] full = pattern(ChunkPlan.CHUNK_BYTES, 17, 3);
            TrackId id = idOf(full);
            final List<CacheStore.Result> results = new ArrayList<CacheStore.Result>();
            CacheStore.Listener listener = collect(results);
            CacheStore.begin(101L, id);
            CacheStore.writeChunk(101L, id, 1, full, false, listener);
            e.io.remove(0).run();
            assertEquals(1, e.main.size());
            e.main.remove(0).run();
            assertEquals(1, results.size());
            assertEquals(CacheStore.ResultType.WRITE_FAILED, results.get(0).type());
            assertTrue(results.get(0).reason().contains("分片乱序"));
            assertFalse("乱序失败要删掉 .part", new File(e.dir, id.hex() + ".ogg.part").exists());

            results.clear();
            CacheStore.begin(102L, id);
            CacheStore.writeChunk(102L, id, 0, new byte[10], false, listener);
            e.io.remove(0).run();
            assertEquals(1, e.main.size());
            e.main.remove(0).run();
            assertEquals(1, results.size());
            assertEquals(CacheStore.ResultType.WRITE_FAILED, results.get(0).type());
            assertTrue(results.get(0).reason().contains("非末片长度不符"));
            assertFalse(new File(e.dir, id.hex() + ".ogg.part").exists());
            assertFalse(new File(e.dir, id.hex() + ".ogg").exists());
        } finally {
            cleanup(e);
        }
    }

    @Test
    public void lateOldTaskAfterResetDoesNotTouchNewTargetOrNotify() throws Exception {
        Env e = env("explainstone-cache");
        try {
            byte[] dataOld = pattern(64, 4, 8);
            byte[] dataNew = pattern(128, 9, 3);
            TrackId id = idOf(dataNew);
            final List<CacheStore.Result> oldResults = new ArrayList<CacheStore.Result>();
            final List<CacheStore.Result> newResults = new ArrayList<CacheStore.Result>();
            CacheStore.Listener oldListener = collect(oldResults);
            CacheStore.Listener newListener = collect(newResults);

            long epoch1 = CacheStore.begin(121L, id);
            assertTrue(epoch1 >= 0L);
            CacheStore.writeChunk(121L, id, 0, dataOld, true, oldListener);
            assertEquals(1, e.io.size());
            CacheStore.reset();
            assertTrue(CacheStore.epoch() > epoch1);
            assertEquals(2, e.io.size());
            assertTrue(CacheStore.begin(122L, id) >= 0L);
            CacheStore.writeChunk(122L, id, 0, dataNew, true, newListener);
            assertEquals(3, e.io.size());

            // 模拟旧写任务被迟到执行：先让新任务写完，再跑旧写任务与旧清理
            Runnable oldWrite = e.io.get(0);
            Runnable oldCleanup = e.io.get(1);
            Runnable newWrite = e.io.get(2);
            newWrite.run();
            oldWrite.run();
            oldCleanup.run();

            File target = new File(e.dir, id.hex() + ".ogg");
            assertTrue(target.isFile());
            assertArrayEquals("迟到旧任务不得覆盖新成品", dataNew, Files.readAllBytes(target.toPath()));
            assertFalse(new File(e.dir, id.hex() + ".ogg.part").exists());
            assertEquals("旧任务不得回报主线程", 1, e.main.size());
            e.main.remove(0).run();
            assertTrue(oldResults.isEmpty());
            assertEquals(1, newResults.size());
            assertEquals(CacheStore.ResultType.COMPLETED, newResults.get(0).type());
        } finally {
            cleanup(e);
        }
    }

    @Test
    public void staleResultIsDroppedByMainThread() throws Exception {
        Env e = env("explainstone-cache");
        try {
            byte[] data = pattern(64, 6, 4);
            TrackId id = idOf(data);
            final List<CacheStore.Result> results = new ArrayList<CacheStore.Result>();
            CacheStore.begin(131L, id);
            CacheStore.writeChunk(131L, id, 0, data, true, collect(results));
            e.io.remove(0).run();
            assertEquals(1, e.main.size());

            CacheStore.reset();
            e.main.remove(0).run();
            assertTrue("reset 后主线程队列里的旧成功结果不得触发回调", results.isEmpty());
        } finally {
            cleanup(e);
        }
    }

    @Test
    public void oldCleanupDoesNotDeleteNewPart() throws Exception {
        Env e = env("explainstone-cache");
        try {
            byte[] firstOld = pattern(ChunkPlan.CHUNK_BYTES, 3, 1);
            byte[] whole = concat(firstOld, pattern(64, 7, 2));
            TrackId id = idOf(whole);
            byte[] newChunk = pattern(ChunkPlan.CHUNK_BYTES, 12, 9);
            final List<CacheStore.Result> results = new ArrayList<CacheStore.Result>();
            CacheStore.Listener listener = collect(results);
            File part = new File(e.dir, id.hex() + ".ogg.part");

            CacheStore.begin(41L, id);
            CacheStore.writeChunk(41L, id, 0, firstOld, false, listener);
            e.io.remove(0).run();
            assertTrue(part.isFile());

            CacheStore.discard(41L, id);
            assertEquals("discard 排一个清理任务", 1, e.io.size());
            CacheStore.begin(42L, id);
            CacheStore.writeChunk(42L, id, 0, newChunk, false, listener);
            assertEquals(2, e.io.size());
            Runnable oldCleanup = e.io.remove(0);
            Runnable newWrite = e.io.remove(0);

            newWrite.run();
            assertTrue("新任务已建好新 .part", part.isFile());
            assertArrayEquals(newChunk, Files.readAllBytes(part.toPath()));

            oldCleanup.run();
            assertTrue("旧清理不得删除新任务刚建的 .part", part.isFile());
            assertArrayEquals(newChunk, Files.readAllBytes(part.toPath()));
        } finally {
            cleanup(e);
        }
    }

    @Test
    public void discardDeletesPartWhenNoNewOwner() throws Exception {
        Env e = env("explainstone-cache");
        try {
            byte[] data = pattern(ChunkPlan.CHUNK_BYTES, 5, 2);
            TrackId id = idOf(concat(data, pattern(16, 1, 1)));
            File part = new File(e.dir, id.hex() + ".ogg.part");
            CacheStore.begin(71L, id);
            CacheStore.writeChunk(71L, id, 0, data, false, collect(new ArrayList<CacheStore.Result>()));
            e.io.remove(0).run();
            assertTrue(part.isFile());
            CacheStore.discard(71L, id);
            e.io.remove(0).run();
            assertFalse("没有新持有者时 discard 应删掉 .part", part.exists());
            assertFalse(CacheStore.owns(71L, id));
        } finally {
            cleanup(e);
        }
    }

    @Test
    public void startupCleanupSkipsOwnedPartAndKeepsCompletedFiles() throws Exception {
        Env e = env("explainstone-cache");
        try {
            TrackId active = idOf(pattern(32, 1, 1));
            TrackId stale = idOf(pattern(32, 2, 2));
            TrackId done = idOf(pattern(32, 3, 3));
            File activePart = new File(e.dir, active.hex() + ".ogg.part");
            File stalePart = new File(e.dir, stale.hex() + ".ogg.part");
            File completed = new File(e.dir, done.hex() + ".ogg");
            File junkPart = new File(e.dir, "junk.ogg.part");
            writeFile(activePart, new byte[] { 1 });
            writeFile(stalePart, new byte[] { 2 });
            writeFile(completed, new byte[] { 3 });
            writeFile(junkPart, new byte[] { 4 });
            CacheStore.begin(51L, active);

            CacheStore.cleanupPartials();
            assertEquals(1, e.io.size());
            e.io.remove(0).run();

            assertTrue("有当前持有者的 .part 不得被启动清理删除", activePart.isFile());
            assertFalse("无持有者的遗留 .part 应删除", stalePart.exists());
            assertFalse("非 id 命名的遗留 .part 应删除", junkPart.exists());
            assertTrue("已完成文件不动", completed.isFile());
        } finally {
            cleanup(e);
        }
    }

    @Test
    public void resetAndClearStateRevokeTokensAndBumpEpoch() throws Exception {
        Env e = env("explainstone-cache");
        try {
            byte[] data = pattern(32, 8, 1);
            TrackId id = idOf(data);
            long ep0 = CacheStore.begin(61L, id);
            assertTrue(ep0 >= 0L);
            assertTrue(CacheStore.owns(61L, id));

            CacheStore.reset();
            long ep1 = CacheStore.epoch();
            assertTrue(ep1 > ep0);
            assertFalse(CacheStore.owns(61L, id));
            assertEquals("被撤销的令牌不能再取得所有权", -1L, CacheStore.begin(61L, id));

            long ep2 = CacheStore.begin(62L, id);
            assertEquals(ep1, ep2);
            assertTrue(CacheStore.owns(62L, id));
            CacheStore.clearState();
            assertTrue(CacheStore.epoch() > ep2);
            assertFalse(CacheStore.owns(62L, id));
            assertEquals(-1L, CacheStore.begin(62L, id));
        } finally {
            cleanup(e);
        }
    }

    @Test
    public void refetchCleansPartAndRevokesToken() throws Exception {
        Env e = env("explainstone-cache");
        try {
            byte[] chunk = pattern(ChunkPlan.CHUNK_BYTES, 2, 5);
            TrackId id = idOf(concat(chunk, pattern(32, 4, 4)));
            File part = new File(e.dir, id.hex() + ".ogg.part");
            CacheStore.begin(81L, id);
            CacheStore.writeChunk(81L, id, 0, chunk, false, collect(new ArrayList<CacheStore.Result>()));
            e.io.remove(0).run();
            assertTrue(part.isFile());
            long before = CacheStore.epoch();
            TrackId other = idOf(pattern(32, 9, 9));
            long otherEpoch = CacheStore.begin(82L, other);

            CacheStore.refetch(id);
            assertEquals("refetch 只撤销该 id，不推进全局代次（其它 id 的任务不受影响）",
                before, CacheStore.epoch());
            assertEquals(otherEpoch, CacheStore.epoch());
            assertTrue("其它 id 的所有权保留", CacheStore.owns(82L, other));
            assertEquals(-1L, CacheStore.begin(81L, id));
            assertEquals(1, e.io.size());
            e.io.remove(0).run();
            assertFalse("refetch 清理旧 .part", part.exists());
        } finally {
            cleanup(e);
        }
    }

    private static CacheStore.Listener collect(final List<CacheStore.Result> results) {
        return new CacheStore.Listener() {
            @Override
            public void onResult(CacheStore.Result result) {
                results.add(result);
            }
        };
    }

    private static Env env(String prefix) throws Exception {
        File dir = File.createTempFile(prefix, "");
        assertTrue(dir.delete());
        assertTrue(dir.mkdirs());
        CacheStore.clearForTest();
        ClientThreads.clearForTest();
        TrackLibrary.setCacheDir(dir);
        final Env env = new Env(dir);
        ClientThreads.setSchedulerForTest(new ClientThreads.Scheduler() {
            @Override
            public void execute(ExecutorService fallback, Runnable task) {
                env.io.add(task);
            }
        });
        ClientThreads.setMainPosterForTest(new ClientThreads.MainPoster() {
            @Override
            public boolean post(Runnable task) {
                env.main.add(task);
                return true;
            }
        });
        return env;
    }

    private static void cleanup(Env env) {
        CacheStore.clearForTest();
        ClientThreads.clearForTest();
        TrackLibrary.setCacheDir(null);
        deleteRecursively(env.dir);
    }

    private static TrackId idOf(byte[] data) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(data);
        return Hasher.finish(digest);
    }

    private static byte[] pattern(int length, int seed, int step) {
        byte[] data = new byte[length];
        for (int i = 0; i < length; i++) {
            data[i] = (byte) (i * step + seed);
        }
        return data;
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] whole = new byte[first.length + second.length];
        System.arraycopy(first, 0, whole, 0, first.length);
        System.arraycopy(second, 0, whole, first.length, second.length);
        return whole;
    }

    private static void writeFile(File file, byte[] data) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            assertTrue(parent.mkdirs());
        }
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(data);
        } finally {
            out.close();
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        file.delete();
    }
}
