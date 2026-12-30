package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ExecutorService;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.logic.LocalAudioIndex;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.PacketUploadReply;

/**
 * 决策 DO 第 4 批：Uploader 与本地音频索引的接线（U47-C6 / U47-C5）。
 *
 * <ul>
 *   <li>prepare 缓存 sha1 命中时直接复用，不再排后台哈希任务 / 不再读文件算哈希；</li>
 *   <li>未命中算完回写索引（同名 + 大小 + 修改时间）；</li>
 *   <li>服务端回执与本端读盘失败按原因记入当前作用域关系。</li>
 * </ul>
 *
 * <p>不启动真实线程、不靠 sleep；用可注入手动调度器与假主线程投递，测试后可清理静态状态。
 */
public class UploaderIndexWiringTest {

    private static final String A = "mp/a.example/25565";

    private File root;
    private File indexFile;
    private Object previousLocale;
    private ManualStoreScheduler storeScheduler;
    private final List<Runnable> clientTasks = new ArrayList<Runnable>();
    private final List<Runnable> mainTasks = new ArrayList<Runnable>();

    @Before
    public void setUp() throws Exception {
        previousLocale = ClientLocaleStub.install();
        root = Files.createTempDirectory("explainstone-uploader-index-").toFile();
        indexFile = new File(root, "local-index.ndjson");
        clearUploaderState();
        ClientThreads.clearForTest();
        LocalMusicIndex.resetForTest();
        DeletedMirror.reset();
        UploadNotice.clear();

        ClientThreads.setSchedulerForTest(new ClientThreads.Scheduler() {
            @Override
            public void execute(ExecutorService fallback, Runnable task) {
                clientTasks.add(task);
            }
        });
        ClientThreads.setMainPosterForTest(new ClientThreads.MainPoster() {
            @Override
            public boolean post(Runnable task) {
                mainTasks.add(task);
                return true;
            }
        });

        storeScheduler = new ManualStoreScheduler();
        LocalMusicIndex.setIndexFileForTest(indexFile, new LocalIndexStore.Clock() {
            @Override
            public long nowMs() {
                return System.currentTimeMillis();
            }
        }, LocalIndexStore.ATOMIC_WRITE, storeScheduler);
        assertEquals("首次读盘任务应已排队", 1, storeScheduler.tasks.size());
        storeScheduler.runNext();
        assertTrue(LocalMusicIndex.isReady());
        LocalMusicIndex.setActiveScope(A);
    }

    @After
    public void tearDown() throws Exception {
        clearUploaderState();
        LocalMusicIndex.resetForTest();
        ClientThreads.clearForTest();
        DeletedMirror.reset();
        UploadNotice.clear();
        ClientLocaleStub.restore(previousLocale);
        deleteTree(root);
    }

    @Test
    public void prepareCacheHitReusesKnownSha1WithoutHashing() throws Exception {
        File file = createTrack("cache.ogg", "CACHE");
        TrackId id = shaOfContent("CACHE");
        assertTrue(LocalMusicIndex.rememberHash("cache.ogg", file.length(), file.lastModified(), id));

        Object job = newJob(file, "cache.ogg", file.length());
        queue().addLast(job);
        invokePrepare(job);

        assertEquals("命中缓存应直接得到 sha1", id, field(job, "id"));
        assertEquals("命中缓存应直接进入 READY，不排后台哈希", UploadPhases.READY,
            ((Integer) field(job, "phase")).intValue());
        assertEquals("命中缓存不应再排任何客户端任务", 0, clientTasks.size());
        assertTrue("没有回执前不该生成 pending 关系", LocalMusicIndex.relationOf("cache.ogg") == null);
    }

    @Test
    public void prepareMissComputesSha1AndWritesBackIndex() throws Exception {
        File file = createTrack("miss.ogg", "MISS");
        Object job = newJob(file, "miss.ogg", file.length());
        queue().addLast(job);
        invokePrepare(job);

        assertEquals("未命中应排一次后台哈希任务", 1, clientTasks.size());
        clientTasks.remove(0).run();
        TrackId expected = shaOfContent("MISS");
        assertEquals("算完应立刻回写索引",
            expected, LocalMusicIndex.knownId("miss.ogg", file.length(), file.lastModified()));
        assertEquals("哈希结果应投回主线程", 1, mainTasks.size());

        mainTasks.remove(0).run();
        assertEquals(expected, field(job, "id"));
        assertEquals(UploadPhases.READY, ((Integer) field(job, "phase")).intValue());
    }

