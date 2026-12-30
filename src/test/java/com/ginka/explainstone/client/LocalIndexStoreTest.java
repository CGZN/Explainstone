package com.ginka.explainstone.client;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.logic.LocalAudioIndex;
import com.ginka.explainstone.logic.LocalIndexCodec;
import com.ginka.explainstone.media.TrackId;

/**
 * {@link LocalIndexStore} 第 2 批存储层独立测试：不接游戏入口、不靠真实线程与 sleep 轮询。
 *
 * <p>用假时钟 + 手动调度器 + 可注入写盘入口驱动：覆盖异步读盘与 isReady、0 字节/缺失/未知版本规则、
 * 500ms 防抖与 2000ms 最长等待合并写、原子替换失败保留旧文件、5000ms 失败重试、坏行忽略后的全量
 * 紧凑重写，以及文件 4096 / 作用域 32 的容量截断。
 */
public class LocalIndexStoreTest {

    private static final String A = "mp/a.example/25565";
    private static final String B = "mp/b.example/25566";

    private File dir;

    @Before
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("explainstone-local-index-store-").toFile();
    }

    @After
    public void tearDown() {
        deleteTree(dir);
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

    private static TrackId sha(String seed) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-1");
            return TrackId.fromDigest(digest.digest(seed.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static LocalAudioIndex indexWithFile(String name, String seed) {
        LocalAudioIndex index = new LocalAudioIndex();
        assertTrue(index.observeFile(name, 10L, 100L));
        assertTrue(index.applyHash(name, 10L, 100L, sha(seed)));
        return index;
    }

    private static LocalAudioIndex twoServerIndex() {
        LocalAudioIndex index = new LocalAudioIndex();
        assertTrue(index.observeFile("a.ogg", 10L, 100L));
        assertTrue(index.observeFile("b.ogg", 20L, 200L));
        TrackId ida = sha("a");
        TrackId idb = sha("b");
        assertTrue(index.applyHash("a.ogg", 10L, 100L, ida));
        assertTrue(index.applyHash("b.ogg", 20L, 200L, idb));
        assertTrue(index.markPending(A, "a.ogg"));
        assertTrue(index.markDeleted(A, "b.ogg"));
        assertTrue(index.markUploadFailure(B, "a.ogg", LocalAudioIndex.REASON_IO_ERROR));
        assertTrue(index.markNeedRename(B, "b.ogg",
            LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, "other.ogg"));
        return index;
    }

    private static void writeFile(File file, String text) throws IOException {
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private static void runLoad(LocalIndexStore store, ManualScheduler scheduler) {
        assertFalse("读盘完成前 isReady=false", store.isReady());
        assertEquals("构造后立即排队读盘", 1, scheduler.pendingTasks());
        assertEquals("首次读盘不得延迟", 0L, scheduler.nextDelay());
        scheduler.runNext();
        assertTrue(store.isReady());
    }

    private static final class FakeClock implements LocalIndexStore.Clock {
        private long now;

        FakeClock(long start) {
            now = start;
        }

        @Override
        public long nowMs() {
            return now;
        }

        long now() {
            return now;
        }

        void set(long value) {
            now = value;
        }

        void advance(long delta) {
            now += delta;
        }
    }

    private static final class ManualScheduler implements LocalIndexStore.Scheduler {
        private static final class Task {
            final Runnable runnable;
            final long delayMs;

            Task(Runnable runnable, long delayMs) {
                this.runnable = runnable;
                this.delayMs = delayMs;
            }
        }

        private final List<Task> tasks = new ArrayList<Task>();

        @Override
        public void schedule(Runnable task, long delayMs) {
            tasks.add(new Task(task, delayMs));
        }

        int pendingTasks() {
            return tasks.size();
        }

        long nextDelay() {
            return tasks.get(0).delayMs;
        }

        void runNext() {
            Task task = tasks.remove(0);
            task.runnable.run();
        }
    }

    private static final class RecordingWriter implements LocalIndexStore.WriteEntry {
        private final LocalIndexStore.WriteEntry delegate;
        int calls;
        File lastTarget;
        File lastTemp;

        RecordingWriter(LocalIndexStore.WriteEntry delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(File target, File temp, byte[] bytes) throws IOException {
            calls++;
            lastTarget = target;
            lastTemp = temp;
            delegate.write(target, temp, bytes);
        }
    }

    /** 第一次写盘模拟“临时文件已写了一半、原子替换失败”，之后委托真实原子写。 */
    /** 第一次写盘执行期间再提交一份新快照（验证写盘期间新提交另起一轮防抖）。 */
    private static final class ReentrantWriter implements LocalIndexStore.WriteEntry {
        private final LocalIndexStore.WriteEntry delegate;
        private LocalIndexStore store;
        private LocalAudioIndex next;
        int calls;

        ReentrantWriter(LocalIndexStore.WriteEntry delegate) {
            this.delegate = delegate;
        }

        void arm(LocalIndexStore store, LocalAudioIndex next) {
            this.store = store;
            this.next = next;
        }

        @Override
        public void write(File target, File temp, byte[] bytes) throws IOException {
            calls++;
            if (calls == 1 && store != null) {
                assertTrue(store.requestWrite(next));
            }
            delegate.write(target, temp, bytes);
        }
    }

    private static final class FailOnceWriter implements LocalIndexStore.WriteEntry {
        private final LocalIndexStore.WriteEntry delegate;
        int calls;

        FailOnceWriter(LocalIndexStore.WriteEntry delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(File target, File temp, byte[] bytes) throws IOException {
            calls++;
            if (calls == 1) {
                Files.write(temp.toPath(), "partial".getBytes(StandardCharsets.UTF_8));
                throw new IOException("simulated atomic replace failure");
            }
            delegate.write(target, temp, bytes);
        }
    }

    @Test
    public void initialLoadIsAsyncAndMissingOrEmptyFileIsWritable() throws IOException {
        assertEquals("explainstone-local-index-write", LocalIndexStore.THREAD_NAME);

        File missing = new File(dir, "missing.ndjson");
        FakeClock clock = new FakeClock(0L);
        ManualScheduler scheduler = new ManualScheduler();
        LocalIndexStore store = new LocalIndexStore(missing, clock,
            LocalIndexStore.ATOMIC_WRITE, scheduler);
        assertFalse("加载完成前 isReady=false", store.isReady());
        assertEquals(1, scheduler.pendingTasks());
        assertEquals(0L, scheduler.nextDelay());
        assertFalse("加载完成前不接受写入",
            store.requestWrite(indexWithFile("early.ogg", "early")));
        assertEquals("被拒绝的写入不排任务", 1, scheduler.pendingTasks());
        scheduler.runNext();
        assertTrue(store.isReady());
        assertTrue("文件不存在按空索引可写", store.isWritable());
        assertEquals(0, store.snapshot().fileCount());
        store.shutdown();

        File empty = new File(dir, "empty.ndjson");
        assertTrue(empty.createNewFile());
        FakeClock emptyClock = new FakeClock(0L);
        ManualScheduler emptyScheduler = new ManualScheduler();
        LocalIndexStore emptyStore = new LocalIndexStore(empty, emptyClock,
            LocalIndexStore.ATOMIC_WRITE, emptyScheduler);
        runLoad(emptyStore, emptyScheduler);
        assertTrue("0 字节按空索引可写", emptyStore.isWritable());
        assertEquals(0, emptyStore.snapshot().fileCount());
        assertEquals(0L, empty.length());
        emptyStore.shutdown();
    }

    @Test
    public void writeTwoServersThenNewStoreReadsSameFields() throws IOException {
        File file = new File(dir, "local-index.ndjson");
        FakeClock clock = new FakeClock(100L);
        ManualScheduler scheduler = new ManualScheduler();
        RecordingWriter writer = new RecordingWriter(LocalIndexStore.ATOMIC_WRITE);
        LocalIndexStore store = new LocalIndexStore(file, clock, writer, scheduler);
        runLoad(store, scheduler);

        LocalAudioIndex index = twoServerIndex();
        assertTrue(store.requestWrite(index));
        assertEquals(1, scheduler.pendingTasks());
        assertEquals(LocalIndexStore.DEBOUNCE_MS, scheduler.nextDelay());
        assertFalse(file.exists());

        clock.advance(LocalIndexStore.DEBOUNCE_MS);
        scheduler.runNext();
        assertEquals(1, writer.calls);
        assertEquals(file, writer.lastTarget);
        assertEquals(new File(file.getPath() + ".tmp"), writer.lastTemp);
        assertEquals("临时文件与目标同目录", file.getParentFile(),
            writer.lastTemp.getParentFile());
        assertTrue(file.isFile());
        assertFalse(new File(file.getPath() + ".tmp").exists());
        assertEquals(0, scheduler.pendingTasks());

        String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        assertTrue("版本行固定 v=1", text.startsWith("{\"op\":\"v\",\"v\":1}\n"));

        FakeClock readClock = new FakeClock(0L);
        ManualScheduler readScheduler = new ManualScheduler();
        LocalIndexStore reader = new LocalIndexStore(file, readClock,
            LocalIndexStore.ATOMIC_WRITE, readScheduler);
        runLoad(reader, readScheduler);
        assertTrue(reader.isWritable());
        LocalAudioIndex loaded = reader.snapshot();
        assertEquals(index.files(), loaded.files());
        assertEquals(index.relations(), loaded.relations());
        assertEquals(new ArrayList<String>(index.servers()),
            new ArrayList<String>(loaded.servers()));

        // snapshot() 返回独立副本：改返回值不能污染存储层的下一份快照
        assertTrue(loaded.removeFile("a.ogg"));
        assertNotNull(reader.snapshot().identity("a.ogg"));
        assertNotNull(reader.snapshot().relation(A, "a.ogg"));
        reader.shutdown();
        store.shutdown();
    }

    @Test
    public void debounceCoalescesMultipleWritesIntoLatestSnapshot() throws IOException {
        File file = new File(dir, "debounce.ndjson");
        FakeClock clock = new FakeClock(0L);
        ManualScheduler scheduler = new ManualScheduler();
        RecordingWriter writer = new RecordingWriter(LocalIndexStore.ATOMIC_WRITE);
        LocalIndexStore store = new LocalIndexStore(file, clock, writer, scheduler);
        runLoad(store, scheduler);

        LocalAudioIndex first = indexWithFile("a.ogg", "a");
        assertTrue(store.requestWrite(first));
        assertEquals(1, scheduler.pendingTasks());
        assertEquals(LocalIndexStore.DEBOUNCE_MS, scheduler.nextDelay());

        clock.advance(300L);
        LocalAudioIndex second = indexWithFile("a.ogg", "a");
        assertTrue(second.observeFile("b.ogg", 20L, 200L));
        assertTrue(second.applyHash("b.ogg", 20L, 200L, sha("b")));
        assertTrue(store.requestWrite(second));
        assertEquals("等待期间再次提交仍只排一个写任务", 1, scheduler.pendingTasks());
        assertEquals("原任务仍按首次 500ms 醒来", 500L, scheduler.nextDelay());

        // t=500：静默截止已推到 800ms，任务提前醒后按剩余 300ms 重排，不写盘
        clock.advance(200L);
        assertEquals(500L, clock.now());
        scheduler.runNext();
        assertEquals(0, writer.calls);
        assertEquals(1, scheduler.pendingTasks());
        assertEquals(300L, scheduler.nextDelay());

        // t=800：合并成一次写，落盘的是第二次提交的最新快照
        clock.advance(300L);
        scheduler.runNext();
        assertEquals(1, writer.calls);
        assertEquals(0, scheduler.pendingTasks());
        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(
            Files.readAllBytes(file.toPath()));
        assertEquals(1, decoded.version);
        assertEquals(0, decoded.badLines);
        assertEquals(2, decoded.index.fileCount());
        assertNotNull(decoded.index.identity("a.ogg"));
        assertNotNull(decoded.index.identity("b.ogg"));
        store.shutdown();
    }

    @Test
    public void maxWaitForcesWriteDespiteContinuousChanges() throws IOException {
        File file = new File(dir, "maxwait.ndjson");
        FakeClock clock = new FakeClock(0L);
        ManualScheduler scheduler = new ManualScheduler();
        RecordingWriter writer = new RecordingWriter(LocalIndexStore.ATOMIC_WRITE);
        LocalIndexStore store = new LocalIndexStore(file, clock, writer, scheduler);
        runLoad(store, scheduler);

        clock.set(0L);
        LocalAudioIndex index = indexWithFile("a.ogg", "a");
        assertTrue("首次变脏在 t=0，启动 2000ms 最长等待", store.requestWrite(index));
        assertEquals(LocalIndexStore.DEBOUNCE_MS, scheduler.nextDelay());
        long[] updateTimes = {400L, 800L, 1200L, 1600L, 1900L};
        long[] wakeTimes = {500L, 900L, 1300L, 1700L, 2000L};
        long[] remainingAfterWake = {400L, 400L, 400L, 300L};
        for (int i = 0; i < updateTimes.length; i++) {
            clock.set(updateTimes[i]);
            assertTrue(index.observeFile("u" + i + ".ogg", i + 1L, 100L));
            assertTrue(store.requestWrite(index));
            clock.set(wakeTimes[i]);
            assertEquals(1, scheduler.pendingTasks());
            scheduler.runNext();
            if (i < updateTimes.length - 1) {
                assertEquals("截止前不能写", 0, writer.calls);
                assertEquals(1, scheduler.pendingTasks());
                assertEquals(remainingAfterWake[i], scheduler.nextDelay());
            }
        }
        assertEquals("连续变化下最迟 2000ms 必须写一次", 1, writer.calls);
        assertEquals(2000L, clock.now());
        assertEquals(0, scheduler.pendingTasks());
        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(
            Files.readAllBytes(file.toPath()));
        assertEquals(6, decoded.index.fileCount());
        assertNotNull("落盘的是最后一次提交的快照", decoded.index.identity("u4.ogg"));
        store.shutdown();
    }

    @Test
    public void atomicReplaceFailurePreservesOldFileAndCleansTemp() throws IOException {
        File file = new File(dir, "atomic-fail.ndjson");
        LocalAudioIndex oldIndex = indexWithFile("old.ogg", "old");
        writeFile(file, LocalIndexCodec.encodeToString(oldIndex));
        byte[] oldBytes = Files.readAllBytes(file.toPath());

        FakeClock clock = new FakeClock(1000L);
        ManualScheduler scheduler = new ManualScheduler();
        FailOnceWriter writer = new FailOnceWriter(LocalIndexStore.ATOMIC_WRITE);
        LocalIndexStore store = new LocalIndexStore(file, clock, writer, scheduler);
        runLoad(store, scheduler);
        assertTrue(store.isWritable());

        LocalAudioIndex newIndex = indexWithFile("new.ogg", "new");
        assertTrue(store.requestWrite(newIndex));
        clock.advance(LocalIndexStore.DEBOUNCE_MS);
        scheduler.runNext();

        assertEquals(1, writer.calls);
        assertArrayEquals("原子替换失败时旧文件必须逐字节完整", oldBytes,
            Files.readAllBytes(file.toPath()));
        assertFalse("半份临时文件必须清理", new File(file.getPath() + ".tmp").exists());
        LocalIndexCodec.Decoded stillOld = LocalIndexCodec.decode(
            Files.readAllBytes(file.toPath()));
        assertNotNull(stillOld.index.identity("old.ogg"));
        assertNull(stillOld.index.identity("new.ogg"));
        assertEquals("内存快照已是新内容，等待重试", newIndex.files(),
            store.snapshot().files());
        assertEquals(1, scheduler.pendingTasks());
        assertEquals(LocalIndexStore.RETRY_MS, scheduler.nextDelay());
        store.shutdown();
    }

    @Test
    public void writeFailureRetriesAfter5000AndWritesLatestSnapshot() throws IOException {
        File file = new File(dir, "retry.ndjson");
        LocalAudioIndex oldIndex = indexWithFile("old.ogg", "old");
        writeFile(file, LocalIndexCodec.encodeToString(oldIndex));
        byte[] oldBytes = Files.readAllBytes(file.toPath());

        FakeClock clock = new FakeClock(0L);
        ManualScheduler scheduler = new ManualScheduler();
        FailOnceWriter writer = new FailOnceWriter(LocalIndexStore.ATOMIC_WRITE);
        LocalIndexStore store = new LocalIndexStore(file, clock, writer, scheduler);
        runLoad(store, scheduler);

        LocalAudioIndex first = indexWithFile("first.ogg", "first");
        assertTrue(store.requestWrite(first));
        clock.advance(LocalIndexStore.DEBOUNCE_MS);
        scheduler.runNext();
        assertEquals(1, writer.calls);
        assertEquals("失败后隔 5000ms 重试", LocalIndexStore.RETRY_MS,
            scheduler.nextDelay());
        assertArrayEquals(oldBytes, Files.readAllBytes(file.toPath()));

        // 重试等待期间提交新快照：不提前写，但重试时用最新快照
        clock.advance(1000L);
        LocalAudioIndex latest = indexWithFile("latest.ogg", "latest");
        assertTrue(store.requestWrite(latest));
        assertEquals(1, writer.calls);
        assertEquals(1, scheduler.pendingTasks());
        assertEquals(LocalIndexStore.RETRY_MS, scheduler.nextDelay());

        // 5499ms：提前醒来仍不写，补排剩余 1ms；旧文件仍然完整
        clock.set(5499L);
        scheduler.runNext();
        assertEquals(1, writer.calls);
        assertEquals(1, scheduler.pendingTasks());
        assertEquals(1L, scheduler.nextDelay());
        assertArrayEquals(oldBytes, Files.readAllBytes(file.toPath()));

        // 5500ms：真正重试成功，写入的是等待期间提交的最新快照
        clock.set(5500L);
        scheduler.runNext();
        assertEquals(2, writer.calls);
        assertEquals(0, scheduler.pendingTasks());
        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(
            Files.readAllBytes(file.toPath()));
        assertEquals(1, decoded.version);
        assertEquals(0, decoded.badLines);
        assertEquals(1, decoded.index.fileCount());
        assertNotNull(decoded.index.identity("latest.ogg"));
        assertNull(decoded.index.identity("first.ogg"));
        assertFalse(new File(file.getPath() + ".tmp").exists());
        store.shutdown();
    }

    @Test
    public void newSubmissionDuringWriteStartsNewDebounceCycle() throws IOException {
        File file = new File(dir, "in-flight.ndjson");
        FakeClock clock = new FakeClock(0L);
        ManualScheduler scheduler = new ManualScheduler();
        ReentrantWriter writer = new ReentrantWriter(LocalIndexStore.ATOMIC_WRITE);
        LocalIndexStore store = new LocalIndexStore(file, clock, writer, scheduler);
        runLoad(store, scheduler);

        LocalAudioIndex first = indexWithFile("first.ogg", "first");
        LocalAudioIndex next = indexWithFile("next.ogg", "next");
        writer.arm(store, next);
        assertTrue(store.requestWrite(first));
        clock.set(LocalIndexStore.DEBOUNCE_MS);
        scheduler.runNext();

        assertEquals("第一次写盘执行一次", 1, writer.calls);
        assertEquals("写盘期间的新提交要另排一次任务", 1, scheduler.pendingTasks());
        assertEquals("新一轮按 500ms 防抖重新计时", LocalIndexStore.DEBOUNCE_MS,
            scheduler.nextDelay());

        clock.set(2L * LocalIndexStore.DEBOUNCE_MS);
        scheduler.runNext();
        assertEquals("第二次写盘落最新快照", 2, writer.calls);
        assertEquals(0, scheduler.pendingTasks());
        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(
            Files.readAllBytes(file.toPath()));
        assertNotNull(decoded.index.identity("next.ogg"));
        assertNull(decoded.index.identity("first.ogg"));
        store.shutdown();
    }

    @Test
    public void unknownOrMissingVersionRunsReadOnlyWithoutOverwriting() throws IOException {
        LocalAudioIndex base = indexWithFile("a.ogg", "a");
        String encoded = LocalIndexCodec.encodeToString(base);
        String body = encoded.substring(encoded.indexOf('\n') + 1);

        File v2File = new File(dir, "v2.ndjson");
        writeFile(v2File, "{\"op\":\"v\",\"v\":2}\n" + body);
        byte[] v2Bytes = Files.readAllBytes(v2File.toPath());
        FakeClock clock = new FakeClock(0L);
        ManualScheduler scheduler = new ManualScheduler();
        LocalIndexStore v2Store = new LocalIndexStore(v2File, clock,
            LocalIndexStore.ATOMIC_WRITE, scheduler);
        runLoad(v2Store, scheduler);
        assertTrue(v2Store.isReady());
        assertFalse("大于 1 的版本只读运行", v2Store.isWritable());
        assertNotNull("已知行仍可读", v2Store.snapshot().identity("a.ogg"));
        assertFalse("只读时拒绝写入",
            v2Store.requestWrite(indexWithFile("b.ogg", "b")));
        assertEquals("只读时不得排写任务", 0, scheduler.pendingTasks());
        assertArrayEquals("不得覆盖原文件", v2Bytes, Files.readAllBytes(v2File.toPath()));
        v2Store.shutdown();

        File noVersionFile = new File(dir, "noversion.ndjson");
        writeFile(noVersionFile, body);
        byte[] noVersionBytes = Files.readAllBytes(noVersionFile.toPath());
        FakeClock noVersionClock = new FakeClock(0L);
        ManualScheduler noVersionScheduler = new ManualScheduler();
        LocalIndexStore noVersionStore = new LocalIndexStore(noVersionFile, noVersionClock,
            LocalIndexStore.ATOMIC_WRITE, noVersionScheduler);
        runLoad(noVersionStore, noVersionScheduler);
        assertFalse("缺失版本行只读运行", noVersionStore.isWritable());
        assertFalse(noVersionStore.requestWrite(indexWithFile("b.ogg", "b")));
        assertEquals(0, noVersionScheduler.pendingTasks());
        assertArrayEquals("不得覆盖原文件", noVersionBytes,
            Files.readAllBytes(noVersionFile.toPath()));
        noVersionStore.shutdown();
    }

    @Test
    public void badLinesAreIgnoredAndNextWriteRewritesCleanFile() throws IOException {
        File file = new File(dir, "bad.ndjson");
        LocalAudioIndex clean = indexWithFile("good.ogg", "good");
        String dirty = LocalIndexCodec.encodeToString(clean)
            + "{not json\n"
            + "{\"op\":\"future\",\"payload\":1}\n";
        writeFile(file, dirty);

        FakeClock clock = new FakeClock(0L);
        ManualScheduler scheduler = new ManualScheduler();
        LocalIndexStore store = new LocalIndexStore(file, clock,
            LocalIndexStore.ATOMIC_WRITE, scheduler);
        runLoad(store, scheduler);
        assertTrue("坏行忽略，v=1 仍可写", store.isWritable());
        LocalAudioIndex snapshot = store.snapshot();
        assertNotNull(snapshot.identity("good.ogg"));
        assertEquals(1, snapshot.fileCount());

        assertTrue(store.requestWrite(snapshot));
        clock.advance(LocalIndexStore.DEBOUNCE_MS);
        scheduler.runNext();
        String rewritten = new String(Files.readAllBytes(file.toPath()),
            StandardCharsets.UTF_8);
        assertEquals("全量紧凑重写会清掉坏行与未知行",
            LocalIndexCodec.encodeToString(clean), rewritten);
        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(
            Files.readAllBytes(file.toPath()));
        assertEquals(0, decoded.badLines);
        assertEquals(0, decoded.unknownOps);
        store.shutdown();
    }

    @Test
    public void capacityTruncationAppliedOnLoad() throws IOException {
        TrackId id = sha("cap");
        StringBuilder text = new StringBuilder();
        text.append("{\"op\":\"v\",\"v\":1}\n");
        text.append("{\"op\":\"file\",\"name\":\"a.ogg\",\"size\":10,"
            + "\"mtimeMs\":100,\"sha1\":\"").append(id.hex()).append("\"}\n");
        for (int i = 0; i < LocalAudioIndex.MAX_FILES + 4; i++) {
            String name = String.format(Locale.ROOT, "f%04d.ogg", Integer.valueOf(i));
            text.append("{\"op\":\"file\",\"name\":\"").append(name)
                .append("\",\"size\":1,\"mtimeMs\":2,\"sha1\":\"\"}\n");
        }
        for (int i = 0; i < LocalAudioIndex.MAX_SCOPES + 1; i++) {
            text.append("{\"op\":\"rel\",\"server\":\"mp/s").append(i)
                .append(".example/25565\",\"name\":\"a.ogg\",\"sha1\":\"")
                .append(id.hex())
                .append("\",\"state\":\"pending\",\"reason\":\"\","
                    + "\"retryable\":false,\"otherName\":\"\"}\n");
        }
        File file = new File(dir, "cap.ndjson");
        writeFile(file, text.toString());

        FakeClock clock = new FakeClock(0L);
        ManualScheduler scheduler = new ManualScheduler();
        LocalIndexStore store = new LocalIndexStore(file, clock,
            LocalIndexStore.ATOMIC_WRITE, scheduler);
        runLoad(store, scheduler);
        assertTrue(store.isWritable());
        LocalAudioIndex snapshot = store.snapshot();
        assertEquals(LocalAudioIndex.MAX_FILES, snapshot.fileCount());
        assertEquals(LocalAudioIndex.MAX_SCOPES, snapshot.servers().size());
        assertNotNull(snapshot.identity("a.ogg"));
        assertNotNull(snapshot.identity("f4094.ogg"));
        assertNull("按名字序截掉超出的身份", snapshot.identity("f4095.ogg"));
        assertNull(snapshot.identity("f4099.ogg"));
        assertNull("淘汰最久未活动的作用域",
            snapshot.relation("mp/s0.example/25565", "a.ogg"));
        assertNotNull(snapshot.relation("mp/s1.example/25565", "a.ogg"));
        assertNotNull(snapshot.relation("mp/s32.example/25565", "a.ogg"));
        store.shutdown();
    }

    @Test
    public void loadListenerFiresOnceAfterReady() {
        File missing = new File(dir, "listener.ndjson");
        FakeClock clock = new FakeClock(0L);
        ManualScheduler scheduler = new ManualScheduler();
        final List<LocalIndexStore> notified = new ArrayList<LocalIndexStore>();
        LocalIndexStore store = new LocalIndexStore(missing, clock,
            LocalIndexStore.ATOMIC_WRITE, scheduler, new LocalIndexStore.LoadListener() {
                @Override
                public void onLoaded(LocalIndexStore loaded) {
                    assertTrue("回调时 isReady 已经为 true", loaded.isReady());
                    notified.add(loaded);
                }
            });
        assertFalse(store.isReady());
        assertTrue(notified.isEmpty());
        scheduler.runNext();
        assertEquals(1, notified.size());
        assertSame(store, notified.get(0));
        assertTrue(store.isReady());
        store.shutdown();
    }
}
