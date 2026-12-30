package com.ginka.explainstone.client;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;

import net.minecraft.util.math.BlockPos;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.client.FileFetcher.ManualResult;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ChunkPlan;
import com.ginka.explainstone.net.PacketFileChunk;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;
import com.ginka.explainstone.util.Log;

/**
 * {@link FileFetcher} 门面与播放列表预取接线（决策 DQ 第 3 批）：
 * <ul>
 *   <li>从非过期 {@code PLAYING} / {@code PAUSED} 快照与当前曲目上报生成需求并按优先级取回；</li>
 *   <li>多曲目顺序预取、快照变化后的需求重算、活动任务不因需求消失而中断；</li>
 *   <li>手动取回不打断活动任务、排在自动预取之前且同 id 去重；</li>
 *   <li>同一内容 id 的多个别名共享活动进度与缺席状态；</li>
 *   <li>非法总长 / 乱序 / 改总长 / 摘要不符失败并清掉 {@code .part}；</li>
 *   <li>两片写入由 {@link CacheStore} 落地并收尾改名；</li>
 *   <li>第 4 批：多别名成功后一并作废分析缓存并立即重扫、目录替换剪掉失效手动项、reload / 断线清理。</li>
 * </ul>
 */
public class FileFetcherTest {

    private static final long NOW = 1000000L;
    private static final long STALE_MS = 5L * 60L * 1000L;

    private File cacheDir;
    private File storeDir;
    private final List<Runnable> io = new ArrayList<Runnable>();
    private final List<Runnable> main = new ArrayList<Runnable>();
    private final List<Record> sent = new ArrayList<Record>();

    private static final class Record {
        final TrackId id;
        final int index;

        Record(TrackId id, int index) {
            this.id = id;
            this.index = index;
        }
    }

    @Before
    public void setUp() throws Exception {
        FileFetcher.clearForTest();
        CacheStore.clearForTest();
        ClientThreads.clearForTest();
        ClientSpeakerCache.clear();
        resetCatalog();
        TrackAnalysisCache.clear();
        setStatic(SpeakerPlayback.class, "scanCooldown", Integer.valueOf(0));
        io.clear();
        main.clear();
        sent.clear();

        cacheDir = newTempDir();
        storeDir = newTempDir();
        TrackLibrary.setCacheDir(cacheDir);
        TrackLibrary.setStoreDir(storeDir);

        ClientThreads.setSchedulerForTest(new ClientThreads.Scheduler() {
            @Override
            public void execute(ExecutorService fallback, Runnable task) {
                io.add(task);
            }
        });
        ClientThreads.setMainPosterForTest(new ClientThreads.MainPoster() {
            @Override
            public boolean post(Runnable task) {
                main.add(task);
                return true;
            }
        });
        FileFetcher.setRequestSenderForTest(new FileFetcher.RequestSender() {
            @Override
            public void send(TrackId id, int index) {
                sent.add(new Record(id, index));
            }
        });
    }

    @After
    public void tearDown() throws Exception {
        FileFetcher.clearForTest();
        CacheStore.clearForTest();
        ClientThreads.clearForTest();
        ClientSpeakerCache.clear();
        resetCatalog();
        TrackAnalysisCache.clear();
        setStatic(SpeakerPlayback.class, "scanCooldown", Integer.valueOf(0));
        TrackLibrary.setCacheDir(null);
        TrackLibrary.setStoreDir(null);
        deleteDir(cacheDir);
        deleteDir(storeDir);
    }

    private static byte[] idBytes(String key) {
        return ("audio:" + key).getBytes(StandardCharsets.UTF_8);
    }

