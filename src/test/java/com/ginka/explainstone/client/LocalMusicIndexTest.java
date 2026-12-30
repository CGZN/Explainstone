package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.logic.LocalAudioIndex;
import com.ginka.explainstone.logic.LocalFile;
import com.ginka.explainstone.logic.LocalIndexCodec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.PacketUploadReply;

/**
 * {@link LocalMusicIndex} 第 3 批“发现即算”集成单测（U47-C3）：
 * 不启动真实后台线程、不靠 sleep 轮询，用假时钟 + 手动调度器 + 可注入哈希读取口验证
 * 加载复用、名字序预哈希、算前后元数据复核、1000ms 冷却、成功列目录剪枝与不可读目录保表。
 */
public class LocalMusicIndexTest {

    private static final String A = "mp/a.example/25565";
    private static final String B = "mp/b.example/25566";

    private File root;
    private File musicDir;
    private File indexFile;
    private FakeClock clock;
    private ManualStoreScheduler storeScheduler;
    private ManualClientScheduler clientScheduler;
    private ManualWakeScheduler wakeScheduler;

    @Before
    public void setUp() throws IOException {
        root = Files.createTempDirectory("explainstone-local-music-index-").toFile();
        musicDir = new File(root, "music");
        assertTrue(musicDir.mkdirs());
        indexFile = new File(root, "local-index.ndjson");
        clock = new FakeClock(1000L);
        storeScheduler = new ManualStoreScheduler();
        clientScheduler = new ManualClientScheduler();
        wakeScheduler = new ManualWakeScheduler();

        ClientThreads.clearForTest();
        LocalMusicIndex.resetForTest();
        LocalMusicIndex.setClockForTest(clock);
        LocalMusicIndex.setWakeSchedulerForTest(wakeScheduler);
        ClientThreads.setSchedulerForTest(clientScheduler);
    }

    @After
    public void tearDown() {
        LocalMusicIndex.resetForTest();
        ClientThreads.clearForTest();
        deleteTree(root);
    }

    // ------------------------------------------------------------------ 用例

    @Test
    public void stableFilesArePrehashedInNameOrderAndQueriesOnlyReadMemory() throws IOException {
        File b = createTrack("b.ogg", "BBBB");
        File a = createTrack("a.ogg", "AAAA");
        final List<String> hashed = new ArrayList<String>();
        LocalMusicIndex.setHashReaderForTest(new LocalMusicIndex.HashReader() {
            @Override
            public TrackId sha1Of(File file) throws IOException {
                hashed.add(file.getName());
                return Hasher.sha1Of(file);
            }
        });

        LocalMusicIndex.setDir(musicDir);
        attachIndex();
        loadIndex();
        drainClientTasks();

        assertEquals("单线程按名字序预哈希", Arrays.asList("a.ogg", "b.ogg"), hashed);
        LocalFile entryA = entry("a.ogg");
        LocalFile entryB = entry("b.ogg");
        assertId(shaOfContent("AAAA"),
            LocalMusicIndex.knownId("a.ogg", entryA.sizeBytes(), entryA.modifiedMs()));
        assertId(shaOfContent("BBBB"),
            LocalMusicIndex.knownId("b.ogg", entryB.sizeBytes(), entryB.modifiedMs()));
        assertNull("三元组不一致不算命中",
            LocalMusicIndex.knownId("a.ogg", entryA.sizeBytes() + 1L, entryA.modifiedMs()));

        // 发现即算的结果会经存储层防抖落盘
        assertEquals(1, storeScheduler.pendingTasks());
        clock.advance(LocalIndexStore.DEBOUNCE_MS);
        storeScheduler.runNext();
        assertTrue(indexFile.isFile());
        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(
            Files.readAllBytes(indexFile.toPath()));
        assertEquals(shaOfContent("AAAA").hex(),
            decoded.index.identity("a.ogg").sha1Hex());

        // 算完后的查询只读内存：磁盘文件删了也不重新算 / 读文件
        assertTrue(a.delete());
        assertId(shaOfContent("AAAA"),
            LocalMusicIndex.knownId("a.ogg", entryA.sizeBytes(), entryA.modifiedMs()));
        assertEquals("查询不触发额外哈希", 2, hashed.size());
        assertTrue(b.isFile());
    }

