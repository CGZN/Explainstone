package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * G9-C3：提交时的 Ogg 页头探测回调没有存活检查——任务被取消 / 换服之后迟到的主线程回调
 * 还会往 UploadNotice 写提示。这里用可注入调度器手动推进后台与主线程两步。
 */
public class UploaderProbeCallbackTest {

    private final List<Runnable> probeTasks = new ArrayList<Runnable>();
    private final List<Runnable> mainTasks = new ArrayList<Runnable>();
    private File file;
    private Object previousLocale;

    @Before
    public void setUp() throws Exception {
        previousLocale = ClientLocaleStub.install();
        clearState();
        UploadNotice.clear();
        ClientThreads.clearForTest();
        file = File.createTempFile("explainstone-probe", ".ogg");
        Files.write(file.toPath(), new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        ClientThreads.setSchedulerForTest(new ClientThreads.Scheduler() {
            @Override
            public void execute(ExecutorService fallback, Runnable task) {
                probeTasks.add(task);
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
    }

    private static Object newJob(File file, String name, long size) throws Exception {
        Class<?> jobType = Class.forName("com.ginka.explainstone.client.Uploader$Job");
        Constructor<?> ctor = jobType.getDeclaredConstructor(
            File.class, String.class, long.class, boolean.class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(file, name, size, true, false);
    }

    private static void invokeCheckOgg(Object job) throws Exception {
        Method method = Uploader.class.getDeclaredMethod("checkOggAsync", job.getClass());
        method.setAccessible(true);
        method.invoke(null, job);
    }

    @Test
    public void staleProbeCallbackDoesNotPostNotice() throws Exception {
        Object stale = newJob(file, "fake.ogg", file.length());
        invokeCheckOgg(stale);
        assertEquals(1, probeTasks.size());
        probeTasks.remove(0).run();
        assertEquals("后台探测完应回主线程一条回调", 1, mainTasks.size());

        // 还没跑到主线程前任务已被取消 / 换服
        field("job").set(state(), null);
        int before = UploadNotice.sequence();
        mainTasks.remove(0).run();
        assertEquals("已作废任务的提示不能写进 UploadNotice", before, UploadNotice.sequence());
    }

    @Test
    public void liveProbeCallbackStillPostsNotice() throws Exception {
        Object live = newJob(file, "fake-live.ogg", file.length());
        field("job").set(state(), live);
        invokeCheckOgg(live);
        assertEquals(1, probeTasks.size());
        probeTasks.remove(0).run();
        assertEquals(1, mainTasks.size());

        int before = UploadNotice.sequence();
        mainTasks.remove(0).run();
        assertTrue("存活任务仍应收到 not-ogg 提示", UploadNotice.sequence() > before);
    }
}