    private static TrackId idOf(byte[] data) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(data);
        return Hasher.finish(digest);
    }

    private static byte[] smallData(String key) {
        return idBytes(key);
    }

    private static TrackEntry entry(String name, byte[] data) {
        return new TrackEntry(idOf(data), name, data.length, 600000L);
    }

    private static TrackEntry entry(String name, TrackId id, long size) {
        return new TrackEntry(id, name, size, 600000L);
    }

    /** 两片文件：第一片恰好 28 KiB，第二片很小；整份内容的 sha1 就是它的 id。 */
    private static final class TwoChunkData {
        final byte[] first = new byte[ChunkPlan.CHUNK_BYTES];
        final byte[] second = new byte[64];
        final byte[] whole;
        final TrackId id;

        TwoChunkData(String key) {
            int seed = key.length() * 7 + 3;
            for (int i = 0; i < first.length; i++) {
                first[i] = (byte) (i * 11 + seed);
            }
            for (int i = 0; i < second.length; i++) {
                second[i] = (byte) (i * 5 + 17);
            }
            whole = new byte[first.length + second.length];
            System.arraycopy(first, 0, whole, 0, first.length);
            System.arraycopy(second, 0, whole, first.length, second.length);
            id = idOf(whole);
        }
    }

    private File cacheFile(TrackId id) {
        return new File(cacheDir, id.hex() + ".ogg");
    }

    private File partFile(TrackId id) {
        return new File(cacheDir, id.hex() + ".ogg.part");
    }

    private List<TrackId> sentIds() {
        List<TrackId> ids = new ArrayList<TrackId>();
        for (Record record : sent) {
            ids.add(record.id);
        }
        return ids;
    }

    private void pumpIo() {
        for (int guard = 0; !io.isEmpty(); guard++) {
            if (guard > 1000) {
                throw new AssertionError("IO 任务未收敛");
            }
            io.remove(0).run();
        }
    }

    private void pumpAll() {
        for (int guard = 0; guard < 1000; guard++) {
            if (!io.isEmpty()) {
                io.remove(0).run();
                continue;
            }
            if (!main.isEmpty()) {
                main.remove(0).run();
                continue;
            }
            return;
        }
        throw new AssertionError("后台 IO / 主线程回调未收敛");
    }

    private void completeSingle(String name, byte[] data) {
        FileFetcher.onChunk(new PacketFileChunk(idOf(data), data.length, 0, data));
        pumpAll();
    }

    private static void clearQueuesAndSent(List<Runnable> ioQueue, List<Runnable> mainQueue,
                                           List<Record> sentList) {
        ioQueue.clear();
        mainQueue.clear();
        sentList.clear();
    }

    @SuppressWarnings("unchecked")
    private static Map<BlockPos, Object> speakerCacheMap() throws Exception {
        Field field = ClientSpeakerCache.class.getDeclaredField("CACHE");
        field.setAccessible(true);
        return (Map<BlockPos, Object>) field.get(null);
    }

    private static void snapshot(int slot, PlaybackState state, int current, PlayMode mode,
                                 long elapsedMs, long durationMs, long receivedAtMonoMs,
                                 String... tracks) throws Exception {
        ClientSpeakerCache.Snapshot snapshot = new ClientSpeakerCache.Snapshot(state,
            state == PlaybackState.PLAYING, elapsedMs, durationMs, current, 100, 32, mode,
            Arrays.asList(tracks), receivedAtMonoMs, 0L, 0L, 0L, "");
        speakerCacheMap().put(new BlockPos(slot, 64, slot), snapshot);
    }

    private static void catalog(TrackEntry... entries) throws Exception {
        List<TrackEntry> list = new ArrayList<TrackEntry>();
        Map<String, TrackEntry> index = new LinkedHashMap<String, TrackEntry>();
        for (TrackEntry entry : entries) {
            list.add(entry);
            index.put(entry.name(), entry);
        }
        setCatalogField("version", Integer.valueOf(1));
        setCatalogField("entries", Collections.unmodifiableList(list));
        setCatalogField("byName", index);
    }

    private static void resetCatalog() throws Exception {
        setCatalogField("version", Integer.valueOf(ClientCatalog.UNKNOWN));
        setCatalogField("entries", Collections.<TrackEntry>emptyList());
        setCatalogField("byName", Collections.<String, TrackEntry>emptyMap());
    }

    private static Object catalogState() throws Exception {
        Field field = ClientCatalog.class.getDeclaredField("STATE");
        field.setAccessible(true);
        return field.get(null);
    }

    private static void setCatalogField(String name, Object value) throws Exception {
        Object state = catalogState();
        Field field = state.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(state, value);
    }

    private static void setStatic(Class<?> type, String name, Object value) throws Exception {
        try {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            field.set(null, value);
        } catch (java.lang.NoSuchFieldException e) {
            Field stateField = type.getDeclaredField("STATE");
            stateField.setAccessible(true);
            Object state = stateField.get(null);
            Field field = state.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(state, value);
        }
    }

    private static Object analysisState() throws Exception {
        Field field = TrackAnalysisCache.class.getDeclaredField("STATE");
        field.setAccessible(true);
        return field.get(null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Set<String>> keysOfTrack() throws Exception {
        Object state = analysisState();
        Field field = state.getClass().getDeclaredField("keysOfTrack");
        field.setAccessible(true);
        return (Map<String, Set<String>>) field.get(state);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> trackOfKey() throws Exception {
        Object state = analysisState();
        Field field = state.getClass().getDeclaredField("trackOfKey");
        field.setAccessible(true);
        return (Map<String, String>) field.get(state);
    }

    private static void seedAnalysis(String track) throws Exception {
        String key = track + "|";
        Set<String> keys = new LinkedHashSet<String>();
        keys.add(key);
        keysOfTrack().put(track, keys);
        trackOfKey().put(key, track);
    }

    private static int scanCooldown() throws Exception {
        Object state = speakerState();
        Field field = state.getClass().getDeclaredField("scanCooldown");
        field.setAccessible(true);
        return ((Integer) field.get(state)).intValue();
    }

    private static Object speakerState() throws Exception {
        Field field = SpeakerPlayback.class.getDeclaredField("STATE");
        field.setAccessible(true);
        return field.get(null);
    }

    private static File newTempDir() throws Exception {
        File dir = File.createTempFile("explainstone-fetch", "");
        assertTrue(dir.delete());
        assertTrue(dir.mkdirs());
        return dir;
    }

    private static void deleteDir(File dir) {
        if (dir == null) {
            return;
        }
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        dir.delete();
    }

    @Test
    public void prefetchesSequenceInPriorityOrderAndCompletesEachTrack() throws Exception {
        byte[] a = smallData("A");
        byte[] b = smallData("B");
        byte[] c = smallData("C");
        TrackId idA = idOf(a);
        TrackId idB = idOf(b);
        TrackId idC = idOf(c);
        catalog(entry("A.ogg", a), entry("B.ogg", b), entry("C.ogg", c));
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "A.ogg", "B.ogg", "C.ogg");

        FileFetcher.tick(true, NOW);
        assertEquals(Collections.singletonList(idA), sentIds());
        assertEquals(0, sent.get(0).index);
        assertTrue(FileFetcher.isActive("A.ogg"));
        assertEquals(0, FileFetcher.progressPercent("A.ogg"));

        FileFetcher.onChunk(new PacketFileChunk(idA, a.length, 0, a));
        assertEquals("最后一片收齐后在等落盘收尾", 100, FileFetcher.progressPercent("A.ogg"));
        FileFetcher.tick(true, NOW);
        assertEquals("收尾中不重复发请求", 1, sent.size());
        pumpAll();
        assertFalse(FileFetcher.isActive("A.ogg"));
        assertEquals(-1, FileFetcher.progressPercent("A.ogg"));
        assertArrayEquals(a, Files.readAllBytes(cacheFile(idA).toPath()));
        assertFalse(partFile(idA).exists());

        FileFetcher.tick(true, NOW);
        assertEquals(Arrays.asList(idA, idB), sentIds());
        assertTrue(FileFetcher.isActive("B.ogg"));
        completeSingle("B.ogg", b);
        assertFalse(FileFetcher.isActive("B.ogg"));

        FileFetcher.tick(true, NOW);
        assertEquals(Arrays.asList(idA, idB, idC), sentIds());
        assertTrue(FileFetcher.isActive("C.ogg"));
    }

    @Test
    public void twoChunkSuccessWritesAndFinalizesThroughCacheStore() throws Exception {
        TwoChunkData data = new TwoChunkData("multi");
        catalog(entry("multi.ogg", data.id, data.whole.length));
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW, "multi.ogg");

        FileFetcher.tick(true, NOW);
        assertEquals(Collections.singletonList(data.id), sentIds());
        FileFetcher.onChunk(new PacketFileChunk(data.id, data.whole.length, 0, data.first));
        assertEquals(ChunkPlan.progressPercent(data.first.length, data.whole.length),
            FileFetcher.progressPercent("multi.ogg"));
        assertEquals(2, sent.size());
        assertEquals(1, sent.get(1).index);
        pumpIo();
        assertTrue("非末片应已写出 .part", partFile(data.id).exists());
        assertFalse(cacheFile(data.id).exists());

        FileFetcher.onChunk(new PacketFileChunk(data.id, data.whole.length, 1, data.second));
        assertEquals(100, FileFetcher.progressPercent("multi.ogg"));
        assertTrue(FileFetcher.isActive("multi.ogg"));
        FileFetcher.tick(true, NOW);
        assertEquals("收尾中不重发", 2, sent.size());
        pumpAll();
        assertFalse(FileFetcher.isActive("multi.ogg"));
        assertEquals(-1, FileFetcher.progressPercent("multi.ogg"));
        assertFalse(partFile(data.id).exists());
        assertTrue(cacheFile(data.id).exists());
        assertArrayEquals(data.whole, Files.readAllBytes(cacheFile(data.id).toPath()));
    }

    @Test
    public void manualRequestQueuesBehindActiveAndBeforeAutomaticPrefetch() throws Exception {
        byte[] a = smallData("A");
        byte[] b = smallData("B");
        byte[] c = smallData("C");
        byte[] m = smallData("M");
        byte[] p = smallData("P");
        TrackId idA = idOf(a);
        TrackId idB = idOf(b);
        TrackId idC = idOf(c);
        TrackId idM = idOf(m);
        TrackId idP = idOf(p);
        catalog(entry("A.ogg", a), entry("B.ogg", b), entry("C.ogg", c),
            entry("M.ogg", m), entry("P.ogg", p));
        Files.write(cacheFile(idP).toPath(), p);
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "A.ogg", "C.ogg");

        FileFetcher.tick(true, NOW);
        assertEquals(Collections.singletonList(idA), sentIds());
        assertEquals(ManualResult.ALREADY_PRESENT, FileFetcher.requestManual("P.ogg"));
        assertEquals(ManualResult.UNKNOWN, FileFetcher.requestManual("missing.ogg"));
        assertEquals(ManualResult.ACTIVE, FileFetcher.requestManual("A.ogg"));
        assertEquals(ManualResult.QUEUED, FileFetcher.requestManual("B.ogg"));
        assertEquals(ManualResult.QUEUED, FileFetcher.requestManual("M.ogg"));
        assertEquals("同 id 重复手动请求合并并保持原顺序",
            ManualResult.QUEUED, FileFetcher.requestManual("B.ogg"));

        FileFetcher.tick(true, NOW);
        assertEquals("手动请求不打断当前活动任务", 1, sent.size());
        assertTrue(FileFetcher.isActive("A.ogg"));

        completeSingle("A.ogg", a);
        FileFetcher.tick(true, NOW);
        assertEquals(Arrays.asList(idA, idB), sentIds());
        completeSingle("B.ogg", b);
        FileFetcher.tick(true, NOW);
        assertEquals(Arrays.asList(idA, idB, idM), sentIds());
        completeSingle("M.ogg", m);
        FileFetcher.tick(true, NOW);
        assertEquals(Arrays.asList(idA, idB, idM, idC), sentIds());
        assertTrue(FileFetcher.isActive("C.ogg"));
    }

    @Test
    public void demandRecalculationRemovesVanishedTrackButKeepsActive() throws Exception {
        byte[] a = smallData("A");
        byte[] b = smallData("B");
        byte[] c = smallData("C");
        TrackId idA = idOf(a);
        TrackId idC = idOf(c);
        catalog(entry("A.ogg", a), entry("B.ogg", b), entry("C.ogg", c));
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "A.ogg", "B.ogg", "C.ogg");

        FileFetcher.tick(true, NOW);
        assertEquals(Collections.singletonList(idA), sentIds());

        ClientSpeakerCache.clear();
        snapshot(2, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "A.ogg", "C.ogg");
        FileFetcher.tick(true, NOW);
        assertEquals("自动需求变化不打断活动任务", 1, sent.size());
        assertTrue(FileFetcher.isActive("A.ogg"));

        completeSingle("A.ogg", a);
        FileFetcher.tick(true, NOW);
        assertEquals("已移出快照的 B 不再排队，直接取 C", Arrays.asList(idA, idC), sentIds());
        assertTrue(FileFetcher.isActive("C.ogg"));

        ClientSpeakerCache.clear();
        snapshot(3, PlaybackState.STOPPED, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "A.ogg", "C.ogg");
        FileFetcher.tick(true, NOW);
        assertTrue("快照 STOPPED 也不取消已经启动的任务", FileFetcher.isActive("C.ogg"));
        assertEquals(2, sent.size());

        completeSingle("C.ogg", c);
        FileFetcher.tick(true, NOW);
        assertEquals("STOPPED 不再生成新的自动需求", 2, sent.size());
        assertFalse(FileFetcher.isActive("C.ogg"));
    }

    @Test
    public void missingTrackRequestIsLoggedAtInfoOncePerTrack() throws Exception {
        byte[] a = smallData("A");
        catalog(entry("A.ogg", a));
        final List<String> lines = new ArrayList<String>();
        Log.setSinkForTest(new Log.Sink() {
            @Override
            public void log(String level, String message, Throwable error) {
                lines.add(level + "|" + message);
            }
        });
        try {
            FileFetcher.reportCurrent("A.ogg");
            FileFetcher.tick(true, NOW);
            FileFetcher.tick(true, NOW);
        } finally {
            Log.clearSinkForTest();
        }
        int hits = 0;
        for (String line : lines) {
            if (line.startsWith("info|本设备没有曲目「A.ogg」id=")
                && line.endsWith("，向服务端请求")) {
                hits++;
            }
        }
        assertEquals("取回开始应打到 latest.log 可见的 info 级，且每首只记一次", 1, hits);
    }

    @Test
    public void currentReportStartsWithoutSnapshotAndStopsWithReport() throws Exception {
        byte[] a = smallData("A");
        TrackId idA = idOf(a);
        catalog(entry("A.ogg", a));

        FileFetcher.reportCurrent("A.ogg");
        FileFetcher.tick(true, NOW);
        assertEquals(Collections.singletonList(idA), sentIds());
        assertTrue(FileFetcher.isActive("A.ogg"));

        FileFetcher.tick(true, NOW);
        assertEquals("没有新快照与上报也不中断活动任务", 1, sent.size());
        assertTrue(FileFetcher.isActive("A.ogg"));

        completeSingle("A.ogg", a);
        FileFetcher.tick(true, NOW);
        assertFalse(FileFetcher.isActive("A.ogg"));
        assertEquals("上报消失后不再生成需求", 1, sent.size());
    }

    @Test
    public void stoppedAndStaleSnapshotsDoNotFetchButPausedDoes() throws Exception {
        byte[] a = smallData("A");
        byte[] b = smallData("B");
        TrackId idA = idOf(a);
        catalog(entry("A.ogg", a), entry("B.ogg", b));

        snapshot(1, PlaybackState.STOPPED, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "A.ogg", "B.ogg");
        FileFetcher.tick(true, NOW);
        assertTrue("STOPPED 快照不产生自动需求", sent.isEmpty());
        assertFalse(FileFetcher.isActive("A.ogg"));

        ClientSpeakerCache.clear();
        snapshot(2, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L,
            NOW - STALE_MS, "A.ogg", "B.ogg");
        FileFetcher.tick(true, NOW);
        assertTrue("过期快照不产生自动需求", sent.isEmpty());

        ClientSpeakerCache.clear();
        snapshot(3, PlaybackState.PAUSED, 0, PlayMode.SEQUENCE, 0L, 600000L,
            NOW - STALE_MS + 1L, "A.ogg", "B.ogg");
        FileFetcher.tick(true, NOW);
        assertEquals("未过期的 PAUSED 快照仍可预取", Collections.singletonList(idA), sentIds());
        assertTrue(FileFetcher.isActive("A.ogg"));
    }

    @Test
    public void illegalTotalAndWrongChunkRejectWithoutLeavingFiles() throws Exception {
        byte[] data = smallData("bad");
        TrackId id = idOf(data);
        catalog(entry("bad.ogg", data));
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW, "bad.ogg");

        FileFetcher.tick(true, NOW);
        assertEquals(1, sent.size());
        FileFetcher.onChunk(new PacketFileChunk(id, 0L, 0, data));
        pumpAll();
        assertFalse(FileFetcher.isActive("bad.ogg"));
        assertEquals("非法总长失败后退避，不立刻重发", 1, sent.size());
        assertEquals(0, cacheDir.listFiles().length);

        FileFetcher.reset();
        ClientSpeakerCache.clear();
        clearQueuesAndSent(io, main, sent);
        snapshot(2, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW, "bad.ogg");
        FileFetcher.tick(true, NOW);
        assertEquals(1, sent.size());
        FileFetcher.onChunk(new PacketFileChunk(id, data.length, 1, data));
        pumpAll();
        assertFalse("索引与在途请求不符必须失败", FileFetcher.isActive("bad.ogg"));
        assertEquals(1, sent.size());
        assertEquals(0, cacheDir.listFiles().length);

        FileFetcher.reset();
        ClientSpeakerCache.clear();
        clearQueuesAndSent(io, main, sent);
        snapshot(3, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW, "bad.ogg");
        FileFetcher.tick(true, NOW);
        byte[] tooLong = new byte[data.length + 1];
        FileFetcher.onChunk(new PacketFileChunk(id, data.length, 0, tooLong));
        pumpAll();
        assertFalse("单片长度不符必须失败", FileFetcher.isActive("bad.ogg"));
        assertEquals(0, cacheDir.listFiles().length);
    }

    @Test
    public void changedTotalAfterStartFailsAndCleansPartial() throws Exception {
        TwoChunkData data = new TwoChunkData("changed");
        catalog(entry("changed.ogg", data.id, data.whole.length));
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "changed.ogg");

        FileFetcher.tick(true, NOW);
        FileFetcher.onChunk(new PacketFileChunk(data.id, data.whole.length, 0, data.first));
        pumpIo();
        assertTrue(partFile(data.id).exists());
        assertEquals(2, sent.size());

        FileFetcher.onChunk(new PacketFileChunk(data.id, data.whole.length + 1L, 1, data.second));
        pumpAll();
        assertFalse(FileFetcher.isActive("changed.ogg"));
        assertFalse("失败后不得留下 .part", partFile(data.id).exists());
        assertFalse("失败后不得留下成品", cacheFile(data.id).exists());
        FileFetcher.tick(true, NOW);
        assertEquals("失败后进入退避，不立刻重发", 2, sent.size());
    }

    @Test
    public void checksumMismatchFailsAndCleansCache() throws Exception {
        byte[] expected = smallData("expected");
        byte[] received = smallData("received");
        TrackId id = idOf(expected);
        catalog(entry("check.ogg", expected));
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW, "check.ogg");

        FileFetcher.tick(true, NOW);
        FileFetcher.onChunk(new PacketFileChunk(id, received.length, 0, received));
        pumpAll();
        assertFalse(FileFetcher.isActive("check.ogg"));
        assertFalse("摘要不符不得落地成品", cacheFile(id).exists());
        assertFalse("摘要不符必须清掉 .part", partFile(id).exists());
        assertEquals(1, sent.size());
    }

    @Test
    public void aliasesShareActiveProgressAndAbsentState() throws Exception {
        TwoChunkData data = new TwoChunkData("alias");
        catalog(entry("alias1.ogg", data.id, data.whole.length),
            entry("alias2.ogg", data.id, data.whole.length));
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "alias1.ogg", "alias2.ogg");

        FileFetcher.tick(true, NOW);
        assertEquals("同一 id 多个别名只产生一次请求", 1, sent.size());
        assertEquals(data.id, sent.get(0).id);
        assertTrue(FileFetcher.isActive("alias1.ogg"));
        assertTrue(FileFetcher.isActive("alias2.ogg"));
        assertEquals(0, FileFetcher.progressPercent("alias1.ogg"));
        assertEquals(0, FileFetcher.progressPercent("alias2.ogg"));
        assertEquals(ManualResult.ACTIVE, FileFetcher.requestManual("alias2.ogg"));

        FileFetcher.onChunk(new PacketFileChunk(data.id, data.whole.length, 0, data.first));
        int half = ChunkPlan.progressPercent(data.first.length, data.whole.length);
        assertEquals(half, FileFetcher.progressPercent("alias1.ogg"));
        assertEquals(half, FileFetcher.progressPercent("alias2.ogg"));
        pumpIo();
        assertTrue(partFile(data.id).exists());

        FileFetcher.onChunk(PacketFileChunk.missing(data.id.hex()));
        pumpAll();
        assertFalse(FileFetcher.isActive("alias1.ogg"));
        assertFalse(FileFetcher.isActive("alias2.ogg"));
        assertEquals(-1, FileFetcher.progressPercent("alias1.ogg"));
        assertEquals(-1, FileFetcher.progressPercent("alias2.ogg"));
        assertTrue(FileFetcher.isAbsent("alias1.ogg"));
        assertTrue(FileFetcher.isAbsent("alias2.ogg"));
        assertFalse(cacheFile(data.id).exists());
        assertFalse(partFile(data.id).exists());
    }

    @Test
    public void aliasSuccessInvalidatesAllAliasesAndRequestsRescan() throws Exception {
        byte[] data = smallData("alias-success");
        TrackId id = idOf(data);
        catalog(entry("alias1.ogg", data), entry("alias2.ogg", data),
            entry("other.ogg", smallData("alias-other")));
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "alias1.ogg");
        seedAnalysis("alias1.ogg");
        seedAnalysis("alias2.ogg");
        seedAnalysis("other.ogg");
        setStatic(SpeakerPlayback.class, "scanCooldown", Integer.valueOf(4));

        FileFetcher.tick(true, NOW);
        assertEquals(Collections.singletonList(id), sentIds());
        FileFetcher.onChunk(new PacketFileChunk(id, data.length, 0, data));
        pumpAll();

        assertFalse("主别名作废", keysOfTrack().containsKey("alias1.ogg"));
        assertFalse("共享同一 id 的别名也作废", keysOfTrack().containsKey("alias2.ogg"));
        assertTrue("其它曲目不整表清空", keysOfTrack().containsKey("other.ogg"));
        assertFalse("旧指纹键同步清除", trackOfKey().containsKey("alias2.ogg|"));
        assertEquals("成功后立即重扫", 0, scanCooldown());
    }

    @Test
    public void refetchInvalidatesAllAliasesAndQueuesImmediateRetry() throws Exception {
        byte[] data = smallData("alias-refetch");
        TrackId id = idOf(data);
        catalog(entry("refetch1.ogg", data), entry("refetch2.ogg", data));
        seedAnalysis("refetch1.ogg");
        seedAnalysis("refetch2.ogg");
        setStatic(SpeakerPlayback.class, "scanCooldown", Integer.valueOf(3));

        FileFetcher.refetch("refetch1.ogg");

        assertFalse("主名作废", keysOfTrack().containsKey("refetch1.ogg"));
        assertFalse("别名一并作废", keysOfTrack().containsKey("refetch2.ogg"));
        assertEquals("refetch 立即重扫", 0, scanCooldown());
        FileFetcher.tick(true, NOW);
        assertEquals(Collections.singletonList(id), sentIds());
        assertTrue("别名共享活动状态", FileFetcher.isActive("refetch2.ogg"));
    }

    @Test
    public void catalogReplacementPrunesUnknownManualAndKeepsActiveAndKnown() throws Exception {
        byte[] a = smallData("cat-A");
        byte[] b = smallData("cat-B");
        byte[] c = smallData("cat-C");
        byte[] d = smallData("cat-D");
        TrackId idA = idOf(a);
        TrackId idB = idOf(b);
        TrackId idC = idOf(c);
        catalog(entry("cat-A.ogg", a), entry("cat-B.ogg", b), entry("cat-C.ogg", c));
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "cat-A.ogg", "cat-B.ogg", "cat-C.ogg");
        FileFetcher.tick(true, NOW);
        assertEquals(Collections.singletonList(idA), sentIds());
        assertEquals(ManualResult.QUEUED, FileFetcher.requestManual("cat-B.ogg"));
        assertEquals(ManualResult.QUEUED, FileFetcher.requestManual("cat-C.ogg"));

        catalog(entry("cat-A.ogg", a), entry("cat-B-new.ogg", b), entry("cat-D.ogg", d));
        FileFetcher.onCatalogReplaced();
        FileFetcher.tick(true, NOW);
        assertEquals("目录替换不打断活动任务", 1, sent.size());
        assertTrue(FileFetcher.isActive("cat-A.ogg"));

        completeSingle("cat-A.ogg", a);
        clearQueuesAndSent(io, main, sent);
        FileFetcher.tick(true, NOW);
        assertEquals("只保留仍在新目录里的手动项，已消失的 C 与不在快照的 D 都不取",
            Collections.singletonList(idB), sentIds());
        assertTrue(FileFetcher.isActive("cat-B-new.ogg"));
        assertFalse(sentIds().contains(idC));
    }

    @Test
    public void reloadClearStateCancelsActiveAndDropsManualQueue() throws Exception {
        byte[] a = smallData("reload-A");
        byte[] b = smallData("reload-B");
        TrackId idA = idOf(a);
        catalog(entry("reload-A.ogg", a), entry("reload-B.ogg", b));
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "reload-A.ogg", "reload-B.ogg");
        FileFetcher.tick(true, NOW);
        assertEquals(Collections.singletonList(idA), sentIds());
        assertEquals(ManualResult.QUEUED, FileFetcher.requestManual("reload-B.ogg"));

        FileFetcher.clearState();
        assertFalse("reload 取消活动任务", FileFetcher.isActive("reload-A.ogg"));
        ClientSpeakerCache.clear();
        clearQueuesAndSent(io, main, sent);
        FileFetcher.tick(true, NOW);
        assertTrue("reload 后手动等待表也清空", sent.isEmpty());
    }

    @Test
    public void sessionResetCancelsActiveAndDropsWaitQueue() throws Exception {
        byte[] a = smallData("reset-A");
        byte[] b = smallData("reset-B");
        TrackId idA = idOf(a);
        catalog(entry("reset-A.ogg", a), entry("reset-B.ogg", b));
        snapshot(1, PlaybackState.PLAYING, 0, PlayMode.SEQUENCE, 0L, 600000L, NOW,
            "reset-A.ogg", "reset-B.ogg");
        FileFetcher.tick(true, NOW);
        assertEquals(Collections.singletonList(idA), sentIds());
        assertEquals(ManualResult.QUEUED, FileFetcher.requestManual("reset-B.ogg"));

        FileFetcher.reset();
        assertFalse("断线 / 换服取消活动任务", FileFetcher.isActive("reset-A.ogg"));
        ClientSpeakerCache.clear();
        clearQueuesAndSent(io, main, sent);
        FileFetcher.tick(true, NOW);
        assertTrue("reset 后手动等待表清空且不再发请求", sent.isEmpty());
    }
}