    @Test
    public void loadedMatchingTripleReusesSha1WithoutHashing() throws IOException {
        File file = createTrack("reuse.ogg", "REUSE");
        long size = file.length();
        long modified = file.lastModified();
        TrackId id = shaOfContent("REUSE");
        LocalAudioIndex loaded = new LocalAudioIndex();
        assertTrue(loaded.observeFile("reuse.ogg", size, modified));
        assertTrue(loaded.applyHash("reuse.ogg", size, modified, id));
        assertTrue(loaded.markPending(A, "reuse.ogg"));
        writeIndexFile(loaded);

        final AtomicInteger calls = new AtomicInteger();
        LocalMusicIndex.setHashReaderForTest(new LocalMusicIndex.HashReader() {
            @Override
            public TrackId sha1Of(File file) throws IOException {
                calls.incrementAndGet();
                return Hasher.sha1Of(file);
            }
        });
        LocalMusicIndex.setActiveScope(A);
        assertFalse(LocalMusicIndex.isReady());
        assertNull("未加载前关系查询为 null", LocalMusicIndex.relationOf("reuse.ogg"));

        // 先扫描、后加载：加载回调负责用扫描结果对账
        LocalMusicIndex.setDir(musicDir);
        assertEquals(1, clientScheduler.pendingTasks());
        clientScheduler.runNext();
        assertFalse(LocalMusicIndex.isReady());

        attachIndex();
        loadIndex();
        assertEquals("同三元组直接复用 sha1，不重新哈希", 0, calls.get());
        assertEquals("加载对账不该另排哈希任务", 0, clientScheduler.pendingTasks());

        LocalFile entry = entry("reuse.ogg");
        assertId(id, LocalMusicIndex.knownId("reuse.ogg", entry.sizeBytes(), entry.modifiedMs()));
        LocalAudioIndex.Relation relation = LocalMusicIndex.relationOf("reuse.ogg");
        assertNotNull("加载后的当前服关系可查", relation);
        assertEquals(LocalAudioIndex.State.PENDING, relation.state());

        // 全局身份不随客户端会话代次清空
        ClientThreads.reset();
        assertId(id, LocalMusicIndex.knownId("reuse.ogg", entry.sizeBytes(), entry.modifiedMs()));
    }

    @Test
    public void hashReadFailureLeavesSha1EmptyAndRetriesAfterAtLeastOneSecond() throws IOException {
        createTrack("retry.ogg", "RETRY");
        final AtomicInteger calls = new AtomicInteger();
        LocalMusicIndex.setHashReaderForTest(new LocalMusicIndex.HashReader() {
            @Override
            public TrackId sha1Of(File file) throws IOException {
                if (calls.incrementAndGet() == 1) {
                    throw new IOException("simulated read failure");
                }
                return Hasher.sha1Of(file);
            }
        });

        LocalMusicIndex.setDir(musicDir);
        attachIndex();
        loadIndex();
        drainClientTasks();
        assertEquals(1, calls.get());

        LocalFile entry = entry("retry.ogg");
        assertNull("读失败留空",
            LocalMusicIndex.knownId("retry.ogg", entry.sizeBytes(), entry.modifiedMs()));
        assertEquals("失败后安排一次冷却唤醒", 1, wakeScheduler.pendingTasks());
        assertEquals("至少间隔 1000ms 再排", 1000L, wakeScheduler.nextDelay());
        assertEquals("冷却期间没有立即重排", 0, clientScheduler.pendingTasks());

        clock.advance(1000L);
        wakeScheduler.runNext();
        assertEquals("冷却到点补排哈希任务", 1, clientScheduler.pendingTasks());
        drainClientTasks();
        assertEquals(2, calls.get());
        LocalFile after = entry("retry.ogg");
        assertId(shaOfContent("RETRY"),
            LocalMusicIndex.knownId("retry.ogg", after.sizeBytes(), after.modifiedMs()));
    }

    @Test
    public void hashMetadataMismatchLeavesSha1EmptyAndReschedulesAfterCooldown() throws IOException {
        createTrack("change.ogg", "ORIGINAL");
        final byte[] changed = "CHANGED-AND-LONGER".getBytes(StandardCharsets.UTF_8);
        final AtomicInteger calls = new AtomicInteger();
        LocalMusicIndex.setHashReaderForTest(new LocalMusicIndex.HashReader() {
            @Override
            public TrackId sha1Of(File file) throws IOException {
                if (calls.incrementAndGet() == 1) {
                    // 哈希过程中文件被改写：算完后复核大小 / 修改时间必然不一致
                    Files.write(file.toPath(), changed);
                    return shaOfContent("STALE");
                }
                return Hasher.sha1Of(file);
            }
        });

        LocalMusicIndex.setDir(musicDir);
        attachIndex();
        loadIndex();
        drainClientTasks();
        assertEquals(1, calls.get());

        LocalFile before = entry("change.ogg");
        assertNull("哈希前后不一致留空",
            LocalMusicIndex.knownId("change.ogg", before.sizeBytes(), before.modifiedMs()));
        assertEquals(1, wakeScheduler.pendingTasks());
        assertEquals(1000L, wakeScheduler.nextDelay());

        // 新内容被扫描发现并更新身份，但同一名字仍须等满 1000ms 冷却
        clock.advance(200L);
        LocalMusicIndex.requestRefresh();
        drainClientTasks();
        assertEquals("冷却未到不提前重排", 1, calls.get());
        LocalFile after = entry("change.ogg");
        assertTrue(after.sizeBytes() != before.sizeBytes());
        assertNull(LocalMusicIndex.knownId("change.ogg", after.sizeBytes(), after.modifiedMs()));

        clock.advance(800L);
        wakeScheduler.runNext();
        drainClientTasks();
        assertEquals(2, calls.get());
        assertId(shaOfBytes(changed),
            LocalMusicIndex.knownId("change.ogg", after.sizeBytes(), after.modifiedMs()));
        assertNull("旧三元组不再命中",
            LocalMusicIndex.knownId("change.ogg", before.sizeBytes(), before.modifiedMs()));
    }

