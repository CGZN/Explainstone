package com.ginka.explainstone.client;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ExecutorService;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.net.ChunkPlan;

/**
 * 客户端上传分片读路径：
 * <ul>
 *   <li>发片阶段超时只看真实进展（{@link Uploader#sendingTimedOut} 边界）；</li>
 *   <li>后台读的结果一律进静态队列，不再依赖 {@code Minecraft} 实例，
 *       主线程取走后 {@code readsInFlight} 必归零；</li>
 *   <li>主线程取走结果时刷新 {@code lastTick}（收到块算一次真实进展）并排进待发队；</li>
 *   <li>预读窗口封顶 8 块；乱序交回的结果按索引排好再进待发队；</li>
 *   <li>取消 / 重置后迟到的结果与已作废任务的读派发一律丢弃。</li>
 * </ul>
 */
public class UploaderReadPathTest {

    @Before
    public void setUp() throws Exception {
        clearState();
        ClientThreads.clearForTest();
    }

    @After
    public void tearDown() throws Exception {
        clearState();
        ClientThreads.clearForTest();
    }

    private static Field field(String name) throws Exception {
        try {
            Field field = Uploader.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (java.lang.NoSuchFieldException e) {
            Field field = state().getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field;
        }
    }

    private static Object state() throws Exception {
        Field field = Uploader.class.getDeclaredField("STATE");
        field.setAccessible(true);
        return field.get(null);
    }

    @SuppressWarnings("unchecked")
    private static void clearState() throws Exception {
        field("job").set(state(), null);
        ((Deque<Object>) field("queue").get(state())).clear();
        ((Deque<Object>) field("confirmQueue").get(state())).clear();
        ((Queue<Object>) field("READ_RESULTS").get(state())).clear();
    }

    private static Object newJob(File file, String name, long size) throws Exception {
        Class<?> jobType = Class.forName("com.ginka.explainstone.client.Uploader$Job");
        Constructor<?> ctor = jobType.getDeclaredConstructor(
            File.class, String.class, long.class, boolean.class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(file, name, size, true, false);
    }

    private static void setInt(Object target, String name, int value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.setInt(target, value);
    }

    private static int getInt(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.getInt(target);
    }

    private static long getLong(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.getLong(target);
    }

    private static void setLong(Object target, String name, long value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.setLong(target, value);
    }

    private static boolean getBoolean(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.getBoolean(target);
    }

    @SuppressWarnings("unchecked")
    private static Deque<Object> dequeOf(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (Deque<Object>) f.get(target);
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, Object> mapOf(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (Map<Integer, Object>) f.get(target);
    }

    private static void invokeReadChunk(Object job, int index, int length) throws Exception {
        Method readChunk = Uploader.class.getDeclaredMethod("readChunk",
            job.getClass(), int.class, int.class);
        readChunk.setAccessible(true);
        readChunk.invoke(null, job, Integer.valueOf(index), Integer.valueOf(length));
    }

    private static void invokePumpReads(Object job) throws Exception {
        Method pumpReads = Uploader.class.getDeclaredMethod("pumpReads", job.getClass());
        pumpReads.setAccessible(true);
        pumpReads.invoke(null, job);
    }

    private static Object newReadChunk(int index, byte[] data, String error) throws Exception {
        Class<?> chunkType = Class.forName("com.ginka.explainstone.client.Uploader$ReadChunk");
        Constructor<?> ctor = chunkType.getDeclaredConstructor(int.class, byte[].class, String.class);
        ctor.setAccessible(true);
        return ctor.newInstance(Integer.valueOf(index), data, error);
    }

    private static Object newReadResult(Object job, Object chunk) throws Exception {
        Class<?> resultType = Class.forName("com.ginka.explainstone.client.Uploader$ReadResult");
        Constructor<?> ctor = resultType.getDeclaredConstructor(job.getClass(), chunk.getClass());
        ctor.setAccessible(true);
        return ctor.newInstance(job, chunk);
    }

    private static Object fieldOf(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void closeIo(Object job) throws Exception {
        if (job == null) {
            return;
        }
        Field ioIn = job.getClass().getDeclaredField("ioIn");
        ioIn.setAccessible(true);
        RandomAccessFile raf = (RandomAccessFile) ioIn.get(job);
        if (raf != null) {
            ioIn.set(job, null);
            try {
                raf.close();
            } catch (java.io.IOException ignored) {
                // 只读句柄，关不掉不影响结论
            }
        }
    }

    @Test
    public void sendingTimeoutUsesLastRealProgress() {
        assertFalse("刚好 200 tick 还没超时", Uploader.sendingTimedOut(200L, 0L));
        assertTrue("超过 200 tick 判超时", Uploader.sendingTimedOut(201L, 0L));
        assertFalse(Uploader.sendingTimedOut(500L, 500L));
        assertTrue(Uploader.sendingTimedOut(701L, 500L));
    }

    @Test
    public void readResultReachesMainThreadAndClearsInFlight() throws Exception {
        File file = File.createTempFile("explainstone-upload-read", ".ogg");
        byte[] content = new byte[ChunkPlan.CHUNK_BYTES + 100];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) (i * 7);
        }
        Files.write(file.toPath(), content);
        Object job = null;
        try {
            job = newJob(file, file.getName(), content.length);
            field("job").set(state(), job);
            field("tick").setLong(state(), 321L);
            setInt(job, "phase", UploadPhases.SENDING);
            setInt(job, "chunkCount", 2);
            setInt(job, "readNext", 2);     // 不让 pumpReads 再派新读
            setInt(job, "readsInFlight", 1); // 模拟 pumpReads 派出的那一块

            // Minecraft 实例为空（单测环境）也要交回结果
            invokeReadChunk(job, 0, content.length);
            Uploader.drainReadResults();

            assertEquals("后台结果必须被主线程取走：readsInFlight 归零",
                0, getInt(job, "readsInFlight"));
            assertEquals("读好的块应进入待发队列", 1, dequeOf(job, "ready").size());
            assertEquals(1, getInt(job, "nextResult"));
            assertEquals("收到读结果算一次真实进展，刷新 lastTick",
                321L, getLong(job, "lastTick"));
        } finally {
            closeIo(job);
            clearState();
            file.delete();
        }
    }

    @Test
    public void failedReadStillDeliversResult() throws Exception {
        File missing = new File(System.getProperty("java.io.tmpdir"),
            "explainstone-missing-" + System.nanoTime() + ".ogg");
        Object job = newJob(missing, "missing.ogg", 100L);
        try {
            field("job").set(state(), job);
            setInt(job, "readsInFlight", 1);
            invokeReadChunk(job, 0, 100);

            Queue<?> results = (Queue<?>) field("READ_RESULTS").get(state());
            assertEquals("读失败也必须投回一份结果（否则 readsInFlight 永不归零）",
                1, results.size());
            Object result = results.peek();
            Object chunk = fieldOf(result, "chunk");
            assertNotNull("打不开文件应当带错误", fieldOf(chunk, "error"));
        } finally {
            clearState();
        }
    }

    @Test
    public void resetDropsPendingReadResults() throws Exception {
        File missing = new File(System.getProperty("java.io.tmpdir"),
            "explainstone-missing-" + System.nanoTime() + ".ogg");
        Object job = newJob(missing, "missing.ogg", 100L);
        field("job").set(state(), job);
        setInt(job, "readsInFlight", 1);
        invokeReadChunk(job, 0, 100);
        Queue<?> results = (Queue<?>) field("READ_RESULTS").get(state());
        assertEquals(1, results.size());

        Uploader.reset();

        assertTrue("断线重置后旧任务的读结果必须清空",
            ((Queue<?>) field("READ_RESULTS").get(state())).isEmpty());
    }

    @Test
    public void prefetchWindowIsCappedAndOutOfOrderResultsAreSorted() throws Exception {
        int chunkBytes = ChunkPlan.CHUNK_BYTES;
        long size = 11L * chunkBytes + 500L;
        int chunks = ChunkPlan.chunkCount(size, chunkBytes);
        assertEquals(12, chunks);
        byte[] content = new byte[(int) size];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ((i * 31) ^ (i >>> 8));
        }
        File file = File.createTempFile("explainstone-upload-prefetch", ".ogg");
        Files.write(file.toPath(), content);
        final List<Runnable> tasks = new ArrayList<Runnable>();
        ClientThreads.setSchedulerForTest(new ClientThreads.Scheduler() {
            @Override
            public void execute(ExecutorService fallback, Runnable task) {
                tasks.add(task);
            }
        });
        Object job = null;
        try {
            job = newJob(file, file.getName(), size);
            field("job").set(state(), job);
            field("tick").setLong(state(), 10L);
            setInt(job, "phase", UploadPhases.SENDING);
            setInt(job, "chunkCount", chunks);
            setInt(job, "readNext", 0);
            setInt(job, "readsInFlight", 0);

            invokePumpReads(job);
            assertEquals("预读窗口应一次派满 PREFETCH_CHUNKS=8 块", 8, tasks.size());
            assertEquals(8, getInt(job, "readNext"));
            assertEquals(8, getInt(job, "readsInFlight"));

            invokePumpReads(job);
            assertEquals("窗口已满时不重复派读", 8, tasks.size());
            assertEquals(8, getInt(job, "readNext"));

            // 故意按倒序完成：索引 7..0 依次交回，主线程一次性取走
            for (int i = tasks.size() - 1; i >= 0; i--) {
                tasks.get(i).run();
            }
            tasks.clear();
            Uploader.drainReadResults();

            assertEquals("取完 8 块后在途归零", 0, getInt(job, "readsInFlight"));
            assertEquals("乱序结果应全部排好", 8, getInt(job, "nextResult"));
            assertTrue("乱序暂存应已清空", mapOf(job, "buffered").isEmpty());
            Deque<Object> ready = dequeOf(job, "ready");
            assertEquals(8, ready.size());
            int pos = 0;
            for (Object chunk : ready) {
                assertEquals("待发队列应按索引 0..7 排好", pos,
                    ((Integer) fieldOf(chunk, "index")).intValue());
                assertNull("正常读取不应有错误", fieldOf(chunk, "error"));
                int expectedLength = ChunkPlan.chunkLength(pos, size, chunkBytes);
                int offset = pos * chunkBytes;
                assertArrayEquals("第 " + pos + " 块字节应与文件对应偏移一致",
                    Arrays.copyOfRange(content, offset, offset + expectedLength),
                    (byte[]) fieldOf(chunk, "data"));
                pos++;
            }

            // 发掉一块后窗口补 1 块，新块排到队尾
            ready.pollFirst();
            invokePumpReads(job);
            assertEquals("待发 + 暂存 + 在途低于 8 时补派 1 块", 1, tasks.size());
            assertEquals(9, getInt(job, "readNext"));
            assertEquals(1, getInt(job, "readsInFlight"));
            tasks.get(0).run();
            tasks.clear();
            Uploader.drainReadResults();
            assertEquals(0, getInt(job, "readsInFlight"));
            assertEquals(9, getInt(job, "nextResult"));
            assertEquals(8, ready.size());
            assertEquals("新块应排在队尾（索引 8）", 8,
                ((Integer) fieldOf(ready.peekLast(), "index")).intValue());
        } finally {
            closeIo(job);
            ClientThreads.clearForTest();
            clearState();
            file.delete();
        }
    }

    @Test
    public void lateResultAfterResetDoesNotTouchNextJob() throws Exception {
        long size = 2L * ChunkPlan.CHUNK_BYTES;
        File file = File.createTempFile("explainstone-upload-late", ".ogg");
        byte[] content = new byte[(int) size];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) (i * 13);
        }
        Files.write(file.toPath(), content);
        final List<Runnable> tasks = new ArrayList<Runnable>();
        ClientThreads.setSchedulerForTest(new ClientThreads.Scheduler() {
            @Override
            public void execute(ExecutorService fallback, Runnable task) {
                tasks.add(task);
            }
        });
        Object oldJob = null;
        Object newJob = null;
        try {
            oldJob = newJob(file, "old.ogg", size);
            field("job").set(state(), oldJob);
            field("tick").setLong(state(), 7L);
            setInt(oldJob, "phase", UploadPhases.SENDING);
            setInt(oldJob, "chunkCount", 2);
            setInt(oldJob, "readNext", 1);
            setInt(oldJob, "readsInFlight", 1);
            invokeReadChunk(oldJob, 0, ChunkPlan.CHUNK_BYTES);
            assertEquals(1, ((Queue<?>) field("READ_RESULTS").get(state())).size());

            Uploader.reset();
            assertTrue("reset 后旧任务的读结果应清空",
                ((Queue<?>) field("READ_RESULTS").get(state())).isEmpty());
            assertTrue("reset 后旧任务应标记 readerReleased",
                getBoolean(oldJob, "readerReleased"));
            assertNull(field("job").get(state()));
            // 关闭句柄任务（排在手动队列里）跑掉，避免测试结束留句柄
            for (Runnable task : tasks) {
                task.run();
            }
            tasks.clear();
            closeIo(oldJob);

            newJob = newJob(file, "new.ogg", size);
            field("job").set(state(), newJob);
            field("tick").setLong(state(), 9L);
            setInt(newJob, "phase", UploadPhases.SENDING);
            setInt(newJob, "chunkCount", 2);
            setInt(newJob, "readNext", 2);
            setInt(newJob, "readsInFlight", 1);
            setLong(newJob, "lastTick", 9L);

            // 旧任务的一条迟到结果（指向已作废任务）到达主线程
            Object staleChunk = newReadChunk(1, new byte[] { 1, 2, 3 }, null);
            ((Queue<Object>) field("READ_RESULTS").get(state())).add(newReadResult(oldJob, staleChunk));
            Uploader.drainReadResults();

            assertEquals("迟到结果不得改动新任务的在途计数", 1, getInt(newJob, "readsInFlight"));
            assertEquals(0, getInt(newJob, "nextResult"));
            assertTrue(dequeOf(newJob, "ready").isEmpty());
            assertFalse(getBoolean(newJob, "readFailed"));
            assertEquals(9L, getLong(newJob, "lastTick"));

            // 已作废任务即便还有 IO 任务跑起来，也不得再入队结果
            invokeReadChunk(oldJob, 0, ChunkPlan.CHUNK_BYTES);
            assertTrue("已释放任务不应再投递读结果",
                ((Queue<?>) field("READ_RESULTS").get(state())).isEmpty());
            assertEquals("已释放任务不应再触碰新任务", 1, getInt(newJob, "readsInFlight"));
        } finally {
            closeIo(oldJob);
            closeIo(newJob);
            ClientThreads.clearForTest();
            clearState();
            file.delete();
        }
    }
}
