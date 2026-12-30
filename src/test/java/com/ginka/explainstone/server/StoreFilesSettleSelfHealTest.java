package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackId;

/**
 * {@link StoreFiles#settle} 的自愈口径：目标已存在且非空时必须校验内容是否等于 id，
 * 完好则保留并删临时文件，同长度异内容 / 截断 / 0 字节则用临时文件替换；读校验失败不删目标。
 */
public class StoreFilesSettleSelfHealTest {

    private File originalConfigDir;
    private File tempDir;

    @Before
    public void setUp() throws Exception {
        originalConfigDir = Explainstone.configDir;
        tempDir = Files.createTempDirectory("explainstone-settle-self-heal").toFile();
        Explainstone.configDir = tempDir;
    }

    @After
    public void tearDown() {
        StoreFiles.setEntityDigestForTest(null);
        Explainstone.configDir = originalConfigDir;
        delete(tempDir);
    }

    private static void delete(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    delete(child);
                }
            }
        }
        file.delete();
    }

    private static void write(File file, byte[] bytes) throws IOException {
        Files.write(file.toPath(), bytes);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static File targetOf(TrackId id) {
        return new File(StoreFiles.dir(), id.hex() + ".ogg");
    }

    @Test
    public void settleKeepsMatchingTargetAndDeletesTemp() throws Exception {
        File tmp = StoreFiles.incoming();
        byte[] payload = bytes("matching-audio");
        write(tmp, payload);
        TrackId id = Hasher.sha1Of(tmp);
        File target = targetOf(id);
        write(target, payload);
        int rosterBefore = StoreFiles.rosterVersion();

        StoreFiles.settle(id, tmp);

        assertTrue("完好目标必须保留", target.isFile());
        assertEquals("matching-audio", read(target));
        assertFalse("临时文件必须被丢掉", tmp.exists());
        assertEquals("保留现有目标不推进名册版本", rosterBefore, StoreFiles.rosterVersion());
    }

    @Test
    public void settleReplacesSameSizeMismatchedTarget() throws Exception {
        File tmp = StoreFiles.incoming();
        byte[] payload = bytes("good-audio");
        write(tmp, payload);
        TrackId id = Hasher.sha1Of(tmp);
        File target = targetOf(id);
        byte[] wrong = bytes("bad!-audio");
        assertEquals("构造同长度但内容不同的目标", payload.length, wrong.length);
        write(target, wrong);
        int rosterBefore = StoreFiles.rosterVersion();

        StoreFiles.settle(id, tmp);

        assertEquals("同长度异内容目标必须自愈为正确内容", "good-audio", read(target));
        assertFalse("临时文件已落成正式名", tmp.exists());
        assertTrue("替换目标后应推进名册版本", StoreFiles.rosterVersion() > rosterBefore);
    }

    @Test
    public void settleReplacesTruncatedTarget() throws Exception {
        File tmp = StoreFiles.incoming();
        byte[] payload = bytes("complete-audio-bytes");
        write(tmp, payload);
        TrackId id = Hasher.sha1Of(tmp);
        File target = targetOf(id);
        write(target, bytes("complete-"));

        StoreFiles.settle(id, tmp);

        assertEquals("complete-audio-bytes", read(target));
        assertFalse(tmp.exists());
    }

    @Test
    public void settleReplacesEmptyTarget() throws Exception {
        File tmp = StoreFiles.incoming();
        byte[] payload = bytes("fresh-audio");
        write(tmp, payload);
        TrackId id = Hasher.sha1Of(tmp);
        File target = targetOf(id);
        write(target, new byte[0]);

        StoreFiles.settle(id, tmp);

        assertEquals("fresh-audio", read(target));
        assertFalse(tmp.exists());
    }

    @Test
    public void settleReadFailureKeepsTargetAndPropagates() throws Exception {
        File tmp = StoreFiles.incoming();
        byte[] payload = bytes("incoming-audio");
        write(tmp, payload);
        TrackId id = Hasher.sha1Of(tmp);
        File target = targetOf(id);
        write(target, bytes("existing-bytes"));
        StoreFiles.setEntityDigestForTest(new StoreFiles.EntityDigest() {
            @Override
            public TrackId of(File file) throws IOException {
                throw new IOException("read failed");
            }
        });

        IOException caught = null;
        try {
            StoreFiles.settle(id, tmp);
        } catch (IOException e) {
            caught = e;
        }

        assertTrue("校验读盘失败必须把异常交给调用方", caught != null);
        assertEquals("读失败不得删除现有目标", "existing-bytes", read(target));
        assertTrue("临时文件由调用方清理，settle 不删", tmp.exists());
    }
}