    @Test
    public void vanishedFileDuringHashLeavesSha1EmptyAndRetriesAfterCooldown() throws IOException {
        createTrack("vanish.ogg", "VANISH");
        final AtomicInteger calls = new AtomicInteger();
        LocalMusicIndex.setHashReaderForTest(new LocalMusicIndex.HashReader() {
            @Override
            public TrackId sha1Of(File file) throws IOException {
                if (calls.incrementAndGet() == 1) {
                    assertTrue("模拟哈希期间文件被删除", file.delete());
                    return shaOfContent("ANY");
                }
                return Hasher.sha1Of(file);
            }
        });

        LocalMusicIndex.setDir(musicDir);
        attachIndex();
        loadIndex();
        drainClientTasks();
        assertEquals(1, calls.get());

        LocalFile entry = entry("vanish.ogg");
        assertNull("文件消失留空",
            LocalMusicIndex.knownId("vanish.ogg", entry.sizeBytes(), entry.modifiedMs()));
        assertEquals(1, wakeScheduler.pendingTasks());
        assertEquals(1000L, wakeScheduler.nextDelay());

        clock.advance(1000L);
        wakeScheduler.runNext();
        drainClientTasks();
        assertEquals("文件仍不存在时在读盘前就失败，不再调用哈希读取",
            1, calls.get());
        assertNull(LocalMusicIndex.knownId("vanish.ogg", entry.sizeBytes(), entry.modifiedMs()));
        assertEquals("文件消失后仍按 1000ms 冷却再排", 1, wakeScheduler.pendingTasks());
        assertEquals(1000L, wakeScheduler.nextDelay());
    }

    @Test
    public void successfulScanPrunesMissingIdentityAndRelations() throws IOException {
        TrackId id = shaOfContent("gone");
        LocalAudioIndex loaded = new LocalAudioIndex();
        assertTrue(loaded.observeFile("gone.ogg", 10L, 100L));
        assertTrue(loaded.applyHash("gone.ogg", 10L, 100L, id));
        assertTrue(loaded.markPending(A, "gone.ogg"));
        writeIndexFile(loaded);

        LocalMusicIndex.setActiveScope(A);
        attachIndex();
        loadIndex();
        assertId(id, LocalMusicIndex.knownId("gone.ogg", 10L, 100L));
        assertNotNull(LocalMusicIndex.relationOf("gone.ogg"));

        // musicDir 存在且成功列出（空目录）：剪掉消失文件及其所有关系
        LocalMusicIndex.setDir(musicDir);
        assertEquals(1, clientScheduler.pendingTasks());
        clientScheduler.runNext();
        assertNull("成功列目录剪掉消失身份",
            LocalMusicIndex.knownId("gone.ogg", 10L, 100L));
        assertNull("关系一起摘掉", LocalMusicIndex.relationOf("gone.ogg"));
    }

    @Test
    public void missingDirectoryDoesNotClearIndexTable() throws IOException {
        TrackId id = shaOfContent("kept");
        LocalAudioIndex loaded = new LocalAudioIndex();
        assertTrue(loaded.observeFile("kept.ogg", 10L, 100L));
        assertTrue(loaded.applyHash("kept.ogg", 10L, 100L, id));
        assertTrue(loaded.markPending(A, "kept.ogg"));
        writeIndexFile(loaded);

        LocalMusicIndex.setActiveScope(A);
        attachIndex();
        loadIndex();

        LocalMusicIndex.setDir(new File(root, "missing-dir"));
        assertEquals(1, clientScheduler.pendingTasks());
        clientScheduler.runNext();
        assertTrue(LocalMusicIndex.entries().isEmpty());
        assertId("目录不存在时保留索引身份", id,
            LocalMusicIndex.knownId("kept.ogg", 10L, 100L));
        LocalAudioIndex.Relation relation = LocalMusicIndex.relationOf("kept.ogg");
        assertNotNull("目录不存在时保留关系", relation);
        assertEquals(LocalAudioIndex.State.PENDING, relation.state());
    }

