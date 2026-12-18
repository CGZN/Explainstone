package com.ginka.explainstone.media;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 音频文件目录扫描的回归网（热更新的出口判据有一半落在这里）。
 *
 * <p>要守住的三件事：
 * <ul>
 *   <li><b>指纹只在目录真的变了才变</b>——多算会让版本号乱跳、客户端反复重拉列表；</li>
 *   <li><b>同名覆盖必须被认出来</b>——这是"管理员拿修好的文件替换旧文件"最常见的用法，
 *       漏了就会播放旧内容（或旧时长）而不自知；</li>
 *   <li><b>不该收的文件一个都不能收</b>——非 `.ogg`、空文件、非法名字（含 `..` / 分隔符）。</li>
 * </ul>
 *
 * <p>用真实临时目录测：这里要验的正是 `java.io` 的行为（listFiles 顺序、mtime 精度），
 * 把 `File` 抽象成接口再 mock 只会测到 mock。
 */
public class CatalogScanTest {

    private static final long MAX_BYTES = 32L * 1024L * 1024L;

    private File dir;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("explainstone-catalog").toFile();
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
    public void emptyDirectoryIsStable() {
        CatalogScan.Snapshot first = CatalogScan.scan(dir, MAX_BYTES);
        CatalogScan.Snapshot second = CatalogScan.scan(dir, MAX_BYTES);
        assertEquals(0, first.size());
        assertTrue(first.isEmpty());
        // 空目录也要有稳定的指纹：否则每次重扫都会被当成"变了"
        assertEquals(first.fingerprint, second.fingerprint);
    }

    @Test
    public void missingDirectoryIsTreatedAsEmpty() {
        File missing = new File(dir, "not-there");
        CatalogScan.Snapshot snapshot = CatalogScan.scan(missing, MAX_BYTES);
        assertTrue(snapshot.isEmpty());
        assertEquals(CatalogScan.scan(dir, MAX_BYTES).fingerprint, snapshot.fingerprint);
    }

    @Test
    public void addingAFileChangesFingerprint() throws Exception {
        long before = CatalogScan.scan(dir, MAX_BYTES).fingerprint;
        writeFile(new File(dir, "a.ogg"), 100);
        CatalogScan.Snapshot after = CatalogScan.scan(dir, MAX_BYTES);
        assertEquals(1, after.size());
        assertEquals("a.ogg", after.entries().get(0).name);
        assertEquals(100L, after.entries().get(0).sizeBytes);
        assertNotEquals(before, after.fingerprint);
    }

    @Test
    public void deletingAFileChangesFingerprintBack() throws Exception {
        long empty = CatalogScan.scan(dir, MAX_BYTES).fingerprint;
        File file = new File(dir, "a.ogg");
        writeFile(file, 100);
        long withOne = CatalogScan.scan(dir, MAX_BYTES).fingerprint;
        assertNotEquals(empty, withOne);
        assertTrue(file.delete());
        // 删回原样 -> 指纹回到空目录那一份，客户端才不会无休止地重拉
        assertEquals(empty, CatalogScan.scan(dir, MAX_BYTES).fingerprint);
    }

    @Test
    public void sameNameSameSizeButNewerMtimeIsDetected() throws Exception {
        File file = new File(dir, "a.ogg");
        writeFile(file, 100);
        long before = CatalogScan.scan(dir, MAX_BYTES).fingerprint;
        long stamp = file.lastModified();
        assertTrue(file.setLastModified(stamp + 5000L));
        long after = CatalogScan.scan(dir, MAX_BYTES).fingerprint;
        assertNotEquals("同名同大小、只改了 mtime 也必须被认出来", before, after);
    }

    @Test
    public void sameNameDifferentSizeIsDetected() throws Exception {
        File file = new File(dir, "a.ogg");
        writeFile(file, 100);
        long before = CatalogScan.scan(dir, MAX_BYTES).fingerprint;
        writeFile(file, 200);
        CatalogScan.Snapshot after = CatalogScan.scan(dir, MAX_BYTES);
        assertEquals(1, after.size());
        assertEquals(200L, after.entries().get(0).sizeBytes);
        assertNotEquals(before, after.fingerprint);
    }

