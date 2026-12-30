package com.ginka.explainstone.server;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.PacketFileChunk;
import com.ginka.explainstone.testutil.ConfigDirRule;

import net.minecraft.entity.player.EntityPlayerMP;

/**
 * 决策 DN 第 4 批：下载路径移出主线程。
 *
 * <p>钉住四件事：分片读盘跑在固定名 daemon 单线程 {@code explainstone-audio-read} 上；
 * 队列卡住时 {@code send / endTick / reset} 立刻返回、回包等队列执行后才发出且保持 FIFO；
 * 同 tick 句柄复用，{@code endTick} 只入队清理、跑完队列才关闭；重置 / 代次推进后迟到请求不回包。
 */
public class AudioReadQueueTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";
    private static final String HEX_MISSING = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;
    private final List<PacketFileChunk> replies = new ArrayList<PacketFileChunk>();
    private ManualTasks.ManualQueue audioQueue;
    private CatalogStore.TaskQueue discardQueue;

    private static final class DiscardCatalogQueue implements CatalogStore.TaskQueue {
        @Override
        public void execute(ExecutorService fallback, Runnable task) {
            // 不跑后台扫描：这些用例只关心下载读盘路径
        }
    }

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        AudioStore.setTaskQueueForTest(null);
        AudioStore.setReplySinkForTest(null);
        CatalogStore.setTaskQueueForTest(null);
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();

        File dir = new File(root, Explainstone.MODID);
        deleteTree(dir);
        assertTrue(dir.isDirectory() || dir.mkdirs());
        File music = new File(dir, "music");
        File store = new File(dir, "store");
        assertTrue(music.isDirectory() || music.mkdirs());
        assertTrue(store.isDirectory() || store.mkdirs());

        byte[] a = pattern(64, 1);
        byte[] b = pattern(64, 2);
        Files.write(new File(store, HEX_A + ".ogg").toPath(), a);
        Files.write(new File(store, HEX_B + ".ogg").toPath(), b);
        String index = "{\"op\":\"v\",\"v\":1}\n"
            + "{\"op\":\"put\",\"id\":\"" + HEX_A + "\",\"name\":\"a.ogg\","
            + "\"size\":64,\"durationMs\":5000,\"codec\":\"vorbis\","
            + "\"mtimeMs\":0,\"addedAt\":0}\n"
            + "{\"op\":\"put\",\"id\":\"" + HEX_B + "\",\"name\":\"b.ogg\","
            + "\"size\":64,\"durationMs\":5000,\"codec\":\"vorbis\","
            + "\"mtimeMs\":0,\"addedAt\":0}\n";
        Files.write(new File(dir, "index.ndjson").toPath(), index.getBytes(StandardCharsets.UTF_8));

        discardQueue = new DiscardCatalogQueue();
        CatalogStore.setTaskQueueForTest(discardQueue);
        CatalogStore.bootstrap();
        assertTrue("夹具应建立可信基线", CatalogStore.isTrusted());

        replies.clear();
        AudioStore.setReplySinkForTest(new AudioStore.ReplySink() {
            @Override
            public void send(EntityPlayerMP player, PacketFileChunk packet) {
                replies.add(packet);
            }
        });
    }

    @After
    public void tearDown() {
        if (audioQueue != null) {
            AudioStore.setTaskQueueForTest(audioQueue);
            AudioStore.reset();
            audioQueue.runAll();
            audioQueue = null;
        }
        AudioStore.setTaskQueueForTest(null);
        AudioStore.setReplySinkForTest(null);
        CatalogStore.setTaskQueueForTest(null);
        CatalogStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        WriteQueue.flushAndWait(5000L);
    }

    @Test
    public void audioReadQueueUsesNamedDaemonWorker() throws Exception {
        assertEquals("explainstone-audio-read", AudioReadQueue.THREAD_NAME);
        AudioStore.setTaskQueueForTest(null);
        final CountDownLatch done = new CountDownLatch(1);
        final String[] name = new String[1];
        final boolean[] daemon = new boolean[1];
        AudioReadQueue.submit(new Runnable() {
            @Override
            public void run() {
                name[0] = Thread.currentThread().getName();
                daemon[0] = Thread.currentThread().isDaemon();
                done.countDown();
            }
        });
        assertTrue("音频读线程应在 5 秒内执行任务", done.await(5, TimeUnit.SECONDS));
        assertEquals("explainstone-audio-read", name[0]);
        assertTrue("后台读线程必须是 daemon，不能拖住关停", daemon[0]);
    }

    @Test
    public void sendAndEndTickDoNotReadDiskOnCallerAndKeepFifo() throws Exception {
        useManualQueue();
        TrackId a = TrackId.parseOrNull(HEX_A);
        TrackId b = TrackId.parseOrNull(HEX_B);

        AudioStore.send(null, a, 0);
        AudioStore.send(null, b, 0);
        assertEquals("两次请求只入队，不在调用线程读盘", 2, audioQueue.size());
        assertTrue("队列还没跑，不应有回包", replies.isEmpty());
        assertTrue("队列还没跑，不应打开句柄", handles().isEmpty());

        audioQueue.runNext();
        assertEquals("按提交顺序回第一个", 1, replies.size());
        assertEquals(HEX_A, replies.get(0).rawId());
        assertEquals(64L, replies.get(0).totalBytes());
        assertArrayEquals(pattern(64, 1), replies.get(0).data());

        audioQueue.runNext();
        assertEquals(2, replies.size());
        assertEquals(HEX_B, replies.get(1).rawId());
        assertArrayEquals(pattern(64, 2), replies.get(1).data());
        Map<String, Object> handles = handles();
        assertEquals("同一 tick 内读过的两个文件句柄都还开着", 2, handles.size());
        Object handleA = firstHandle(handles);

        AudioStore.endTick();
        assertEquals("endTick 只入队清理", 1, audioQueue.size());
        assertEquals("队列还没跑，句柄仍保持原样", 2, handles().size());
        assertFalse(isClosed(handleA));

        audioQueue.runAll();
        assertTrue("跑完 endTick 清理任务后句柄全部关闭并清空", handles().isEmpty());
        assertTrue(isClosed(handleA));
    }

    @Test
    public void resolveByIdWithUnknownIdReturnsNull() {
        TrackId missing = TrackId.parseOrNull(HEX_MISSING);
        assertNull("索引里没有的 id 在实体解析路径应返回 null，不能抛空指针",
            AudioStore.resolveById(missing));
    }

    @Test
    public void missingTrackAndBadIndexReplyMissing() throws Exception {
        useManualQueue();
        TrackId missing = TrackId.parseOrNull(HEX_MISSING);
        AudioStore.send(null, missing, 0);
        assertEquals(1, audioQueue.size());
        audioQueue.runAll();
        assertEquals(1, replies.size());
        assertEquals(HEX_MISSING, replies.get(0).rawId());
        assertEquals("缺失要回 totalBytes=-1 的空片", PacketFileChunk.MISSING,
            replies.get(0).totalBytes());

        replies.clear();
        AudioStore.send(null, TrackId.parseOrNull(HEX_A), 99);
        audioQueue.runAll();
        assertEquals(1, replies.size());
        assertEquals("越界片号回缺失，不能抛异常", PacketFileChunk.MISSING,
            replies.get(0).totalBytes());
    }

    @Test
    public void oldEpochRequestIsDiscardedAndDoesNotAffectNewEpoch() throws Exception {
        useManualQueue();
        TrackId a = TrackId.parseOrNull(HEX_A);

        AudioStore.send(null, a, 0);
        assertEquals(1, audioQueue.size());
        int oldEpoch = ServerSessionEpoch.current();
        ServerSessionEpoch.advance();
        AudioStore.reset();
        assertEquals("reset 也只入队清理", 2, audioQueue.size());

        audioQueue.runAll();
        assertTrue("旧代次的请求不得回包", replies.isEmpty());
        assertTrue("旧代次任务不得留下打开的句柄", handles().isEmpty());

        // 新代次仍正常：新请求排在新清理任务之后，按 FIFO 读取并回包
        AudioStore.send(null, a, 0);
        assertEquals(1, audioQueue.size());
        audioQueue.runAll();
        assertEquals(1, replies.size());
        assertEquals(HEX_A, replies.get(0).rawId());
        assertEquals(64L, replies.get(0).totalBytes());
        assertTrue(ServerSessionEpoch.current() != oldEpoch);
    }

    @Test
    public void blockedQueueKeepsSendEndTickResetNonBlocking() throws Exception {
        useManualQueue();
        TrackId a = TrackId.parseOrNull(HEX_A);
        int epoch = ServerSessionEpoch.current();
        AudioStore.send(null, a, 0);
        AudioStore.endTick();
        AudioStore.endTick();
        AudioStore.reset();
        assertEquals("send / endTick / reset 各自只排任务，调用线程立即返回", 4, audioQueue.size());
        assertTrue("队列被卡住时不能有任何回包", replies.isEmpty());
        assertEquals("请求处理前没有句柄", 0, handles().size());
        assertEquals(epoch, ServerSessionEpoch.current());
    }

    private void useManualQueue() {
        audioQueue = new ManualTasks.ManualQueue();
        AudioStore.setTaskQueueForTest(audioQueue);
    }

    private static byte[] pattern(int length, int seed) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) ((i + seed) & 0xFF);
        }
        return bytes;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> handles() throws Exception {
        Field field = AudioStore.class.getDeclaredField("HANDLES");
        field.setAccessible(true);
        return (Map<String, Object>) field.get(null);
    }

    private static Object firstHandle(Map<String, Object> handles) {
        return handles.values().iterator().next();
    }

    private static boolean isClosed(Object handle) throws Exception {
        Field field = handle.getClass().getDeclaredField("raf");
        field.setAccessible(true);
        RandomAccessFile raf = (RandomAccessFile) field.get(handle);
        try {
            raf.length();
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    private static void deleteTree(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isDirectory()) {
                    deleteTree(file);
                } else {
                    file.delete();
                }
            }
        }
        dir.delete();
    }
}