    @Test
    public void switchingActiveScopeOnlySwitchesLedgerView() throws IOException {
        TrackId id = shaOfContent("scope");
        LocalAudioIndex loaded = new LocalAudioIndex();
        assertTrue(loaded.observeFile("scope.ogg", 10L, 100L));
        assertTrue(loaded.applyHash("scope.ogg", 10L, 100L, id));
        assertTrue(loaded.markPending(A, "scope.ogg"));
        assertTrue(loaded.markUploadFailure(B, "scope.ogg", LocalAudioIndex.REASON_IO_ERROR));
        writeIndexFile(loaded);

        attachIndex();
        loadIndex();
        LocalMusicIndex.setActiveScope(A);
        LocalAudioIndex.Relation a = LocalMusicIndex.relationOf("scope.ogg");
        assertNotNull(a);
        assertEquals(LocalAudioIndex.State.PENDING, a.state());

        LocalMusicIndex.setActiveScope(B);
        LocalAudioIndex.Relation b = LocalMusicIndex.relationOf("scope.ogg");
        assertNotNull(b);
        assertEquals(LocalAudioIndex.State.UNSENT, b.state());
        assertEquals(LocalAudioIndex.REASON_IO_ERROR, b.reason());
        assertTrue(b.retryable());
        assertId("切服不丢全局身份", id,
            LocalMusicIndex.knownId("scope.ogg", 10L, 100L));

        LocalMusicIndex.setActiveScope("bad/key");
        assertNull("非法作用域归一化为 null", LocalMusicIndex.relationOf("scope.ogg"));
        assertId(id, LocalMusicIndex.knownId("scope.ogg", 10L, 100L));
        LocalMusicIndex.setActiveScope("local");
        assertNull(LocalMusicIndex.relationOf("scope.ogg"));
    }

    @Test
    public void zeroByteAndNonOggKeepIdentityButAreNotPrehashed() throws IOException {
        createTrackBytes("empty.ogg", new byte[0]);
        createTrackBytes("note.mp3", "MP3".getBytes(StandardCharsets.UTF_8));
        final AtomicInteger calls = new AtomicInteger();
        LocalMusicIndex.setHashReaderForTest(new LocalMusicIndex.HashReader() {
            @Override
            public TrackId sha1Of(File file) throws IOException {
                calls.incrementAndGet();
                return Hasher.sha1Of(file);
            }
        });

        LocalMusicIndex.setDir(musicDir);
        attachIndex();
        loadIndex();
        assertEquals(1, clientScheduler.pendingTasks());
        clientScheduler.runNext();

        assertEquals("不合条件不排哈希任务", 0, clientScheduler.pendingTasks());
        assertEquals(0, calls.get());
        assertEquals(2, LocalMusicIndex.entries().size());
        LocalFile empty = entry("empty.ogg");
        LocalFile mp3 = entry("note.mp3");
        assertNull(LocalMusicIndex.knownId("empty.ogg", empty.sizeBytes(), empty.modifiedMs()));
        assertNull(LocalMusicIndex.knownId("note.mp3", mp3.sizeBytes(), mp3.modifiedMs()));
    }