    @Test
    public void renameIsDetected() throws Exception {
        File from = new File(dir, "a.ogg");
        writeFile(from, 100);
        long before = CatalogScan.scan(dir, MAX_BYTES).fingerprint;
        File to = new File(dir, "b.ogg");
        assertTrue(from.renameTo(to));
        CatalogScan.Snapshot after = CatalogScan.scan(dir, MAX_BYTES);
        assertEquals(1, after.size());
        assertEquals("b.ogg", after.entries().get(0).name);
        assertNotEquals(before, after.fingerprint);
    }

    @Test
    public void rejectsNonOggEmptyAndOversizedFiles() throws Exception {
        writeFile(new File(dir, "readme.txt"), 100);
        writeFile(new File(dir, "empty.ogg"), 0);
        writeFile(new File(dir, "huge.ogg"), 0);
        // 用 maxBytes 把"超大"这一档测出来，不必真的写 32MB
        writeFile(new File(dir, "ok.ogg"), 10);
        CatalogScan.Snapshot snapshot = CatalogScan.scan(dir, 5L);
        assertEquals(0, snapshot.size());

        CatalogScan.Snapshot loose = CatalogScan.scan(dir, MAX_BYTES);
        assertEquals(1, loose.size());
        assertEquals("ok.ogg", loose.entries().get(0).name);
    }

    @Test
    public void skipsNamesThatAreNotSafeFileNames() throws Exception {
        // 子目录：不递归、也不收目录本身
        File sub = new File(dir, "sub");
        assertTrue(sub.mkdir());
        writeFile(new File(dir, "with space.ogg"), 10);
        writeFile(new File(dir, "bad..name.ogg"), 10);
        writeFile(new File(dir, "中文名字.ogg"), 10);
        CatalogScan.Snapshot snapshot = CatalogScan.scan(dir, MAX_BYTES);
        List<CatalogScan.Entry> entries = snapshot.entries();
        assertEquals(2, entries.size());
        // 中文名合法（黑名单只挡分隔符/控制字符），`..` 非法
        assertTrue(entries.get(0).name.equals("with space.ogg") || entries.get(1).name.equals("with space.ogg"));
        for (CatalogScan.Entry entry : entries) {
            assertFalse(entry.name.contains(".."));
        }
    }

    @Test
    public void entriesAreSortedCaseInsensitively() throws Exception {
        writeFile(new File(dir, "b.ogg"), 10);
        writeFile(new File(dir, "A.ogg"), 10);
        writeFile(new File(dir, "c.ogg"), 10);
        List<CatalogScan.Entry> entries = CatalogScan.scan(dir, MAX_BYTES).entries();
        assertEquals("A.ogg", entries.get(0).name);
        assertEquals("b.ogg", entries.get(1).name);
        assertEquals("c.ogg", entries.get(2).name);
    }

    /**
     * 被忽略的文件必须**带名字报出来**。
     *
     * <p>丢进来的是 `.mp3` 或名字带非法字符时，文件会被过滤掉，
     * 而它又不参与指纹——于是"版本不变、没有新名字、日志里一个字都没有"，与"根本没扫到"完全同形。
     * 这条测试钉住"过滤不是静默的"。
     */
    @Test
    public void skippedFilesAreReportedWithReason() throws Exception {
        writeFile(new File(dir, "good.ogg"), 10);
        writeFile(new File(dir, "song.mp3"), 10);
        writeFile(new File(dir, "empty.ogg"), 0);
        CatalogScan.Snapshot snapshot = CatalogScan.scan(dir, MAX_BYTES);
        assertEquals(1, snapshot.size());
        List<String> skipped = snapshot.skipped();
        assertEquals(2, skipped.size());
        boolean hasMp3 = false;
        boolean hasEmpty = false;
        for (String line : skipped) {
            if (line.startsWith("song.mp3") && line.contains("不是 .ogg")) {
                hasMp3 = true;
            }
            if (line.startsWith("empty.ogg") && line.contains("空文件")) {
                hasEmpty = true;
            }
        }
        assertTrue("非 .ogg 的文件要被点名，实际：" + skipped, hasMp3);
        assertTrue("空文件要被点名，实际：" + skipped, hasEmpty);
    }

