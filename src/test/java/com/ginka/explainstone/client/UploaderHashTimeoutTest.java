package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackId;

/**
 * G9-C5：`Uploader` 的 WAIT_HASH 超时原先按"点下去那一刻"起算，批量点十首 / 慢盘时
 * 排在 HASHER 单线程队列里的任务还没开始跑就被 10 秒判死。现在：
 * <ul>
 *   <li>排队期间（hashStarted=false）不计超时；</li>
 *   <li>真正开始执行后按单调毫秒执行时长判超时；</li>
 *   <li>取消 / 重置后旧哈希任务不读盘、不回主线程。</li>
 * </ul>
 */
public class UploaderHashTimeoutTest {

    private final List<Runnable> hashTasks = new ArrayList<Runnable>();
    private final List<Runnable> mainTasks = new ArrayList<Runnable>();
    private File file;
    private Object previousLocale;

    @Before
    public void setUp() throws Exception {
        previousLocale = ClientLocaleStub.install();
        clearState();
        UploadNotice.clear();
        ClientThreads.clearForTest();
        file = File.createTempFile("explainstone-hash-timeout", ".ogg");
        Files.write(file.toPath(), new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        ClientThreads.setSchedulerForTest(new ClientThreads.Scheduler() {
            @Override
            public void execute(ExecutorService fallback, Runnable task) {
                hashTasks.add(task);
            }
        });
        ClientThreads.setMainPosterForTest(new ClientThreads.MainPoster() {
            @Override
            public boolean post(Runnable task) {
                mainTasks.add(task);
                return true;
            }
        });
    }

    @After
    public void tearDown() throws Exception {
        clearState();
        ClientThreads.clearForTest();
        UploadNotice.clear();
        ClientLocaleStub.restore(previousLocale);
        if (file != null) {
            file.delete();
        }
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
        field("tick").setLong(state(), 0L);
    }

    private static Object newJob(File file, String name, long size) throws Exception {
        Class<?> jobType = Class.forName("com.ginka.explainstone.client.Uploader$Job");
        Constructor<?> ctor = jobType.getDeclaredConstructor(
            File.class, String.class, long.class, boolean.class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(file, name, size, true, false);
    }

    private static void invokePrepare(Object job) throws Exception {
        Method prepare = Uploader.class.getDeclaredMethod("prepare", job.getClass(), TrackId.class);
        prepare.setAccessible(true);
        prepare.invoke(null, job, null);
    }

    private static void setBoolean(Object target, String name, boolean value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.setBoolean(target, value);
    }

    private static void setLong(Object target, String name, long value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.setLong(target, value);
    }

    @Test
    public void hashTimedOutOnlyCountsExecutionNotQueueWait() {
        assertFalse("还没开始执行（仍在排队）：等多久都不算超时",
            Uploader.hashTimedOut(false, 0L, Long.MAX_VALUE / 4L));
        assertFalse("刚好到执行上限不算超时",
            Uploader.hashTimedOut(true, 1000L, 1000L + Uploader.HASH_EXEC_TIMEOUT_MS));
        assertTrue("超过执行上限才判超时",
            Uploader.hashTimedOut(true, 1000L, 1000L + Uploader.HASH_EXEC_TIMEOUT_MS + 1L));
    }

    @Test
    public void queuedHashBehindBacklogDoesNotFailOnOldTickTimeout() throws Exception {
        Object job = newJob(file, file.getName(), file.length());
        field("job").set(state(), job);
        setLong(job, "lastTick", 0L);
        invokePrepare(job);
        assertEquals("prepare 应把哈希任务排进后台单线程队列", 1, hashTasks.size());
        assertEquals("排队期间尚未开始执行", false,
            job.getClass().getDeclaredField("hashStarted").getBoolean(job));

        int noticeBefore = UploadNotice.sequence();
        // 模拟批量点击 / 慢盘积压：远超旧的 200 tick（10 秒）总等待时限
        for (int i = 0; i < 260; i++) {
            Uploader.tick();
        }

        assertSame("排队等待不应被 WAIT_HASH 超时判死", job, field("job").get(state()));
        assertEquals("任务仍停在检查相位等待哈希", UploadPhases.CHECKING,
            job.getClass().getDeclaredField("phase").getInt(job));
        assertEquals("不应弹出超时失败提示", noticeBefore, UploadNotice.sequence());
    }

    @Test
    public void runningHashOverExecutionLimitFails() throws Exception {
        Object job = newJob(file, file.getName(), file.length());
        field("job").set(state(), job);
        setLong(job, "lastTick", 0L);
        setBoolean(job, "hashStarted", true);
        setLong(job, "hashStartedAtMs",
            System.nanoTime() / 1000000L - Uploader.HASH_EXEC_TIMEOUT_MS - 5000L);
        int noticeBefore = UploadNotice.sequence();

        Uploader.tick();

        assertNull("真正卡死的执行超时后应摘掉任务", field("job").get(state()));
        assertTrue("应写入超时失败提示", UploadNotice.sequence() > noticeBefore);
    }

    @Test
    public void resetCancelsQueuedHashWithoutPostingResult() throws Exception {
        Object job = newJob(file, file.getName(), file.length());
        field("job").set(state(), job);
        invokePrepare(job);
        assertEquals(1, hashTasks.size());

        Uploader.reset();
        assertNull("reset 应清空当前任务", field("job").get(state()));
        hashTasks.remove(0).run();

        assertTrue("换服 / 重置后旧哈希任务不能再回主线程改状态", mainTasks.isEmpty());
    }

    @Test
    public void hasherCancellationStopsMidFileAndMatchesNormalHash() throws Exception {
        File big = File.createTempFile("explainstone-hash-cancel", ".ogg");
        try {
            Files.write(big.toPath(), new byte[200 * 1024]);
            TrackId normal = Hasher.sha1Of(big);
            assertEquals("不取消时结果应一致", normal, Hasher.sha1Of(big, new Hasher.Cancellation() {
                @Override
                public boolean isCancelled() {
                    return false;
                }
            }));

            final AtomicInteger checks = new AtomicInteger();
            try {
                Hasher.sha1Of(big, new Hasher.Cancellation() {
                    @Override
                    public boolean isCancelled() {
                        return checks.incrementAndGet() > 1;
                    }
                });
                throw new AssertionError("中途取消应抛 IOException");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("cancelled"));
                assertTrue("取消检查应在读完 64KB 块后再次触发", checks.get() >= 2);
            }
        } finally {
            big.delete();
        }
    }
}