    @Test
    public void receiptResultsDriveRelationStatesAndLocalNeverDeleted() throws IOException {
        createTrack("song.ogg", "SONG");
        LocalMusicIndex.setDir(musicDir);
        attachIndex();
        loadIndex();
        drainClientTasks();
        LocalMusicIndex.setActiveScope(A);
        assertEquals(A, LocalMusicIndex.activeScope());
        LocalFile song = entry("song.ogg");
        TrackId id = shaOfContent("SONG");
        assertEquals(id, LocalMusicIndex.knownId("song.ogg", song.sizeBytes(), song.modifiedMs()));

        // ACCEPT 只是进入发片，不改结论
        assertFalse(LocalMusicIndex.markUploadResult("song.ogg", PacketUploadReply.ACCEPT, ""));
        assertNull(LocalMusicIndex.relationOf("song.ogg"));

        // DONE -> pending
        assertTrue(LocalMusicIndex.markUploadPending("song.ogg"));
        assertEquals(LocalAudioIndex.State.PENDING, LocalMusicIndex.relationOf("song.ogg").state());
        assertFalse("重复记同一结论不算变化",
            LocalMusicIndex.markUploadResult("song.ogg", PacketUploadReply.DONE, ""));
        assertEquals(LocalAudioIndex.State.PENDING, LocalMusicIndex.relationOf("song.ogg").state());

        // DUPLICATE -> 视为已登记并删关系
        assertTrue(LocalMusicIndex.markUploadResult("song.ogg", PacketUploadReply.DUPLICATE, ""));
        assertNull(LocalMusicIndex.relationOf("song.ogg"));

        // 手动确认成功 DONE 后也删关系（失败由删除镜像强制刷新恢复）
        assertTrue(LocalMusicIndex.markUploadPending("song.ogg"));
        assertTrue(LocalMusicIndex.markUploadRegistered("song.ogg"));
        assertNull(LocalMusicIndex.relationOf("song.ogg"));

        // 两种冲突 -> need_rename（duplicate_other_name 记服务端现有名字；name_taken 不把 id 当名字）
        assertTrue(LocalMusicIndex.markUploadResult("song.ogg",
            PacketUploadReply.DUPLICATE_OTHER_NAME, "other.ogg"));
        LocalAudioIndex.Relation dup = LocalMusicIndex.relationOf("song.ogg");
        assertEquals(LocalAudioIndex.State.NEED_RENAME, dup.state());
        assertEquals(LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, dup.reason());
        assertEquals("other.ogg", dup.otherName());
        assertFalse(dup.retryable());
        assertTrue(LocalMusicIndex.markUploadResult("song.ogg", PacketUploadReply.NAME_TAKEN, "deadbeef"));
        LocalAudioIndex.Relation taken = LocalMusicIndex.relationOf("song.ogg");
        assertEquals(LocalAudioIndex.State.NEED_RENAME, taken.state());
        assertEquals(LocalAudioIndex.REASON_NAME_TAKEN, taken.reason());
        assertEquals("", taken.otherName());

        // NEED_CONFIRM -> deleted（远端）
        assertTrue(LocalMusicIndex.markUploadResult("song.ogg", PacketUploadReply.NEED_CONFIRM, "song.ogg"));
        LocalAudioIndex.Relation deleted = LocalMusicIndex.relationOf("song.ogg");
        assertEquals(LocalAudioIndex.State.DELETED, deleted.state());
        assertEquals(LocalAudioIndex.REASON_DELETED_LEDGER, deleted.reason());
        assertFalse(deleted.retryable());

        // 其余拒绝码 -> unsent + 对应原因 + retryable
        int[] codes = {
            PacketUploadReply.TOO_LARGE, PacketUploadReply.EMPTY, PacketUploadReply.STORE_FULL,
            PacketUploadReply.QUOTA_BYTES, PacketUploadReply.QUOTA_TRACKS, PacketUploadReply.BAD_NAME,
            PacketUploadReply.SHORT, PacketUploadReply.NO_SESSION, PacketUploadReply.IO_ERROR,
            PacketUploadReply.NOT_OGG, PacketUploadReply.ABORTED,
        };
        String[] reasons = {
            LocalAudioIndex.REASON_TOO_LARGE, LocalAudioIndex.REASON_EMPTY,
            LocalAudioIndex.REASON_STORE_FULL, LocalAudioIndex.REASON_QUOTA_BYTES,
            LocalAudioIndex.REASON_QUOTA_TRACKS, LocalAudioIndex.REASON_BAD_NAME,
            LocalAudioIndex.REASON_SHORT, LocalAudioIndex.REASON_NO_SESSION,
            LocalAudioIndex.REASON_IO_ERROR, LocalAudioIndex.REASON_NOT_OGG,
            LocalAudioIndex.REASON_ABORTED,
        };
        boolean[] retryable = {
            false, false, false, false, false, false,
            true, true, true, false, true,
        };
        for (int i = 0; i < codes.length; i++) {
            boolean changed = LocalMusicIndex.markUploadResult("song.ogg", codes[i], "");
            if (!changed) {
                // 相邻同结论（例如已处于同一原因）允许不变，但状态必须正确
                assertEquals(reasons[i], LocalMusicIndex.relationOf("song.ogg").reason());
            }
            LocalAudioIndex.Relation relation = LocalMusicIndex.relationOf("song.ogg");
            assertEquals(LocalAudioIndex.State.UNSENT, relation.state());
            assertEquals(reasons[i], relation.reason());
            assertEquals(retryable[i], relation.retryable());
            assertEquals(id, relation.sha1());
        }
        // 未知回执码按 aborted
        LocalMusicIndex.markUploadResult("song.ogg", PacketUploadReply.IO_ERROR, "");
        assertTrue(LocalMusicIndex.markUploadResult("song.ogg", 99, ""));
        assertEquals(LocalAudioIndex.REASON_ABORTED, LocalMusicIndex.relationOf("song.ogg").reason());
        assertTrue(LocalMusicIndex.relationOf("song.ogg").retryable());

        // 本端失败直接记 unsent（retryable 由原因码决定）
        assertTrue(LocalMusicIndex.markUploadFailure("song.ogg", LocalAudioIndex.REASON_READ_FAILED));
        assertTrue(LocalMusicIndex.relationOf("song.ogg").retryable());

        // 作用域为空 / 非法时不写任何关系
        LocalMusicIndex.setActiveScope("bad/key");
        assertNull(LocalMusicIndex.activeScope());
        assertFalse(LocalMusicIndex.markUploadPending("song.ogg"));
        assertFalse(LocalMusicIndex.markUploadResult("song.ogg", PacketUploadReply.NEED_CONFIRM, ""));
        LocalMusicIndex.setActiveScope(null);

        // local 作用域永不写也不认 deleted
        LocalMusicIndex.setActiveScope("local");
        assertFalse(LocalMusicIndex.markUploadResult("song.ogg", PacketUploadReply.NEED_CONFIRM, ""));
        assertNull(LocalMusicIndex.relationOf("song.ogg"));
        assertTrue(LocalMusicIndex.markUploadFailure("song.ogg", LocalAudioIndex.REASON_IO_ERROR));
        assertEquals(LocalAudioIndex.State.UNSENT, LocalMusicIndex.relationOf("song.ogg").state());

        // 关系变化经存储层落盘（最终 A 服仍是 deleted；local 关系独立）
        LocalMusicIndex.setActiveScope(A);
        assertTrue(LocalMusicIndex.markUploadResult("song.ogg", PacketUploadReply.NEED_CONFIRM, ""));
        clock.advance(LocalIndexStore.DEBOUNCE_MS);
        storeScheduler.runNext();
        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(
            Files.readAllBytes(indexFile.toPath()));
        assertEquals(LocalAudioIndex.State.DELETED,
            decoded.index.relation(A, "song.ogg").state());
        assertEquals(LocalAudioIndex.State.UNSENT,
            decoded.index.relation("local", "song.ogg").state());
    }