    /** 被忽略的文件不参与指纹：它本来就不能播，不该让版本号跟着它跳。 */
    @Test
    public void skippedFilesDoNotChangeFingerprint() throws Exception {
        writeFile(new File(dir, "a.ogg"), 10);
        long before = CatalogScan.scan(dir, MAX_BYTES).fingerprint;
        writeFile(new File(dir, "notes.txt"), 5);
        assertEquals(before, CatalogScan.scan(dir, MAX_BYTES).fingerprint);
    }

    /**
     * 一次 inspect 同时给出"对外快照"与"目录里全部普通文件属性"：投放口治理（拒收/淘汰）共用
     * 这一份结果，不再自己再 list 一遍、再逐文件 stat 一遍。
     */
    @Test
    public void inspectReturnsSinglePassFactsAlongsideSnapshot() throws Exception {
        writeFile(new File(dir, "ok.ogg"), 12);
        writeFile(new File(dir, "notes.txt"), 3);
        writeFile(new File(dir, "big.ogg"), 200);
        assertTrue(new File(dir, "sub").mkdir());

        CatalogScan.Listing listing = CatalogScan.inspect(dir, 100L);
        assertTrue(listing.readable());
        CatalogScan.Snapshot snapshot = listing.snapshot();
        assertEquals(1, snapshot.size());
        assertEquals("ok.ogg", snapshot.entries().get(0).name);
        assertEquals(2, snapshot.skipped().size());

        // files 含所有普通文件（包括被跳过的 notes.txt / 超大的 big.ogg），但不含子目录
        List<CatalogScan.FileInfo> files = listing.files();
        assertEquals(3, files.size());
        assertEquals("big.ogg", files.get(0).name);
        assertEquals(200L, files.get(0).sizeBytes);
        assertEquals("notes.txt", files.get(1).name);
        assertEquals("ok.ogg", files.get(2).name);
        assertEquals(12L, files.get(2).sizeBytes);
        assertTrue(files.get(2).mtimeMs > 0L);
    }

    /** 目录不存在 / 读不出：快照仍是空目录那一份，但 readable=false 让调用方别再拿它做治理判断。 */
    @Test
    public void inspectOnMissingDirectoryIsUnreadableWithEmptySnapshot() {
        CatalogScan.Listing listing = CatalogScan.inspect(new File(dir, "not-there"), MAX_BYTES);
        assertFalse(listing.readable());
        assertTrue(listing.files().isEmpty());
        assertTrue(listing.snapshot().isEmpty());
        assertEquals(CatalogScan.scan(dir, MAX_BYTES).fingerprint,
            listing.snapshot().fingerprint);
    }

    /**
     * NIO 目录流迭代中途失败抛的是非受检 {@code DirectoryIteratorException}：契约要求按
     * "读不出"返回 {@code null}（走保守分支），不能让异常穿过 inspect 打到登录 / 重扫调用方。
     */
    @Test
    public void directoryIteratorFailureIsReportedAsUnreadable() throws Exception {
        writeFile(new File(dir, "a.ogg"), 10);
        List<CatalogScan.FileInfo> files = CatalogScan.listFiles(dir, new CatalogScan.DirOpener() {
            @Override
            public DirectoryStream<Path> open(Path path) {
                return new DirectoryStream<Path>() {
                    @Override
                    public Iterator<Path> iterator() {
                        return new Iterator<Path>() {
                            @Override
                            public boolean hasNext() {
                                throw new DirectoryIteratorException(new java.io.IOException("gone"));
                            }

                            @Override
                            public Path next() {
                                throw new NoSuchElementException();
                            }
                        };
                    }

                    @Override
                    public void close() {
                    }
                };
            }
        });
        assertNull("迭代中途失败必须按读不出处理，不能当空目录", files);
    }

    private static void writeFile(File file, int bytes) throws Exception {
        RandomAccessFile out = new RandomAccessFile(file, "rw");
        try {
            out.setLength(0L);
            out.write(new byte[bytes]);
        } finally {
            out.close();
        }
    }
}
