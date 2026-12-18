package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.media.TrackId;

/**
 * {@link HistoryIndex}：事件流水的重放。
 *
 * <p>这里守的是 {@link HistoryIndex} 里最容易写错的两点：
 * <ul>
 *   <li>**组按"最后活动"排序**：文件里事件是按时间追加的、组会交错，重放必须先按 id 聚合，
 *       并把"又动了一次"的组挪到队尾——否则容量淘汰会从最新的一头开始丢；</li>
 *   <li>**{@code earlier} 取最后一条**：它只在组内事件超容量时增长，末条就是最新的值。</li>
 * </ul>
 */
public class HistoryIndexTest {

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

    private static String event(String hex, int earlier, long at, String kind, String name) {
        return "{\"op\":\"ev\",\"id\":\"" + hex + "\",\"earlier\":" + earlier
            + ",\"at\":" + at + ",\"kind\":\"" + kind + "\",\"name\":\"" + name
            + "\",\"who\":\"Steve\"}";
    }

    private static void write(String text) throws Exception {
        File file = HistoryIndex.file();
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    /** 组交错出现：重放后按"最后一次活动"排序，最后动过的在队尾。 */
    @Test
    public void replayOrdersGroupsByLastActivity() throws Exception {
        Files.deleteIfExists(HistoryIndex.file().toPath());
        String a = hex('a');
        String b = hex('b');
        write(event(a, 0, 100L, "uploaded", "a.ogg") + "\n"
            + event(a, 0, 200L, "deleted", "a.ogg") + "\n"
            + event(b, 0, 300L, "uploaded", "b.ogg") + "\n"
            + event(a, 0, 400L, "reregistered", "a.ogg") + "\n");
        HistoryIndex.Load load = HistoryIndex.load();
        History history = load.history;
        assertEquals(2, history.groupCount());
        assertEquals(4, history.eventCount());
        List<History.Group> groups = new ArrayList<History.Group>(history.groups());
        // a 在 at=400 又动了一次：队尾是 a，队首是 b
        assertEquals(b, groups.get(0).id().hex());
        assertEquals(a, groups.get(1).id().hex());
        assertEquals(3, groups.get(1).size());
        // 组内顺序仍是时间先后
        assertEquals(History.Kind.UPLOADED, groups.get(1).events().get(0).kind());
        assertEquals(History.Kind.REREGISTERED, groups.get(1).events().get(2).kind());
    }

    /** {@code earlier} 取该组最后一条：只在超容量时增长，末条最新。 */
    @Test
    public void earlierTakesLastRow() throws Exception {
        Files.deleteIfExists(HistoryIndex.file().toPath());
        String a = hex('c');
        write(event(a, 0, 1L, "uploaded", "c.ogg") + "\n"
            + event(a, 5, 2L, "deleted", "c.ogg") + "\n");
        History.Group group = HistoryIndex.load().history.group(TrackId.parseOrNull(a));
        assertEquals(5, group.earlier());
    }

    /** 认不出的事件类型只丢那一条，同组其它事件照常恢复（将来加类型时的前向兼容）。 */
    @Test
    public void unknownKindIsSkipped() throws Exception {
        Files.deleteIfExists(HistoryIndex.file().toPath());
        String a = hex('d');
        write(event(a, 0, 1L, "uploaded", "d.ogg") + "\n"
            + event(a, 0, 2L, "blocked_by_future_version", "d.ogg") + "\n"
            + event(a, 0, 3L, "deleted", "d.ogg") + "\n");
        History.Group group = HistoryIndex.load().history.group(TrackId.parseOrNull(a));
        assertEquals(2, group.size());
    }

    /**
     * 退役的 `cleared` 行：认得出、静默丢——不记坏行、也不算事件，同组其它事件照常恢复。
     *
     * <p>判据是 `eventCount`：这一行若被当成事件就会多一条；同组另外两条必须原样留下。
     */
    @Test
    public void retiredClearedRowIsIgnored() throws Exception {
        Files.deleteIfExists(HistoryIndex.file().toPath());
        String a = hex('b');
        write(event(a, 0, 1L, "uploaded", "b.ogg") + "\n"
            + event(a, 0, 2L, "cleared", "b.ogg") + "\n"
            + event(a, 0, 3L, "deleted", "b.ogg") + "\n");
        HistoryIndex.Load load = HistoryIndex.load();
        assertTrue(load.ok);
        assertEquals(2, load.history.eventCount());
        History.Group group = load.history.group(TrackId.parseOrNull(a));
        assertEquals(2, group.size());
        assertEquals(History.Kind.UPLOADED, group.events().get(0).kind());
        assertEquals(History.Kind.DELETED, group.events().get(1).kind());
    }

    /** 增量：`delta` 编出去的事件，重放回来就是同一条时间线。 */
    @Test
    public void deltaRoundTrip() throws Exception {
        Files.deleteIfExists(HistoryIndex.file().toPath());
        TrackId id = TrackId.parseOrNull(hex('e'));
        History history = new History();
        history.record(id, History.Kind.UPLOADED, "e.ogg", "Steve", 1000L);
        List<HistoryIndex.Pending> pending = new ArrayList<HistoryIndex.Pending>();
        pending.add(new HistoryIndex.Pending(id,
            new History.Event(1000L, History.Kind.UPLOADED, "e.ogg", "Steve")));
        byte[] lines = HistoryIndex.delta(history, pending);
        assertTrue(lines.length > 0);
        write(new String(lines, StandardCharsets.UTF_8));

        History replayed = HistoryIndex.load().history;
        assertEquals(1, replayed.groupCount());
        assertEquals(1, replayed.eventCount());
        History.Group group = replayed.group(id);
        assertEquals("e.ogg", group.events().get(0).name());
        assertEquals("Steve", group.events().get(0).who());
        assertEquals(1000L, group.events().get(0).atMs());
    }

    /**
     * 压缩**恒写**一行标记：这样"0 字节"只可能是被外部清空。
     *
     * <p>不写的话空历史压缩出来就是 0 字节，"还没有事件"与"时间线被清空"长得一模一样。
     */
    @Test
    public void compactedOutputCarriesMarker() throws Exception {
        byte[] empty = HistoryIndex.compacted(new History()).encode();
        assertEquals("{\"op\":\"v\",\"v\":1}", new String(empty, StandardCharsets.UTF_8).trim());

        Files.deleteIfExists(HistoryIndex.file().toPath());
        TrackId id = TrackId.parseOrNull(hex('f'));
        History history = new History();
        history.record(id, History.Kind.UPLOADED, "f.ogg", "Steve", 1L);
        write(new String(HistoryIndex.compacted(history).encode(), StandardCharsets.UTF_8));

        HistoryIndex.Load load = HistoryIndex.load();
        assertTrue(load.ok);
        assertFalse(load.emptyFile);
        // 标记行不是事件：重放里不该多出一条
        assertEquals(1, load.history.eventCount());
    }

    /** 流式写盘（{@code encodeTo} 直接写文件）与 {@code load()} 的完整往返：事件与组原样回来。 */
    @Test
    public void compactedStreamWriteRoundTrips() throws Exception {
        File file = HistoryIndex.file();
        File parent = file.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        TrackId id = TrackId.parseOrNull(hex('9'));
        History history = new History();
        history.record(id, History.Kind.UPLOADED, "stream.ogg", "Steve", 1000L);
        history.record(id, History.Kind.DELETED, "stream.ogg", "Alex", 2000L);

        java.io.FileOutputStream out = new java.io.FileOutputStream(file);
        try {
            HistoryIndex.compacted(history).encodeTo(out);
        } finally {
            out.close();
        }

        HistoryIndex.Load load = HistoryIndex.load();
        assertTrue(load.ok);
        assertFalse(load.emptyFile);
        assertEquals(1, load.history.groupCount());
        assertEquals(2, load.history.eventCount());
        History.Group group = load.history.group(id);
        assertEquals("stream.ogg", group.events().get(0).name());
        assertEquals(History.Kind.DELETED, group.events().get(1).kind());
        assertEquals("Alex", group.events().get(1).who());
        assertEquals(2000L, group.events().get(1).atMs());
    }

    /** 0 字节 = 被清空：报 {@code emptyFile}，调用方据此重写一份带标记的空历史。 */
    @Test
    public void emptyFileIsReportedAsWiped() throws Exception {
        Files.deleteIfExists(HistoryIndex.file().toPath());
        write("");
        HistoryIndex.Load load = HistoryIndex.load();
        // 只是少一段回看，不值得为此禁写整台服
        assertTrue(load.ok);
        assertTrue(load.emptyFile);
        assertEquals(0, load.history.eventCount());
    }
}