    @Test
    public void hashMismatchInvalidatesSha1RecordsRetryableFailureAndRequeuesPrehash() throws IOException {
        createTrack("rehash.ogg", "REHASH");
        LocalMusicIndex.setDir(musicDir);
        attachIndex();
        loadIndex();
        drainClientTasks();
        LocalMusicIndex.setActiveScope(A);
        LocalFile song = entry("rehash.ogg");
        TrackId original = shaOfContent("REHASH");
        assertEquals(original, LocalMusicIndex.knownId("rehash.ogg", song.sizeBytes(), song.modifiedMs()));

        final AtomicInteger calls = new AtomicInteger();
        final TrackId recalculated = shaOfContent("RECALCULATED");
        LocalMusicIndex.setHashReaderForTest(new LocalMusicIndex.HashReader() {
            @Override
            public TrackId sha1Of(File file) throws IOException {
                calls.incrementAndGet();
                return recalculated;
            }
        });

        assertTrue(LocalMusicIndex.markUploadResult("rehash.ogg", PacketUploadReply.HASH_MISMATCH, ""));
        assertNull("HASH_MISMATCH 立即作废缓存 sha1",
            LocalMusicIndex.knownId("rehash.ogg", song.sizeBytes(), song.modifiedMs()));
        LocalAudioIndex.Relation failed = LocalMusicIndex.relationOf("rehash.ogg");
        assertEquals(LocalAudioIndex.State.UNSENT, failed.state());
        assertEquals(LocalAudioIndex.REASON_HASH_MISMATCH, failed.reason());
        assertTrue(failed.retryable());
        assertNull("旧哈希已清，关系等待绑定新哈希", failed.sha1());
        assertEquals("已重新排预哈希", 1, clientScheduler.pendingTasks());

        drainClientTasks();
        assertEquals(1, calls.get());
        assertEquals(recalculated,
            LocalMusicIndex.knownId("rehash.ogg", song.sizeBytes(), song.modifiedMs()));
        LocalAudioIndex.Relation rebound = LocalMusicIndex.relationOf("rehash.ogg");
        assertEquals(recalculated, rebound.sha1());
        assertEquals(LocalAudioIndex.State.UNSENT, rebound.state());
        assertEquals(LocalAudioIndex.REASON_HASH_MISMATCH, rebound.reason());
        assertTrue(rebound.retryable());
    }

