package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;

/**
 * {@link CatalogIndex}：NDJSON 的重放与增量编码。
 *
 * <p>守三件事：
 * <ul>
 *   <li>**重放语义**：`put` 覆盖、`del` 移除、`v` 取最大，顺序无关；</li>
 *   <li>**坏行分级**：末尾的半行只 warn、中间的坏行让索引不可信、认不出的 op 跳过；</li>
 *   <li>**增量与全量等价**：{@code delta} 写出去再读回来，结果必须与内存里那份一致。</li>
 * </ul>
 */
public class CatalogIndexTest {

    private static File root;

    /** configDir 指到临时目录，类跑完还原原值并删掉（原来各自置 null + 删目录）。 */
    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    @BeforeClass
    public static void setUp() throws Exception {
        root = CONFIG.root();
    }

    @AfterClass
    public static void tearDown() {
        // 临时目录与 configDir 由 CONFIG 收（还会还原原值）
    }

    private static String hex(char c) {
        StringBuilder builder = new StringBuilder(40);
        for (int i = 0; i < 40; i++) {
            builder.append(c);
        }
        return builder.toString();
    }

    private static String put(String hex, String name, long size) {
        return "{\"op\":\"put\",\"id\":\"" + hex + "\",\"name\":\"" + name + "\",\"size\":" + size
            + ",\"durationMs\":1000,\"codec\":\"vorbis\",\"mtimeMs\":7,\"addedAt\":0}";
    }

    private static void clearFiles() throws Exception {
        Files.deleteIfExists(CatalogIndex.file().toPath());
        Files.deleteIfExists(WriteQueue.legacyFile(WriteQueue.Kind.INDEX).toPath());
    }

    private static void write(String text) throws Exception {
        File file = CatalogIndex.file();
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    /** `put` 覆盖、`del` 移除、`v` 取最大——重放结果就是"当前事实"。 */
    @Test
    public void replayAppliesPutAndDelete() throws Exception {
        clearFiles();
        write("{\"op\":\"v\",\"v\":7}\n"
            + put(hex('a'), "a.ogg", 10L) + "\n"
            + put(hex('b'), "b.ogg", 20L) + "\n"
            // 同一 id 再来一条：以最后一条为准（改名 + 换大小）
            + "{\"op\":\"put\",\"id\":\"" + hex('a') + "\",\"name\":\"a2.ogg\",\"size\":11,"
            + "\"durationMs\":2000,\"codec\":\"vorbis\",\"mtimeMs\":8,\"addedAt\":0}\n"
            + "{\"op\":\"del\",\"id\":\"" + hex('b') + "\"}\n");
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(catalog);
        assertEquals(7, result.version);
        assertEquals(1, catalog.size());
        assertNotNull(catalog.entryByName("a2.ogg"));
        assertNull(catalog.entryByName("a.ogg"));
        assertNull(catalog.entryByName("b.ogg"));
        assertEquals(11L, catalog.entryByName("a2.ogg").sizeBytes());
        assertEquals(2000L, catalog.entryByName("a2.ogg").durationMs());
    }

    /**
     * 坏行**分三种**，只有中间那种让索引不可信：
     * <ul>
     *   <li>末尾没有换行的半行：上一进程写到一半被强杀，丢了不算丢数据；</li>
     *   <li>文件中间的坏行：追加写只会毁末尾那一条，中间坏掉说明内容缺了一块——进闸，交给管理员；</li>
     *   <li>认不出的 op：将来加新记录类型时的前向兼容，跳过就好。</li>
     * </ul>
     */
    @Test
    public void tailHalfLineIsTolerated() throws Exception {
        clearFiles();
        write("{\"op\":\"v\",\"v\":3}\n"
            + put(hex('a'), "a.ogg", 10L) + "\n"
            // 没写完、没有换行收尾：正常崩溃残留
            + "{\"op\":\"put\",\"id\":\"" + hex('b') + "\",\"name\":\"b.og");
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(catalog);
        assertTrue(result.ok);
        assertEquals(1, result.tailDropped);
        assertEquals(3, result.version);
        assertEquals(1, catalog.size());
        assertNotNull(catalog.entryByName("a.ogg"));
    }

    /**
     * 文件**中间**的坏行不是残留：ndjson 没有第二份可回滚，缺的条目就此消失，
     * 所以索引必须报"不可信"（闸会禁写），读得出来的那几条照常灌进去，让人看得到少了什么。
     */
    @Test
    public void badLineInTheMiddleIsCorrupt() throws Exception {
        clearFiles();
        write("{\"op\":\"v\",\"v\":3}\n"
            + "{\"op\":\"put\",\"id\":\"too-short\"\n"   // 坏行，后面还有内容
            + put(hex('d'), "d.ogg", 42L) + "\n");
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(catalog);
        assertFalse(result.ok);
        assertEquals(0, result.tailDropped);
        assertEquals(3, result.version);
        assertEquals(1, catalog.size());
        assertNotNull(catalog.entryByName("d.ogg"));
    }

    /** 认不出的 op 只跳过那些行：旧版本读新文件不该因此禁写。 */
    @Test
    public void unknownOpIsForwardCompatible() throws Exception {
        clearFiles();
        write("{\"op\":\"v\",\"v\":3}\n"
            + "{\"op\":\"future\",\"id\":\"" + hex('c') + "\"}\n"
            + put(hex('d'), "d.ogg", 42L) + "\n");
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(catalog);
        assertTrue(result.ok);
        assertEquals(1, catalog.size());
        assertNotNull(catalog.entryByName("d.ogg"));
    }

    /** 记事本加的 UTF-8 BOM 不该把第一行算坏（那会让整份索引判成"中间有坏行"）。 */
    @Test
    public void utf8BomIsNotCorruption() throws Exception {
        clearFiles();
        File file = CatalogIndex.file();
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        byte[] bom = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] body = (put(hex('e'), "e.ogg", 5L) + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, all, 0, bom.length);
        System.arraycopy(body, 0, all, bom.length, body.length);
        Files.write(file.toPath(), all);
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(catalog);
        assertTrue(result.ok);
        assertEquals(1, catalog.size());
    }

