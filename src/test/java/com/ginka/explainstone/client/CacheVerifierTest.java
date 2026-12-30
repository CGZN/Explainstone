package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;

/**
 * {@link CacheVerifier} 的缓存校验收尾（决策 AQ）：
 * <ul>
 *   <li>缓存文件内容与 id 对得上：保留文件并记住已验证，不再重复算；</li>
 *   <li>内容对不上：删掉坏文件并触发重新取回（无连接时重取入口安全返回）。</li>
 * </ul>
 *
 * <p>后台哈希与主线程回填走 {@link ClientThreads} 的可注入 seam，手动逐步推进；目录与
 * 目录映射在用例结束后还原。
 */
public class CacheVerifierTest {

    private File cacheDir;
    private File oldCacheDir;
    private final List<Runnable> verifyTasks = new ArrayList<Runnable>();
    private final List<Runnable> mainTasks = new ArrayList<Runnable>();
    private String track;

    private static TrackId idOf(byte[] data) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(data);
        return Hasher.finish(digest);
    }

    private static void setCatalog(String name, TrackEntry entry) throws Exception {
        Field stateField = ClientCatalog.class.getDeclaredField("STATE");
        stateField.setAccessible(true);
        Object state = stateField.get(null);
        Field byName = state.getClass().getDeclaredField("byName");
        byName.setAccessible(true);
        Map<String, TrackEntry> map = new HashMap<String, TrackEntry>();
        map.put(name, entry);
        byName.set(state, map);
        Field entries = state.getClass().getDeclaredField("entries");
        entries.setAccessible(true);
        entries.set(state, Collections.singletonList(entry));
    }

    @Before
    public void setUp() throws Exception {
        cacheDir = Files.createTempDirectory("explainstone-cache-verify").toFile();
        oldCacheDir = TrackLibrary.cacheDir();
        TrackLibrary.setCacheDir(cacheDir);
        CacheVerifier.reset();
        ClientThreads.clearForTest();
        ClientThreads.setSchedulerForTest(new ClientThreads.Scheduler() {
            @Override
            public void execute(ExecutorService fallback, Runnable task) {
                verifyTasks.add(task);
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
        ClientThreads.clearForTest();
        CacheVerifier.reset();
        TrackLibrary.setCacheDir(oldCacheDir);
        ClientCatalog.tick(null);
        deleteDir(cacheDir);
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

    @Test
    public void matchingCachedFileIsKeptAndNotReverified() throws Exception {
        track = "good.ogg";
        byte[] good = new byte[256];
        for (int i = 0; i < good.length; i++) {
            good[i] = (byte) (i * 3 + 1);
        }
        TrackId expected = idOf(good);
        File cached = new File(cacheDir, expected.hex() + ".ogg");
        Files.write(cached.toPath(), good);
        TrackEntry entry = new TrackEntry(expected, track, good.length, 0L, Codec.VORBIS);
        setCatalog(track, entry);

        CacheVerifier.suspect(track, cached);
        assertEquals("首次怀疑应排一个后台哈希任务", 1, verifyTasks.size());
        verifyTasks.remove(0).run();
        assertEquals("哈希完成应回主线程一条结论", 1, mainTasks.size());
        mainTasks.remove(0).run();

        assertTrue("内容对得上应保留缓存文件", cached.isFile());
        CacheVerifier.suspect(track, cached);
        assertEquals("已验证过的文件不再重复算整文件 sha1", 0, verifyTasks.size());
        assertEquals(0, mainTasks.size());
    }

    @Test
    public void mismatchingCachedFileIsDeleted() throws Exception {
        track = "bad.ogg";
        byte[] expectedContent = new byte[128];
        byte[] corrupted = new byte[128];
        for (int i = 0; i < corrupted.length; i++) {
            corrupted[i] = (byte) (i * 9 + 5);
        }
        TrackId expected = idOf(expectedContent);
        File cached = new File(cacheDir, expected.hex() + ".ogg");
        Files.write(cached.toPath(), corrupted);
        TrackEntry entry = new TrackEntry(expected, track, corrupted.length, 0L, Codec.VORBIS);
        setCatalog(track, entry);

        CacheVerifier.suspect(track, cached);
        assertEquals(1, verifyTasks.size());
        verifyTasks.remove(0).run();
        assertEquals(1, mainTasks.size());
        mainTasks.remove(0).run();

        assertFalse("内容不符的缓存文件应被删除以触发重下", cached.exists());
        assertTrue("目录里不应留下坏文件", cacheDir.list().length == 0);
    }

    @Test
    public void staleFinishAcrossResetDoesNotDeleteCachedFile() throws Exception {
        track = "stale-bad.ogg";
        byte[] expectedContent = new byte[128];
        byte[] corrupted = new byte[128];
        for (int i = 0; i < corrupted.length; i++) {
            corrupted[i] = (byte) (i * 5 + 3);
        }
        TrackId expected = idOf(expectedContent);
        File cached = new File(cacheDir, expected.hex() + ".ogg");
        Files.write(cached.toPath(), corrupted);
        TrackEntry entry = new TrackEntry(expected, track, corrupted.length, 0L, Codec.VORBIS);
        setCatalog(track, entry);

        CacheVerifier.suspect(track, cached);
        assertEquals(1, verifyTasks.size());
        verifyTasks.remove(0).run();
        assertEquals(1, mainTasks.size());

        // 换会话 / 重置：旧会话算完的结果迟到，不能删新会话同路径下的缓存文件
        CacheVerifier.reset();
        mainTasks.remove(0).run();
        assertTrue("旧代次的校验结果不能删缓存文件", cached.isFile());
        assertTrue("也不应触发重下等副作用", cacheDir.list().length == 1);
    }

    @Test
    public void resetClearsRunningSoSameTrackCanBeCheckedAgain() throws Exception {
        track = "retry.ogg";
        byte[] good = new byte[64];
        TrackId expected = idOf(good);
        File cached = new File(cacheDir, expected.hex() + ".ogg");
        Files.write(cached.toPath(), good);
        TrackEntry entry = new TrackEntry(expected, track, good.length, 0L, Codec.VORBIS);
        setCatalog(track, entry);

        CacheVerifier.suspect(track, cached);
        assertEquals("首次怀疑排一个后台校验", 1, verifyTasks.size());
        // 不跑后台任务（模拟在途被取消 / 换会话）就 reset：RUNNING 必须清掉，不能永久挡住
        CacheVerifier.reset();
        CacheVerifier.suspect(track, cached);
        assertEquals("reset 清掉 RUNNING 后同一首应能重新排校验", 2, verifyTasks.size());
    }
}