    @Test
    public void catalogReconcileAndDeletedMirrorApplyToCurrentScopeOnly() throws IOException {
        createTrack("cal.ogg", "CAL");
        LocalMusicIndex.setDir(musicDir);
        attachIndex();
        loadIndex();
        drainClientTasks();
        LocalMusicIndex.setActiveScope(A);
        LocalFile file = entry("cal.ogg");
        TrackId id = shaOfContent("CAL");
        TrackId other = shaOfContent("OTHER");

        // DONE -> pending -> 完整目录同名同 sha1：删关系（已登记）
        assertTrue(LocalMusicIndex.markUploadPending("cal.ogg"));
        assertTrue(LocalMusicIndex.onCatalog(Collections.singletonMap("cal.ogg", id), true));
        assertNull(LocalMusicIndex.relationOf("cal.ogg"));

        // pending 在非完整答复保持，在完整答复且仍不存在时回落 unsent
        assertTrue(LocalMusicIndex.markUploadPending("cal.ogg"));
        Map<String, TrackId> empty = Collections.emptyMap();
        assertFalse(LocalMusicIndex.onCatalog(empty, false));
        assertEquals(LocalAudioIndex.State.PENDING, LocalMusicIndex.relationOf("cal.ogg").state());
        assertTrue(LocalMusicIndex.onCatalog(empty, true));
        assertEquals(LocalAudioIndex.State.UNSENT, LocalMusicIndex.relationOf("cal.ogg").state());
        assertEquals("", LocalMusicIndex.relationOf("cal.ogg").reason());

        // 同名异 sha1 -> name_taken；同 sha1 异名 -> duplicate_other_name
        assertTrue(LocalMusicIndex.onCatalog(Collections.singletonMap("cal.ogg", other), true));
        assertEquals(LocalAudioIndex.REASON_NAME_TAKEN, LocalMusicIndex.relationOf("cal.ogg").reason());
        assertTrue(LocalMusicIndex.onCatalog(Collections.singletonMap("alias.ogg", id), true));
        LocalAudioIndex.Relation duplicate = LocalMusicIndex.relationOf("cal.ogg");
        assertEquals(LocalAudioIndex.State.NEED_RENAME, duplicate.state());
        assertEquals(LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, duplicate.reason());
        assertEquals("alias.ogg", duplicate.otherName());

        // 列表重载同样生效
        assertTrue(LocalMusicIndex.onCatalog(
            Collections.singletonList(new TrackEntry(id, "cal.ogg", file.sizeBytes(), 0L)), true));
        assertNull(LocalMusicIndex.relationOf("cal.ogg"));

        // 删除镜像命中 -> deleted；不再命中 -> 回 unsent
        assertTrue(LocalMusicIndex.onDeletedMirror(Collections.singleton(id)));
        assertEquals(LocalAudioIndex.State.DELETED, LocalMusicIndex.relationOf("cal.ogg").state());
        assertFalse(LocalMusicIndex.onDeletedMirror(null));
        assertTrue(LocalMusicIndex.onDeletedMirror(Collections.<TrackId>emptySet()));
        LocalAudioIndex.Relation restored = LocalMusicIndex.relationOf("cal.ogg");
        assertEquals(LocalAudioIndex.State.UNSENT, restored.state());
        assertEquals("", restored.reason());

        // 别服状态不受影响；local 忽略 deleted
        LocalMusicIndex.setActiveScope(B);
        assertTrue(LocalMusicIndex.markUploadPending("cal.ogg"));
        LocalMusicIndex.setActiveScope("local");
        assertFalse(LocalMusicIndex.onDeletedMirror(Collections.singleton(id)));
        assertNull(LocalMusicIndex.relationOf("cal.ogg"));
        assertFalse("local 永不写 deleted", LocalMusicIndex.markUploadResult(
            "cal.ogg", PacketUploadReply.NEED_CONFIRM, ""));
        assertNull(LocalMusicIndex.relationOf("cal.ogg"));
        LocalMusicIndex.setActiveScope(A);
        LocalAudioIndex.Relation aRelation = LocalMusicIndex.relationOf("cal.ogg");
        assertNotNull("A 服关系不受 local/B 服写入影响", aRelation);
        assertEquals(LocalAudioIndex.State.UNSENT, aRelation.state());
        assertEquals("", aRelation.reason());
        LocalMusicIndex.setActiveScope(B);
        assertEquals(LocalAudioIndex.State.PENDING, LocalMusicIndex.relationOf("cal.ogg").state());
    }

    @Test
    public void rememberHashWritesBackCurrentTripleAndClearsQueuedPrehash() throws IOException {
        File file = createTrack("fresh.ogg", "FRESH");
        LocalMusicIndex.setDir(musicDir);
        attachIndex();
        loadIndex();
        // 扫描完成会立刻排预哈希，但先别跑它
        assertEquals(1, clientScheduler.pendingTasks());
        clientScheduler.runNext();
        assertEquals("扫描后已排预哈希任务", 1, clientScheduler.pendingTasks());
        LocalFile entry = entry("fresh.ogg");
        TrackId id = shaOfContent("FRESH");

        final AtomicInteger hashCalls = new AtomicInteger();
        LocalMusicIndex.setHashReaderForTest(new LocalMusicIndex.HashReader() {
            @Override
            public TrackId sha1Of(File target) throws IOException {
                hashCalls.incrementAndGet();
                return Hasher.sha1Of(target);
            }
        });

        // 三元组不一致：拒绝覆盖扫描登记的新身份
        assertFalse(LocalMusicIndex.rememberHash("fresh.ogg", entry.sizeBytes() + 1L,
            entry.modifiedMs(), id));
        assertNull(LocalMusicIndex.knownId("fresh.ogg", entry.sizeBytes(), entry.modifiedMs()));

        // 同三元组回写成功，并清掉尚未开始的预哈希
        assertTrue(LocalMusicIndex.rememberHash("fresh.ogg", entry.sizeBytes(),
            entry.modifiedMs(), id));
        assertEquals(id, LocalMusicIndex.knownId("fresh.ogg", file.length(), file.lastModified()));
        assertFalse("同三元组同 sha1 重复回写不算变化",
            LocalMusicIndex.rememberHash("fresh.ogg", entry.sizeBytes(), entry.modifiedMs(), id));

        drainClientTasks();
        assertEquals("已回写后不再读文件算哈希", 0, hashCalls.get());

        // 身份不存在时创建并回写；未加载时不接受
        LocalMusicIndex.resetForTest();
        storeScheduler = new ManualStoreScheduler();
        assertFalse(LocalMusicIndex.rememberHash("new.ogg", 5L, 10L, id));
        attachIndex();
        loadIndex();
        assertTrue(LocalMusicIndex.rememberHash("new.ogg", 5L, 10L, id));
        assertEquals(id, LocalMusicIndex.knownId("new.ogg", 5L, 10L));
        assertFalse(LocalMusicIndex.rememberHash("new.ogg", 5L, 11L, id));
    }