    /** 版本行取**最大**：乱序（手改、两次压缩交错）时不能把版本读回去。 */
    @Test
    public void versionTakesMaximum() throws Exception {
        clearFiles();
        write("{\"op\":\"v\",\"v\":9}\n{\"op\":\"v\",\"v\":4}\n");
        TrackCatalog catalog = new TrackCatalog();
        assertEquals(9, CatalogIndex.load(catalog).version);
    }

    /** 增量与全量等价：`delta` 写出去再读回来，结果与内存那份一致。 */
    @Test
    public void deltaRoundTrip() throws Exception {
        clearFiles();
        TrackCatalog catalog = new TrackCatalog();
        TrackId a = TrackId.parseOrNull(hex('a'));
        TrackId b = TrackId.parseOrNull(hex('b'));
        catalog.add(new TrackEntry(a, "a.ogg", 100L, 0L, Codec.VORBIS));
        catalog.add(new TrackEntry(b, "b.ogg", 200L, 0L, Codec.VORBIS));
        catalog.updateDuration(a, 5000L);

        // 这一轮只动了 a（补时长）——这正是"改一首不重写整表"的场景
        List<String> dirty = new ArrayList<String>();
        dirty.add(a.hex());
        byte[] lines = CatalogIndex.delta(catalog, 12, true, null, null, dirty);
        write(new String(lines, StandardCharsets.UTF_8)
            // 后面再来一轮：b 被删
            + "{\"op\":\"del\",\"id\":\"" + b.hex() + "\"}\n");

        TrackCatalog replayed = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(replayed);
        assertEquals(12, result.version);
        assertEquals(1, replayed.size());
        assertNotNull(replayed.entryByName("a.ogg"));
        assertEquals(5000L, replayed.entryByName("a.ogg").durationMs());
        assertNull(replayed.entryByName("b.ogg"));
    }

