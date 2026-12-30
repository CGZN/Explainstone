package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.audio.TrackAnalysis;

import net.minecraft.util.math.BlockPos;

/**
 * G9-C4：曲目分析缓存必须按"曲名 + 文件指纹"命中，不能只按曲名——
 * 换服后的同名曲目、同路径被替换（刚下载完 / 手工换文件）都要重新分析；
 * invalidate / clear 还要清掉在播组钉着的旧摘要。
 */
public class TrackAnalysisCacheFingerprintTest {

    private final List<Runnable> mainTasks = new ArrayList<Runnable>();
    private final List<Runnable> workerTasks = new ArrayList<Runnable>();
    private FakeBackend backend;
    private File dirA;
    private File dirB;

    @Before
    public void setUp() throws Exception {
        ClientThreads.clearForTest();
        ClientThreads.setMainPosterForTest(new ClientThreads.MainPoster() {
            @Override
            public boolean post(Runnable task) {
                mainTasks.add(task);
                return true;
            }
        });
        backend = new FakeBackend();
        // 后台解码执行器也换成手动队列：整条"后台解码 → 主线程落表"链由测试同步推完
        TrackAnalysisCache.installWithWorkerForTest(backend, new Executor() {
            @Override
            public void execute(Runnable command) {
                workerTasks.add(command);
            }
        });
        dirA = Files.createTempDirectory("explainstone-analysis-a").toFile();
        dirB = Files.createTempDirectory("explainstone-analysis-b").toFile();
    }

    @After
    public void tearDown() throws Exception {
        TrackAnalysisCache.clear();
        ClientThreads.clearForTest();
        deleteTree(dirA);
        deleteTree(dirB);
    }

    private static void deleteTree(File dir) {
        if (dir == null) {
            return;
        }
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                deleteTree(file);
            }
        }
        dir.delete();
    }

    private static File write(File dir, String name, int bytes) throws IOException {
        File file = new File(dir, name);
        Files.write(file.toPath(), new byte[bytes]);
        return file;
    }

    private void drainMain() {
        while (!mainTasks.isEmpty()) {
            mainTasks.remove(0).run();
        }
    }

    private TrackAnalysis await(String track, File file) throws Exception {
        TrackAnalysisCache.request(track, file);
        // 手动推进：先跑后台解码任务（结果投回主线程队列），再跑主线程任务（落表）
        while (!workerTasks.isEmpty()) {
            workerTasks.remove(0).run();
        }
        drainMain();
        TrackAnalysis analysis = TrackAnalysisCache.get(track, file);
        if (analysis == null) {
            throw new AssertionError("分析应已同步完成: " + file.getAbsolutePath());
        }
        return analysis;
    }

    @Test
    public void sameTrackNameInAnotherDirectoryIsIsolated() throws Exception {
        File a = write(dirA, "song.ogg", 400);
        File b = write(dirB, "song.ogg", 900);

        assertEquals("同路径不同长度应按各自文件算出时长", 400L,
            await("song.ogg", a).durationMs);
        assertNull("同名但换了一个目录（换服同名）：不能用上一份文件的摘要",
            TrackAnalysisCache.get("song.ogg", b));

        TrackAnalysis bAnalysis = await("song.ogg", b);
        assertEquals(900L, bAnalysis.durationMs);
        assertEquals("第一份文件的摘要仍按它自己的键保留", 400L,
            TrackAnalysisCache.get("song.ogg", a).durationMs);
    }

    @Test
    public void replacedFileAtSamePathGetsNewKeyEvenIfSizeUnchanged() throws Exception {
        File a = write(dirA, "replace.ogg", 400);
        await("replace.ogg", a);
        int callsAfterFirst = backend.openCalls.get();
        assertTrue(callsAfterFirst >= 1);

        // 同长度、只改修改时间：指纹也必须变化，旧摘要不能命中
        assertTrue(a.setLastModified(a.lastModified() + 10000L));
        assertNull("路径相同但文件指纹变了：旧摘要不能命中新文件",
            TrackAnalysisCache.get("replace.ogg", a));

        await("replace.ogg", a);
        assertTrue("新指纹应触发一次新的分析", backend.openCalls.get() > callsAfterFirst);
    }

    @SuppressWarnings("unchecked")
    private static Map<BlockPos, SourceGroup> groups() throws Exception {
        Field stateField = SpeakerPlayback.class.getDeclaredField("STATE");
        stateField.setAccessible(true);
        Object state = stateField.get(null);
        Field field = state.getClass().getDeclaredField("GROUPS");
        field.setAccessible(true);
        return (Map<BlockPos, SourceGroup>) field.get(state);
    }

    @Test
    public void invalidateClearsGroupSummaryAndAllowsRefetch() throws Exception {
        File a = write(dirA, "group.ogg", 300);
        TrackAnalysis old = await("group.ogg", a);
        BlockPos pos = new BlockPos(5, 64, 6);
        SourceGroup group = new SourceGroup(pos, "group.ogg");
        group.analysis = old;
        group.analysisKey = TrackAnalysisCache.keyFor("group.ogg", a);
        groups().put(pos, group);
        int callsBefore = backend.openCalls.get();
        try {
            TrackAnalysisCache.invalidate("group.ogg");

            assertNull("只在分析表里删掉不够：在播组钉着的旧摘要也要清掉",
                group.analysis);
            assertNull(group.analysisKey);
            assertNull(TrackAnalysisCache.get("group.ogg", a));

            TrackAnalysis fresh = await("group.ogg", a);
            assertNotNull(fresh);
            assertTrue("失效后应能重新分析", backend.openCalls.get() > callsBefore);
        } finally {
            groups().remove(pos);
        }
    }

    @Test
    public void clearDropsGroupSummaryAndCache() throws Exception {
        File a = write(dirA, "clear.ogg", 200);
        TrackAnalysis old = await("clear.ogg", a);
        BlockPos pos = new BlockPos(7, 64, 8);
        SourceGroup group = new SourceGroup(pos, "clear.ogg");
        group.analysis = old;
        group.analysisKey = TrackAnalysisCache.keyFor("clear.ogg", a);
        groups().put(pos, group);
        try {
            TrackAnalysisCache.clear();
            assertNull(group.analysis);
            assertNull(group.analysisKey);
            assertNull(TrackAnalysisCache.get("clear.ogg", a));
        } finally {
            groups().remove(pos);
        }
    }

    private static final class FakeBackend implements AudioBackend {
        final AtomicInteger openCalls = new AtomicInteger();

        @Override
        public PcmSource openPcm(final File file) throws IOException {
            openCalls.incrementAndGet();
            // 文件长度 = 帧数（channels=1, sampleRate=1000）→ 时长(ms) = 文件字节数
            final int totalBytes = (int) file.length() * 2;
            return new PcmSource() {
                private int remaining = totalBytes;

                @Override
                public int channels() {
                    return 1;
                }

                @Override
                public int sampleRate() {
                    return 1000;
                }

                @Override
                public int read(byte[] out) {
                    if (remaining <= 0) {
                        return -1;
                    }
                    int n = Math.min(out.length, remaining);
                    n -= n % 2;
                    remaining -= n;
                    for (int i = 0; i + 1 < n; i += 2) {
                        out[i] = 0;
                        out[i + 1] = 0x40;
                    }
                    return n;
                }

                @Override
                public void close() {
                }
            };
        }

        @Override
        public AudioTrack openTrack(File file, long startMs) throws IOException {
            throw new IOException("unused");
        }
    }
}