    @Test
    public void autoUploadGateRequiresReadyScopeMirrorAndRelation() throws IOException {
        assertTrue(AutoUploader.readyToPick(true, A, true, 0));
        assertTrue(AutoUploader.readyToPick(true, "local", true, -1));
        assertFalse(AutoUploader.readyToPick(false, A, true, 0));
        assertFalse(AutoUploader.readyToPick(true, null, true, 0));
        assertFalse(AutoUploader.readyToPick(true, A, false, 0));
        assertFalse(AutoUploader.readyToPick(true, A, true, -1));

        createTrack("gate.ogg", "GATE");
        LocalMusicIndex.setDir(musicDir);
        attachIndex();
        loadIndex();
        drainClientTasks();
        LocalMusicIndex.setActiveScope(A);
        assertTrue("无关系可自动上传", AutoUploader.relationAllows("gate.ogg"));
        assertTrue(LocalMusicIndex.markUploadPending("gate.ogg"));
        assertFalse("pending 不可自动上传", AutoUploader.relationAllows("gate.ogg"));
        assertTrue(LocalMusicIndex.markUploadResult("gate.ogg", PacketUploadReply.QUOTA_BYTES, ""));
        assertFalse("终止失败不可自动上传", AutoUploader.relationAllows("gate.ogg"));
        assertTrue(LocalMusicIndex.markUploadResult("gate.ogg", PacketUploadReply.IO_ERROR, ""));
        assertTrue("可重试失败允许自动重试", AutoUploader.relationAllows("gate.ogg"));
        assertTrue(LocalMusicIndex.markUploadResult("gate.ogg", PacketUploadReply.NEED_CONFIRM, ""));
        assertFalse("deleted 不可自动上传", AutoUploader.relationAllows("gate.ogg"));
        assertTrue(LocalMusicIndex.markUploadResult("gate.ogg", PacketUploadReply.NAME_TAKEN, ""));
        assertFalse("need_rename 不可自动上传", AutoUploader.relationAllows("gate.ogg"));
    }

    // ------------------------------------------------------------------ 辅助

    private void attachIndex() {
        LocalMusicIndex.setIndexFileForTest(indexFile, clock,
            LocalIndexStore.ATOMIC_WRITE, storeScheduler);
    }

    private void loadIndex() {
        assertFalse("加载前 isReady=false", LocalMusicIndex.isReady());
        assertEquals("应排队一次首次读盘", 1, storeScheduler.pendingTasks());
        assertEquals("首次读盘不得延迟", 0L, storeScheduler.nextDelay());
        storeScheduler.runNext();
        assertTrue("加载完成回调后 isReady=true", LocalMusicIndex.isReady());
    }

    private void drainClientTasks() {
        int guard = 0;
        while (clientScheduler.pendingTasks() > 0) {
            clientScheduler.runNext();
            if (++guard > 64) {
                throw new AssertionError("客户端任务未收敛");
            }
        }
    }

    private File createTrack(String name, String content) throws IOException {
        return createTrackBytes(name, content.getBytes(StandardCharsets.UTF_8));
    }

    private File createTrackBytes(String name, byte[] bytes) throws IOException {
        File file = new File(musicDir, name);
        Files.write(file.toPath(), bytes);
        return file;
    }

    private void writeIndexFile(LocalAudioIndex index) throws IOException {
        Files.write(indexFile.toPath(),
            LocalIndexCodec.encodeToString(index).getBytes(StandardCharsets.UTF_8));
    }

    private static LocalFile entry(String name) {
        for (LocalFile file : LocalMusicIndex.entries()) {
            if (name.equals(file.name())) {
                return file;
            }
        }
        throw new AssertionError("扫描快照里找不到 " + name);
    }

    private static void assertId(TrackId expected, TrackId actual) {
        assertNotNull("应查到 sha1", actual);
        assertEquals(expected.hex(), actual.hex());
    }

    private static void assertId(String message, TrackId expected, TrackId actual) {
        assertNotNull(message, actual);
        assertEquals(message, expected.hex(), actual.hex());
    }

    private static TrackId shaOfContent(String content) {
        return shaOfBytes(content.getBytes(StandardCharsets.UTF_8));
    }

    private static TrackId shaOfBytes(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            return TrackId.fromDigest(digest.digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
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

    private static final class FakeClock implements LocalIndexStore.Clock {
        private long now;

        FakeClock(long start) {
            now = start;
        }

        @Override
        public long nowMs() {
            return now;
        }

        void advance(long delta) {
            now += delta;
        }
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

    private static final class ManualClientScheduler implements ClientThreads.Scheduler {
        private final List<Runnable> tasks = new ArrayList<Runnable>();

        @Override
        public void execute(ExecutorService fallback, Runnable task) {
            tasks.add(task);
        }

        int pendingTasks() {
            return tasks.size();
        }

        void runNext() {
            Runnable task = tasks.remove(0);
            task.run();
        }
    }

    private static final class ManualWakeScheduler implements LocalMusicIndex.WakeScheduler {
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
}