    /**
     * 0 字节的 `index.ndjson` 不是"空索引"，而是"读不出来"（4.3.8 / 审计 F1）。
     *
     * <p>正常写盘（追加 / 压缩）都写不出 0 字节文件，只可能是被外部截断。返回 `ok=false`，
     * 调用方据此禁止落盘——否则下一次变更会拿"零条"当真，把整个索引覆盖成只剩 `v` 行。
     */
    @Test
    public void emptyNdjsonIsUnreadableNotEmpty() throws Exception {
        clearFiles();
        File file = CatalogIndex.file();
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), new byte[0]);
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(catalog);
        assertFalse(result.ok);
        assertEquals(0, catalog.size());
    }

    /** 文件压根不存在才是"全新安装"：`ok=true`，不算迁移。 */
    @Test
    public void missingFileIsAFreshInstall() throws Exception {
        clearFiles();
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(catalog);
        assertTrue(result.ok);
        assertFalse(result.migrated);
        assertEquals(0, catalog.size());
    }

    /** 迁移：只有旧 `index.json` 时读得出来，并且标 `migrated`（调用方要立刻压缩出 ndjson）。 */
    @Test
    public void legacyFileIsMigrationSource() throws Exception {
        clearFiles();
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.INDEX);
        legacy.getParentFile().mkdirs();
        Files.write(legacy.toPath(), ("{\"version\":5,\"tracks\":[" + put(hex('e'), "e.ogg", 9L)
            + "]}").getBytes(StandardCharsets.UTF_8));
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(catalog);
        assertTrue(result.migrated);
        assertEquals(5, result.version);
        assertEquals(1, catalog.size());
        assertNotNull(catalog.entryByName("e.ogg"));
    }

    /** 压缩产物能被自己读回来（`v` 行 + 每首一条 put 行）。 */
    @Test
    public void compactedOutputReplays() throws Exception {
        clearFiles();
        TrackCatalog catalog = new TrackCatalog();
        LinkedHashMap<String, Long> mtimes = new LinkedHashMap<String, Long>();
        catalog.add(new TrackEntry(TrackId.parseOrNull(hex('f')), "f.ogg", 1L, 0L, Codec.VORBIS));
        mtimes.put("f.ogg", Long.valueOf(123L));
        byte[] bytes = CatalogIndex.compacted(catalog, 21, mtimes, null).encode();
        write(new String(bytes, StandardCharsets.UTF_8));

        TrackCatalog replayed = new TrackCatalog();
        CatalogIndex.LoadResult result = CatalogIndex.load(replayed);
        assertEquals(21, result.version);
        assertEquals(1, replayed.size());
        assertEquals(123L, result.mtimes.get("f.ogg").longValue());
    }

    /**
     * 4.3.10 的闸靠这一位区分"新装的服"与"索引丢了"：只有**两份文件都不在**才算全新安装。
     *
     * <p>0 字节的文件不是——那是被截断，`ok` 必须是 false（否则空表会被当成事实写回盘）。
     */
    @Test
    public void onlyMissingFilesCountAsFreshInstall() throws Exception {
        clearFiles();
        TrackCatalog catalog = new TrackCatalog();
        CatalogIndex.LoadResult fresh = CatalogIndex.load(catalog);
        assertTrue(fresh.ok);
        assertTrue(fresh.fresh);
        assertFalse(fresh.migrated);

        // 有内容：不是全新安装
        write("{\"op\":\"v\",\"v\":1}\n" + put(hex('a'), "a.ogg", 1L) + "\n");
        TrackCatalog second = new TrackCatalog();
        assertFalse(CatalogIndex.load(second).fresh);

        // 0 字节：不可读，也不是"全新安装"——它是另一类事（被截断）
        write("");
        TrackCatalog third = new TrackCatalog();
        CatalogIndex.LoadResult empty = CatalogIndex.load(third);
        assertFalse(empty.ok);
        assertFalse(empty.fresh);

        // 只有旧的 index.json：迁移源，不是全新安装
        clearFiles();
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.INDEX);
        legacy.getParentFile().mkdirs();
        Files.write(legacy.toPath(), ("{\"version\":2,\"tracks\":[" + put(hex('b'), "b.ogg", 3L)
            + "]}").getBytes(StandardCharsets.UTF_8));
        TrackCatalog fourth = new TrackCatalog();
        CatalogIndex.LoadResult migrated = CatalogIndex.load(fourth);
        assertTrue(migrated.migrated);
        assertFalse(migrated.fresh);
    }

    /**
     * 版本号跨重启不回退：压缩的头写在"压缩那一刻"的版本上，之后的追加各自带一条 `v` 行。
     *
     * <p>守的是"文件第一行不是最新版本"这个看起来像 bug 的形状：读盘取最大，所以
     * `{"v":2}` + 九条追加行之后仍然是 11，而不是退回 2。
     */
    @Test
    public void appendedVersionLinesKeepVersionMonotonic() throws Exception {
        clearFiles();
        TrackCatalog catalog = new TrackCatalog();
        TrackId a = TrackId.parseOrNull(hex('a'));
        assertNotNull(a);
        catalog.add(new TrackEntry(a, "a.ogg", 5L, 0L, Codec.VORBIS));
        // 压缩发生在第 2 版（只有一首）
        write(new String(CatalogIndex.compacted(catalog, 2, null, null).encode(),
            StandardCharsets.UTF_8));
        // 之后版本涨到 11，追加行各自带一条 v 行（putIndex 里 versionLine=true 的那条路）
        LinkedHashMap<String, Long> mtimes = new LinkedHashMap<String, Long>();
        byte[] delta = CatalogIndex.delta(catalog, 11, true, mtimes, null,
            java.util.Collections.singletonList(a.hex()));
        File file = CatalogIndex.file();
        Files.write(file.toPath(), delta, java.nio.file.StandardOpenOption.APPEND);

        TrackCatalog replayed = new TrackCatalog();
        assertEquals(11, CatalogIndex.load(replayed).version);
    }
}