    @Test
    public void replyFailureRecordsReasonIntoCurrentScope() throws Exception {
        File file = createTrack("reply.ogg", "REPLY");
        TrackId id = shaOfContent("REPLY");
        assertTrue(LocalMusicIndex.rememberHash("reply.ogg", file.length(), file.lastModified(), id));

        Object job = newJob(file, "reply.ogg", file.length());
        field(Uploader.class, "job").set(state(), job);
        Uploader.onReply(new PacketUploadReply(PacketUploadReply.NAME_TAKEN, "deadbeef"));

        LocalAudioIndex.Relation relation = LocalMusicIndex.relationOf("reply.ogg");
        assertNotNull("回执应记入当前作用域", relation);
        assertEquals(LocalAudioIndex.State.NEED_RENAME, relation.state());
        assertEquals(LocalAudioIndex.REASON_NAME_TAKEN, relation.reason());
        assertEquals("", relation.otherName());
        assertNull("失败后任务应已摘掉", field(Uploader.class, "job").get(state()));
    }

    @Test
    public void localHashFailureRecordsReadFailedAsRetryable() throws Exception {
        File missing = new File(root, "gone.ogg");
        assertFalse(missing.exists());
        TrackId old = shaOfContent("OLD");
        // 索引里先有一份同名字身份，但三元组与 Job 不一致（保证不会走缓存命中）
        assertTrue(LocalMusicIndex.rememberHash("gone.ogg", 1L, 999L, old));

        Object job = newJob(missing, "gone.ogg", 1L);
        queue().addLast(job);
        invokePrepare(job);
        assertEquals(1, clientTasks.size());
        clientTasks.remove(0).run();
        assertEquals(1, mainTasks.size());
        mainTasks.remove(0).run();

        LocalAudioIndex.Relation relation = LocalMusicIndex.relationOf("gone.ogg");
        assertNotNull(relation);
        assertEquals(LocalAudioIndex.State.UNSENT, relation.state());
        assertEquals(LocalAudioIndex.REASON_READ_FAILED, relation.reason());
        assertTrue(relation.retryable());
    }

    // ------------------------------------------------------------------ 辅助

    private File createTrack(String name, String content) throws IOException {
        File file = new File(root, name);
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static TrackId shaOfContent(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            return TrackId.fromDigest(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Field field(Class<?> type, String name) throws Exception {
        try {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (java.lang.NoSuchFieldException e) {
            if (type != Uploader.class) {
                throw e;
            }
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

    private static Object field(Object target, String name) throws Exception {
        return field(target.getClass(), name).get(target);
    }

    @SuppressWarnings("unchecked")
    private static Deque<Object> queue() throws Exception {
        return (Deque<Object>) field(Uploader.class, "queue").get(state());
    }

    @SuppressWarnings("unchecked")
    private static void clearUploaderState() throws Exception {
        field(Uploader.class, "job").set(state(), null);
        ((Deque<Object>) field(Uploader.class, "queue").get(state())).clear();
        ((Deque<Object>) field(Uploader.class, "confirmQueue").get(state())).clear();
        ((Queue<Object>) field(Uploader.class, "READ_RESULTS").get(state())).clear();
        field(Uploader.class, "tick").setLong(state(), 0L);
    }

    private static Object newJob(File file, String name, long size) throws Exception {
        Class<?> jobType = Class.forName("com.ginka.explainstone.client.Uploader$Job");
        Constructor<?> ctor = jobType.getDeclaredConstructor(
            File.class, String.class, long.class, boolean.class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(file, name, Long.valueOf(size), Boolean.TRUE, Boolean.FALSE);
    }

    private static void invokePrepare(Object job) throws Exception {
        Method prepare = Uploader.class.getDeclaredMethod("prepare", job.getClass(), TrackId.class);
        prepare.setAccessible(true);
        prepare.invoke(null, job, null);
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteTree(child);
                }
            }
        }
        file.delete();
    }

    private static final class ManualStoreScheduler implements LocalIndexStore.Scheduler {
        private static final class Task {
            final Runnable runnable;
            final long delayMs;

            Task(Runnable runnable, long delayMs) {
                this.runnable = runnable;
                this.delayMs = delayMs;
            }
        }

        final List<Task> tasks = new ArrayList<Task>();

        @Override
        public void schedule(Runnable task, long delayMs) {
            tasks.add(new Task(task, delayMs));
        }

        void runNext() {
            Task task = tasks.remove(0);
            task.runnable.run();
        }
    }
}
