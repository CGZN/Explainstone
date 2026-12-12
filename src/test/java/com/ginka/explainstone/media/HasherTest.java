package com.ginka.explainstone.media;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 内容哈希的回归网（内容寻址的地基）。
 *
 * <p>哈希算错的表现极其难查：两个不同文件被判成同一首（去重吃掉一个）、或同一文件在两次扫描里
 * 得到不同 id（缓存全部失效）。所以这里钉三件事：**与标准向量一致**、**同内容同 id**、
 * **改一个字节就换 id**。
 */
public class HasherTest {

    private File dir;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("explainstone-hash").toFile();
    }

    @After
    public void tearDown() {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        dir.delete();
    }

    @Test
    public void matchesKnownSha1Vector() throws Exception {
        // "abc" 的 sha1 是标准向量，用来确认我们算的是真 SHA-1 而不是别的摘要
        File file = write("abc.ogg", "abc".getBytes(StandardCharsets.UTF_8));
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", Hasher.sha1Of(file).hex());
    }

    @Test
    public void emptyFileHasTheEmptyDigest() throws Exception {
        File file = write("empty.ogg", new byte[0]);
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", Hasher.sha1Of(file).hex());
    }

    @Test
    public void sameContentGivesSameIdRegardlessOfName() throws Exception {
        byte[] payload = new byte[200 * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31);
        }
        File a = write("a.ogg", payload);
        File b = write("b.ogg", payload);
        assertEquals("同内容必须同 id（否则去重与缓存全失效）",
            Hasher.sha1Of(a).hex(), Hasher.sha1Of(b).hex());
    }

    @Test
    public void oneChangedByteChangesTheId() throws Exception {
        byte[] payload = new byte[1024];
        File a = write("a.ogg", payload);
        payload[512] = 1;
        File b = write("b.ogg", payload);
        assertTrue("改一个字节必须换 id", !Hasher.sha1Of(a).equals(Hasher.sha1Of(b)));
    }

    @Test
    public void handlesFileLargerThanTheReadBuffer() throws Exception {
        // 跨多个 64KB 块，确认分块累计没漏/没重
        byte[] payload = new byte[64 * 1024 + 1234];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i % 251);
        }
        File file = write("big.ogg", payload);
        String large = Hasher.sha1Of(file).hex();
        // 与"一次性算"对照（用 MessageDigest 直接算整段）
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-1");
        StringBuilder expected = new StringBuilder();
        for (byte b : digest.digest(payload)) {
            expected.append(Character.forDigit((b >> 4) & 0xF, 16));
            expected.append(Character.forDigit(b & 0xF, 16));
        }
        assertEquals(expected.toString(), large);
    }

    /**
     * 单遍"边算边拷"：id 与 {@link Hasher#sha1Of} 必须一致，且副本字节完全一样。
     *
     * <p>为什么会写错：这条把两个循环合并成一个，最容易出的是"边读边写时少写最后一块"
     * （副本截断）或"update 与 write 用了不同的长度"（id 对、副本对不上，或反之）。
     * 这两种在服务端都表现为"列表里有、点开没声音"，靠看日志查不出来。
     */
    @Test
    public void copyWhileHashingProducesSameIdAndSameBytes() throws Exception {
        byte[] payload = new byte[300 * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        File source = write("song.ogg", payload);
        File copy = new File(dir, "copy.ogg");

        TrackId id = Hasher.sha1OfWhileCopying(source, copy);

        assertEquals(Hasher.sha1Of(source), id);
        assertEquals(payload.length, copy.length());
        byte[] bytes = Files.readAllBytes(copy.toPath());
        assertEquals(payload.length, bytes.length);
        for (int i = 0; i < payload.length; i++) {
            if (payload[i] != bytes[i]) {
                throw new AssertionError("副本第 " + i + " 字节不同");
            }
        }
    }

    /** 源读不了时：不留下半截副本（否则下一次清扫会把它当"孤儿真身"）。 */
    @Test
    public void failedCopyLeavesNothingBehind() throws Exception {
        File missing = new File(dir, "not-there.ogg");
        File copy = new File(dir, "half.ogg");
        try {
            Hasher.sha1OfWhileCopying(missing, copy);
            throw new AssertionError("源文件不存在，应该抛 IOException");
        } catch (IOException expected) {
            // 预期
        }
        assertTrue("失败的临时副本必须删掉", !copy.exists());
    }

    private File write(String name, byte[] bytes) throws IOException {
        File file = new File(dir, name);
        RandomAccessFile out = new RandomAccessFile(file, "rw");
        try {
            out.setLength(0L);
            out.write(bytes);
        } finally {
            out.close();
        }
        return file;
    }
}
