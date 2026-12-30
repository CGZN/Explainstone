package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@link AudioStore} 的读句柄 LRU 与失败清理：同 key 复用、超过上限淘汰最久未用并关闭、
 * tick 结束全部关闭、读失败（越界 / 文件被换）立刻丢句柄并关闭。
 */
public class AudioStoreLruTest {

    private File dir;
    private ManualTasks.ManualQueue queue;

    @Before
    public void setUp() throws Exception {
        queue = new ManualTasks.ManualQueue();
        AudioStore.setTaskQueueForTest(queue);
        // 下载清理现在也是异步的：先把上一轮残留的句柄清干净，但任务只在测试线程上跑
        AudioStore.reset();
        queue.runAll();
        dir = Files.createTempDirectory("explainstone-audiostore").toFile();
    }

    @After
    public void tearDown() {
        AudioStore.reset();
        queue.runAll();
        AudioStore.setTaskQueueForTest(null);
        AudioStore.setReplySinkForTest(null);
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        dir.delete();
    }

    private File file(String name, int bytes) throws Exception {
        File file = new File(dir, name);
        Files.write(file.toPath(), new byte[bytes]);
        return file;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> handles() throws Exception {
        Field field = AudioStore.class.getDeclaredField("HANDLES");
        field.setAccessible(true);
        return (Map<String, Object>) field.get(null);
    }

    private static Object openHandle(File file) throws Exception {
        Method method = AudioStore.class.getDeclaredMethod("openHandle", File.class, String.class);
        method.setAccessible(true);
        return method.invoke(null, file, file.getAbsolutePath());
    }

    private static void readChunk(File file, long offset, byte[] data) throws Exception {
        Method method = AudioStore.class.getDeclaredMethod("readChunk", File.class, long.class,
            byte[].class);
        method.setAccessible(true);
        try {
            method.invoke(null, file, Long.valueOf(offset), data);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof IOException) {
                throw (IOException) e.getCause();
            }
            throw e;
        }
    }

    private static RandomAccessFile rafOf(Object handle) throws Exception {
        Field field = handle.getClass().getDeclaredField("raf");
        field.setAccessible(true);
        return (RandomAccessFile) field.get(handle);
    }

    private static boolean isClosed(Object handle) throws Exception {
        try {
            rafOf(handle).length();
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    @Test
    public void sameKeyReusesHandleAndOverflowEvictsLeastRecentlyUsed() throws Exception {
        File[] files = new File[9];
        for (int i = 0; i < files.length; i++) {
            files[i] = file("f" + i + ".ogg", 8);
        }
        Map<String, Object> handles = handles();
        Object[] opened = new Object[8];
        for (int i = 0; i < 8; i++) {
            opened[i] = openHandle(files[i]);
            assertNotNull(opened[i]);
        }
        assertEquals(8, handles.size());
        assertSame("同 key 必须复用同一句柄", openHandle(files[0]), handles.get(files[0].getAbsolutePath()));

        // 访问顺序 LRU：再次使用 f0 之后，f1 成为最久未用；开第 9 个淘汰 f1 而不是 f0
        // 注意不能再次 handles.get(f1)：访问顺序 Map 的 get 会把 f1 挪到最新
        Object f1Handle = opened[1];
        openHandle(files[8]);
        assertEquals(8, handles.size());
        assertFalse("最久未用的 f1 应被淘汰", handles.containsKey(files[1].getAbsolutePath()));
        assertTrue("刚访问过的 f0 不应被淘汰", handles.containsKey(files[0].getAbsolutePath()));
        assertTrue("被淘汰的句柄必须关闭", isClosed(f1Handle));
        assertTrue("新开的 f8 在表里", handles.containsKey(files[8].getAbsolutePath()));

        // 被淘汰后再要同一个 key：重新打开而不是返回已关闭的旧句柄
        Object reopened = openHandle(files[1]);
        assertNotSame(f1Handle, reopened);
        assertFalse(isClosed(reopened));
    }

    @Test
    public void endTickClosesAllHandles() throws Exception {
        File a = file("a.ogg", 4);
        File b = file("b.ogg", 4);
        Object handleA = openHandle(a);
        Object handleB = openHandle(b);
        assertEquals(2, handles().size());

        // endTick 只把清理排进读线程队列：入队后主线程不碰句柄，读完队列才关闭
        AudioStore.endTick();
        assertEquals("endTick 不得在调用线程直接关句柄", 2, handles().size());
        assertEquals(1, queue.size());
        assertFalse("队列还没跑，句柄不应被关", isClosed(handleA));

        queue.runAll();
        assertTrue(handles().isEmpty());
        assertTrue(isClosed(handleA));
        assertTrue(isClosed(handleB));
    }

    @Test
    public void readFailureDropsAndClosesHandle() throws Exception {
        File file = file("bad-read.ogg", 4);
        readChunk(file, 0L, new byte[4]);
        String key = file.getAbsolutePath();
        Object handle = handles().get(key);
        assertNotNull(handle);

        try {
            readChunk(file, 10L, new byte[4]);
            fail("越界读应当抛 IOException");
        } catch (IOException expected) {
            // 越界 / 截断文件
        }

        assertFalse("读失败的句柄必须从缓存移除", handles().containsKey(key));
        assertTrue("读失败的句柄必须关闭", isClosed(handle));
    }
}
