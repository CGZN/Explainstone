package com.ginka.explainstone.client;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

import org.junit.After;
import org.junit.Test;

import com.ginka.explainstone.download.DownloadJob;
import com.ginka.explainstone.logic.TransferLimits;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ChunkPlan;
import com.ginka.explainstone.net.PacketFileChunk;

/**
 * {@link FileFetcher} 的取回时序：
 * <ul>
 *   <li>后台收尾中（{@code finalizing}）的任务在正常 tick 与重连时都不再被超时 / 重发 / 重试；</li>
 *   <li>写盘任务按到达顺序偏移写入，收齐后校验摘要并改名为目标文件；</li>
 *   <li>摘要不符或写任务乱序时失败并删掉临时文件；</li>
 *   <li>后台收尾的 {@code released} 检查与改名之间被作废时，改名出来的成品不能留在缓存里。</li>
 * </ul>
 */
public class FileFetcherTest {

    @After
    public void tearDown() {
        ClientThreads.clearForTest();
    }

    private static TrackId idOf(byte[] data) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(data);
        return Hasher.finish(digest);
    }

    private static FileFetcher.Job job(String track) {
        return new FileFetcher.Job(track, idOf(("id:" + track).getBytes()));
    }

    @Test
    public void finalizingJobIsSkippedInNormalAndResumedTicks() {
        FileFetcher.Job finalizing = job("finalizing.ogg");
        finalizing.finalizing = true;
        finalizing.lastChunkTick = 0L; // 早已超过超时阈值
        finalizing.waiting = true;
        finalizing.retryAt = 0L; // 冷却也早到点
        Collection<FileFetcher.Job> jobs = Arrays.asList(finalizing);

        FileFetcher.TickPlan normal = FileFetcher.planTick(jobs, 1000L, false);
        assertTrue("收尾中的任务不判超时", normal.stall.isEmpty());
        assertTrue("收尾中的任务不发重试", normal.retry.isEmpty());
        assertTrue(normal.resend.isEmpty());

        FileFetcher.TickPlan resumed = FileFetcher.planTick(jobs, 1000L, true);
        assertTrue("收尾中的任务重连后也不重发", resumed.resend.isEmpty());
    }

    @Test
    public void planTickDistinguishesStallRetryWaitingAndResend() {
        FileFetcher.Job stale = job("stale.ogg");
        stale.lastChunkTick = 0L;

        FileFetcher.Job retryDue = job("retry-due.ogg");
        retryDue.waiting = true;
        retryDue.retryAt = 900L;

        FileFetcher.Job retryLater = job("retry-later.ogg");
        retryLater.waiting = true;
        retryLater.retryAt = 1200L;

        FileFetcher.Job healthy = job("healthy.ogg");
        healthy.lastChunkTick = 950L;

        Collection<FileFetcher.Job> jobs = new ArrayList<FileFetcher.Job>();
        jobs.add(stale);
        jobs.add(retryDue);
        jobs.add(retryLater);
        jobs.add(healthy);

        FileFetcher.TickPlan plan = FileFetcher.planTick(jobs, 1000L, false);
        assertTrue("超过时限的任务判 stall", plan.stall.contains(stale));
        assertFalse("没超时的任务不判 stall", plan.stall.contains(healthy));
        assertTrue("冷却到点的等待任务进 retry", plan.retry.contains(retryDue));
        assertFalse("冷却未到点的等待任务不重试", plan.retry.contains(retryLater));
        assertTrue("等待中的任务不按超时判 stall", !plan.stall.contains(retryDue) && !plan.stall.contains(retryLater));
        assertTrue(plan.resend.isEmpty());

        FileFetcher.TickPlan resumed = FileFetcher.planTick(jobs, 1000L, true);
        assertTrue("重连后所有未收尾任务都重发", resumed.resend.containsAll(jobs));
        assertTrue(resumed.stall.isEmpty() && resumed.retry.isEmpty());
    }

    @Test
    public void releasedDuringRenameDeletesTheFinishedFile() throws Exception {
        File dir = File.createTempFile("explainstone-fetch", "");
        assertTrue(dir.delete());
        assertTrue(dir.mkdirs());
        try {
            final byte[] data = new byte[64];
            for (int i = 0; i < data.length; i++) {
                data[i] = (byte) (i * 7 + 3);
            }
            final File target = new File(dir, "song.ogg");
            final File partFile = new File(dir, "song.ogg.part");
            final FileFetcher.Job job = new FileFetcher.Job("song.ogg", idOf(data));
            job.target = target;
            job.part = new File(partFile.getAbsolutePath()) {
                @Override
                public boolean renameTo(File dest) {
                    boolean renamed = super.renameTo(dest);
                    // 恰好在改名成功这一瞬间任务被作废（reset / 换曲 / reload）
                    job.released = true;
                    return renamed;
                }
            };

            invokeWriteChunk(job, data, 0, true);

            assertTrue("任务应已在改名时被置为作废", job.released);
            assertFalse("改名后又发现已作废：成品不能留在缓存里", target.exists());
            assertFalse(partFile.exists());
            assertNull("收尾时应已关闭句柄", job.ioOut);
        } finally {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    f.delete();
                }
            }
            dir.delete();
        }
    }

    @Test
    public void releasedBeforeWriteCreatesNoFiles() throws Exception {
        File dir = File.createTempFile("explainstone-fetch", "");
        assertTrue(dir.delete());
        assertTrue(dir.mkdirs());
        try {
            byte[] data = new byte[32];
            File target = new File(dir, "late.ogg");
            File partFile = new File(dir, "late.ogg.part");
            FileFetcher.Job job = new FileFetcher.Job("late.ogg", idOf(data));
            job.target = target;
            job.part = partFile;
            job.released = true;

            invokeWriteChunk(job, data, 0, true);

            assertFalse("作废任务不写临时文件", partFile.exists());
            assertFalse(target.exists());
        } finally {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    f.delete();
                }
            }
            dir.delete();
        }
    }

    private static void invokeWriteChunk(FileFetcher.Job job, byte[] data, int index, boolean last)
        throws Exception {
        Method method = FileFetcher.class.getDeclaredMethod("writeChunk", FileFetcher.Job.class,
            byte[].class, int.class, boolean.class);
        method.setAccessible(true);
        method.invoke(null, job, data, Integer.valueOf(index), Boolean.valueOf(last));
    }

    private static void enqueueWrite(FileFetcher.Job job, byte[] data, int index, boolean last)
        throws Exception {
        Method method = FileFetcher.class.getDeclaredMethod("enqueueWrite", FileFetcher.Job.class,
            byte[].class, int.class, boolean.class);
        method.setAccessible(true);
        method.invoke(null, job, data, Integer.valueOf(index), Boolean.valueOf(last));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, FileFetcher.Job> jobsMap() throws Exception {
        Field f = FileFetcher.class.getDeclaredField("JOBS");
        f.setAccessible(true);
        return (Map<String, FileFetcher.Job>) f.get(null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> staticMap(String name) throws Exception {
        Field f = FileFetcher.class.getDeclaredField(name);
        f.setAccessible(true);
        return (Map<String, Object>) f.get(null);
    }

    private static void forgetTrack(String track) throws Exception {
        jobsMap().remove(track);
        staticMap("FAILURES").remove(track);
        staticMap("RETRY_AT").remove(track);
        staticMap("ABSENT_UNTIL").remove(track);
    }

    private static File newTempDir() throws Exception {
        File dir = File.createTempFile("explainstone-fetch", "");
        assertTrue(dir.delete());
        assertTrue(dir.mkdirs());
        return dir;
    }

    private static void deleteDir(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                f.delete();
            }
        }
        dir.delete();
    }

    /**
     * G9-I1：恶意服务端在首片声明 0 / 超过 32 MiB / Long.MAX_VALUE 的总长，必须在构造
     * DownloadJob 前拒掉，不得创建任务、.part 或目标文件。
     */
    @Test
    public void illegalTotalFailsBeforeCreatingFiles() throws Exception {
        File dir = newTempDir();
        long[] badTotals = {0L, TransferLimits.MAX_TRACK_BYTES + 1L, Long.MAX_VALUE};
        try {
            for (long badTotal : badTotals) {
                String track = "bad-total-" + badTotal + ".ogg";
                byte[] data = new byte[ChunkPlan.CHUNK_BYTES];
                TrackId id = idOf(data);
                FileFetcher.Job job = new FileFetcher.Job(track, id);
                job.target = new File(dir, "bad-" + badTotal + ".ogg");
                job.part = new File(dir, "bad-" + badTotal + ".ogg.part");
                job.requestedIndex = 0;
                jobsMap().put(track, job);

                FileFetcher.onChunk(new PacketFileChunk(id, badTotal, 0, data));

                assertFalse("非法总长 " + badTotal + " 必须移除任务", jobsMap().containsKey(track));
                assertFalse("非法总长 " + badTotal + " 不得创建临时文件", job.part.exists());
                assertFalse("非法总长 " + badTotal + " 不得落地目标", job.target.exists());
                assertTrue("非法总长 " + badTotal + " 应记一次失败",
                    staticMap("FAILURES").containsKey(track));
                forgetTrack(track);
            }
            assertEquals("目录里不应留下任何文件", 0, dir.listFiles().length);
        } finally {
            ClientThreads.clearForTest();
            deleteDir(dir);
        }
    }

    /** 伪服务端未等客户端请求就主动推送分片：没有在途请求（requestedIndex = -1）必须拒收。 */
    @Test
    public void unsolicitedChunkWithoutRequestIsRejected() throws Exception {
        File dir = newTempDir();
        String track = "pushed.ogg";
        byte[] data = new byte[64];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i + 1);
        }
        TrackId id = idOf(data);
        FileFetcher.Job job = new FileFetcher.Job(track, id);
        job.target = new File(dir, "pushed.ogg");
        job.part = new File(dir, "pushed.ogg.part");
        try {
            jobsMap().put(track, job);
            FileFetcher.onChunk(new PacketFileChunk(id, data.length, 0, data));
            assertFalse("未请求的分片必须移除任务", jobsMap().containsKey(track));
            assertFalse("未请求的分片不得写 .part", job.part.exists());
            assertFalse(job.target.exists());
            assertTrue("未请求的分片应记一次失败", staticMap("FAILURES").containsKey(track));
        } finally {
            forgetTrack(track);
            ClientThreads.clearForTest();
            deleteDir(dir);
        }
    }

    /** 已开始下载后伪造换了 totalBytes：与首片锁定的总长不一致必须拒收，不能按旧总长写盘。 */
    @Test
    public void changedTotalAfterStartIsRejected() throws Exception {
        File dir = newTempDir();
        String track = "changed-total.ogg";
        byte[] data = new byte[64];
        TrackId id = idOf(data);
        FileFetcher.Job job = new FileFetcher.Job(track, id);
        job.target = new File(dir, "changed.ogg");
        job.part = new File(dir, "changed.ogg.part");
        job.download = new DownloadJob(track, 64L, ChunkPlan.CHUNK_BYTES);
        job.download.begin();
        job.requestedIndex = 0;
        try {
            jobsMap().put(track, job);
            FileFetcher.onChunk(new PacketFileChunk(id, 128L, 0, data));
            assertFalse("换来路不明的 totalBytes 必须移除任务", jobsMap().containsKey(track));
            assertFalse("不得写 .part", job.part.exists());
            assertFalse(job.target.exists());
        } finally {
            forgetTrack(track);
            ClientThreads.clearForTest();
            deleteDir(dir);
        }
    }

    /** 分片索引 / 长度与最近一次请求或预期不符：在写盘前拒收。 */
    @Test
    public void wrongIndexOrLengthIsRejectedBeforeWrite() throws Exception {
        File dir = newTempDir();
        try {
            String track = "wrong-index.ogg";
            byte[] data = new byte[64];
            TrackId id = idOf(data);
            FileFetcher.Job wrongIndex = new FileFetcher.Job(track, id);
            wrongIndex.target = new File(dir, "wrong-index.ogg");
            wrongIndex.part = new File(dir, "wrong-index.ogg.part");
            wrongIndex.download = new DownloadJob(track, 64L, ChunkPlan.CHUNK_BYTES);
            wrongIndex.download.begin();
            wrongIndex.requestedIndex = 0;
            jobsMap().put(track, wrongIndex);

            FileFetcher.onChunk(new PacketFileChunk(id, 64L, 1, data));
            assertFalse("索引与最近请求不符必须移除任务", jobsMap().containsKey(track));
            assertFalse(wrongIndex.part.exists());
            forgetTrack(track);

            String track2 = "wrong-length.ogg";
            FileFetcher.Job wrongLength = new FileFetcher.Job(track2, id);
            wrongLength.target = new File(dir, "wrong-length.ogg");
            wrongLength.part = new File(dir, "wrong-length.ogg.part");
            wrongLength.download = new DownloadJob(track2, 64L, ChunkPlan.CHUNK_BYTES);
            wrongLength.download.begin();
            wrongLength.requestedIndex = 0;
            jobsMap().put(track2, wrongLength);

            byte[] tooLong = new byte[65];
            FileFetcher.onChunk(new PacketFileChunk(id, 64L, 0, tooLong));
            assertFalse("单片长度不符必须移除任务", jobsMap().containsKey(track2));
            assertFalse(wrongLength.part.exists());
            forgetTrack(track2);
            assertEquals(0, dir.listFiles().length);
        } finally {
            ClientThreads.clearForTest();
            deleteDir(dir);
        }
    }

    @Test
    public void queuedWritesFinishInOrderAndRenameTarget() throws Exception {
        File dir = newTempDir();
        final List<Runnable> io = new ArrayList<Runnable>();
        final List<Runnable> main = new ArrayList<Runnable>();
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
        String track = "queued-success.ogg";
        byte[] first = new byte[ChunkPlan.CHUNK_BYTES];
        for (int i = 0; i < first.length; i++) {
            first[i] = (byte) (i * 5 + 1);
        }
        byte[] second = new byte[256];
        for (int i = 0; i < second.length; i++) {
            second[i] = (byte) (i * 11 + 7);
        }
        byte[] whole = new byte[first.length + second.length];
        System.arraycopy(first, 0, whole, 0, first.length);
        System.arraycopy(second, 0, whole, first.length, second.length);
        File target = new File(dir, "song.ogg");
        File part = new File(dir, "song.ogg.part");
        FileFetcher.Job job = new FileFetcher.Job(track, idOf(whole));
        job.target = target;
        job.part = part;
        try {
            jobsMap().put(track, job);

            enqueueWrite(job, first, 0, false);
            enqueueWrite(job, second, 1, true);
            assertEquals("两块写盘任务按到达顺序排队", 2, io.size());

            io.get(0).run();
            assertTrue("写第一块后临时文件已创建", part.exists());
            assertTrue("此时不应向主线程回结论", main.isEmpty());
            io.get(1).run();
            io.clear();

            assertEquals("收尾完成后只回主线程一条结论", 1, main.size());
            assertTrue("最后一块收尾后成品已改名落地", target.exists());
            assertFalse("临时文件应已随改名消失", part.exists());
            assertNull("收尾应关闭写句柄", job.ioOut);
            assertArrayEquals("成品内容应与两块顺序拼接一致", whole, Files.readAllBytes(target.toPath()));
            assertEquals("改名成功时任务仍在 JOBS 中等待主线程登记", job, jobsMap().get(track));

            main.remove(0).run();
            assertFalse("主线程收尾后应把任务从 JOBS 移除", jobsMap().containsKey(track));
            assertArrayEquals(whole, Files.readAllBytes(target.toPath()));
        } finally {
            if (job.ioOut != null) {
                try {
                    job.ioOut.close();
                } catch (Exception ignored) {
                    // 清理
                }
            }
            forgetTrack(track);
            ClientThreads.clearForTest();
            deleteDir(dir);
        }
    }

    @Test
    public void checksumMismatchFailsAndCleansPartFile() throws Exception {
        File dir = newTempDir();
        final List<Runnable> io = new ArrayList<Runnable>();
        final List<Runnable> main = new ArrayList<Runnable>();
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
        String track = "checksum-fail.ogg";
        byte[] expected = new byte[128];
        byte[] received = new byte[128];
        for (int i = 0; i < received.length; i++) {
            received[i] = (byte) (i * 3 + 9);
        }
        File target = new File(dir, "bad.ogg");
        File part = new File(dir, "bad.ogg.part");
        FileFetcher.Job job = new FileFetcher.Job(track, idOf(expected));
        job.target = target;
        job.part = part;
        try {
            jobsMap().put(track, job);

            enqueueWrite(job, received, 0, true);
            assertEquals(1, io.size());
            io.remove(0).run();

            assertEquals("校验失败应交主线程一条失败结论", 1, main.size());
            assertFalse("校验失败不得把错内容改名成成品", target.exists());
            assertNull("收尾应已关闭写句柄", job.ioOut);

            main.remove(0).run();
            assertFalse("主线程失败出口应把任务从 JOBS 移除", jobsMap().containsKey(track));
            assertTrue("失败出口应作废任务现场", job.released);
            assertEquals("失败出口应排一个后台清理任务", 1, io.size());
            io.remove(0).run();

            assertFalse("清理任务应删掉临时文件", part.exists());
            assertFalse(target.exists());
            assertEquals("失败应记一次失败计数", Integer.valueOf(1),
                staticMap("FAILURES").get(track));
        } finally {
            if (job.ioOut != null) {
                try {
                    job.ioOut.close();
                } catch (Exception ignored) {
                    // 清理
                }
            }
            forgetTrack(track);
            ClientThreads.clearForTest();
            deleteDir(dir);
        }
    }

    @Test
    public void runningWriteTasksOutOfOrderFailsChecksum() throws Exception {
        File dir = newTempDir();
        final List<Runnable> io = new ArrayList<Runnable>();
        final List<Runnable> main = new ArrayList<Runnable>();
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
        String track = "order-fail.ogg";
        byte[] first = new byte[ChunkPlan.CHUNK_BYTES];
        byte[] second = new byte[64];
        for (int i = 0; i < second.length; i++) {
            second[i] = (byte) (i + 2);
        }
        byte[] whole = new byte[first.length + second.length];
        System.arraycopy(first, 0, whole, 0, first.length);
        System.arraycopy(second, 0, whole, first.length, second.length);
        File target = new File(dir, "order.ogg");
        File part = new File(dir, "order.ogg.part");
        FileFetcher.Job job = new FileFetcher.Job(track, idOf(whole));
        job.target = target;
        job.part = part;
        try {
            jobsMap().put(track, job);

            enqueueWrite(job, first, 0, false);
            enqueueWrite(job, second, 1, true);
            assertEquals(2, io.size());

            // 故意先跑最后一块：摘要只覆盖后半段，校验应失败
            Runnable lastTask = io.get(1);
            lastTask.run();
            assertEquals("乱序写盘导致摘要不符，应回失败结论", 1, main.size());
            main.remove(0).run();
            assertTrue("失败后任务作废", job.released);
            assertFalse(jobsMap().containsKey(track));

            // 剩余任务与清理任务依次跑完：被作废的写任务跳过，清理删掉临时文件
            for (Runnable task : io) {
                task.run();
            }
            io.clear();
            assertFalse(target.exists());
            assertFalse(part.exists());
        } finally {
            if (job.ioOut != null) {
                try {
                    job.ioOut.close();
                } catch (Exception ignored) {
                    // 清理
                }
            }
            forgetTrack(track);
            ClientThreads.clearForTest();
            deleteDir(dir);
        }
    }
}
