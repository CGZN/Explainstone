package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.junit.Test;

import com.ginka.explainstone.media.TrackId;

/**
 * {@link LocalIndexCodec}：NDJSON v=1 的固定格式、往返一致、坏行容错与容量截断。
 *
 * <p>覆盖 U47-C2 的编解码部分：两服身份与关系往返字段一致、版本行 v=1、坏行忽略、未知版本只报告
 * 不裁决（由存储层只读运行）、sha1 非 40 位十六进制按空处理；同时钉住原子替换之外的所有格式约定。
 */
public class LocalIndexCodecTest {

    private static final String A = "mp/a.example/25565";
    private static final String B = "mp/b.example/25566";
    private static final String LOCAL = LocalServerKey.local();

    private static TrackId sha(String seed) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-1");
            return TrackId.fromDigest(digest.digest(seed.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String fileLine(String name, long size, long mtimeMs, String shaHex) {
        return "{\"op\":\"file\",\"name\":\"" + name + "\",\"size\":" + size
            + ",\"mtimeMs\":" + mtimeMs + ",\"sha1\":\"" + shaHex + "\"}";
    }

    private static String relLine(String server, String name, String shaHex, String state,
                                  String reason, boolean retryable, String otherName) {
        return "{\"op\":\"rel\",\"server\":\"" + server + "\",\"name\":\"" + name
            + "\",\"sha1\":\"" + shaHex + "\",\"state\":\"" + state + "\",\"reason\":\""
            + reason + "\",\"retryable\":" + retryable + ",\"otherName\":\"" + otherName + "\"}";
    }

    private static String joinLines(List<String> lines) {
        StringBuilder builder = new StringBuilder();
        for (String line : lines) {
            builder.append(line).append('\n');
        }
        return builder.toString();
    }

    private static String repeat(char c, int count) {
        StringBuilder builder = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            builder.append(c);
        }
        return builder.toString();
    }

    @Test
    public void encodeWritesVersionAndFixedFieldOrder() {
        LocalAudioIndex index = new LocalAudioIndex();
        assertTrue(index.observeFile("a.ogg", 123L, 456L));
        TrackId id = sha("a");
        assertTrue(index.applyHash("a.ogg", 123L, 456L, id));
        assertTrue(index.markPending(A, "a.ogg"));

        String expected = "{\"op\":\"v\",\"v\":1}\n"
            + "{\"op\":\"file\",\"name\":\"a.ogg\",\"size\":123,\"mtimeMs\":456,"
            + "\"sha1\":\"" + id.hex() + "\"}\n"
            + "{\"op\":\"rel\",\"server\":\"" + A + "\",\"name\":\"a.ogg\","
            + "\"sha1\":\"" + id.hex() + "\",\"state\":\"pending\",\"reason\":\"\","
            + "\"retryable\":false,\"otherName\":\"\"}\n";
        String encoded = LocalIndexCodec.encodeToString(index);
        assertEquals(expected, encoded);
        assertFalse("必须 LF，不能含 CR", encoded.contains("\r"));
        assertTrue(encoded.endsWith("\n"));
        assertEquals("字节编码同样用 UTF-8 与 LF", expected,
            new String(LocalIndexCodec.encode(index), StandardCharsets.UTF_8));
        assertEquals("空索引也写版本行", "{\"op\":\"v\",\"v\":1}\n",
            LocalIndexCodec.encodeToString(null));
    }

    @Test
    public void roundTripPreservesTwoServersAllStatesAndOrder() {
        LocalAudioIndex index = new LocalAudioIndex();
        assertTrue(index.observeFile("d.ogg", 40L, 400L));
        assertTrue(index.observeFile("a.ogg", 10L, 100L));
        assertTrue(index.observeFile("b.ogg", 20L, 200L));
        assertTrue(index.observeFile("c.ogg", 30L, 300L));
        TrackId ida = sha("a");
        TrackId idb = sha("b");
        TrackId idc = sha("c");
        TrackId idd = sha("d");
        assertTrue(index.applyHash("a.ogg", 10L, 100L, ida));
        assertTrue(index.applyHash("b.ogg", 20L, 200L, idb));
        assertTrue(index.applyHash("c.ogg", 30L, 300L, idc));
        assertTrue(index.applyHash("d.ogg", 40L, 400L, idd));

        // A 服占齐四态
        assertTrue(index.markPending(A, "a.ogg"));
        assertTrue(index.markDeleted(A, "b.ogg"));
        assertTrue(index.markNeedRename(A, "c.ogg",
            LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, "other-server-name.ogg"));
        assertTrue(index.markUploadFailure(A, "d.ogg", LocalAudioIndex.REASON_QUOTA_BYTES));
        // B 服有可重试失败、冲突与已删
        assertTrue(index.markUploadFailure(B, "a.ogg", LocalAudioIndex.REASON_IO_ERROR));
        assertTrue(index.markNeedRename(B, "b.ogg", LocalAudioIndex.REASON_NAME_TAKEN, ""));
        assertTrue(index.markDeleted(B, "c.ogg"));
        // 本地作用域只有非 deleted 关系
        assertTrue(index.markUploadFailure(LOCAL, "c.ogg", LocalAudioIndex.REASON_NOT_OGG));

        String encoded = LocalIndexCodec.encodeToString(index);
        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(
            LocalIndexCodec.encode(index));
        assertEquals(1, decoded.version);
        assertEquals(0, decoded.badLines);
        assertEquals(0, decoded.unknownOps);
        assertEquals(0, decoded.droppedFiles);
        assertEquals(0, decoded.droppedRelations);
        assertEquals(index.files(), decoded.index.files());
        assertEquals(index.relations(), decoded.index.relations());
        assertEquals(new ArrayList<String>(index.servers()),
            new ArrayList<String>(decoded.index.servers()));
        assertEquals("再次编码必须逐字节相同（有序且确定）", encoded,
            LocalIndexCodec.encodeToString(decoded.index));

        assertEquals(LocalAudioIndex.State.PENDING,
            decoded.index.relation(A, "a.ogg").state());
        assertEquals(LocalAudioIndex.State.DELETED,
            decoded.index.relation(A, "b.ogg").state());
        assertEquals(LocalAudioIndex.REASON_DELETED_LEDGER,
            decoded.index.relation(A, "b.ogg").reason());
        assertEquals("other-server-name.ogg",
            decoded.index.relation(A, "c.ogg").otherName());
        assertFalse(decoded.index.relation(A, "d.ogg").retryable());
        assertTrue(decoded.index.relation(B, "a.ogg").retryable());
        assertEquals(LocalAudioIndex.REASON_IO_ERROR,
            decoded.index.relation(B, "a.ogg").reason());
        assertEquals(ida, decoded.index.relation(B, "a.ogg").sha1());
        assertEquals(LocalAudioIndex.State.DELETED,
            decoded.index.relation(B, "c.ogg").state());
        assertEquals(LocalAudioIndex.State.UNSENT,
            decoded.index.relation(LOCAL, "c.ogg").state());
        assertEquals(Arrays.asList("a.ogg", "b.ogg", "c.ogg"),
            new ArrayList<String>(decoded.index.relationsOf(B).keySet()));
    }

    @Test
    public void badLinesAndUnknownOpsAreCountedWhileValidRowsSurvive() {
        TrackId id = sha("good");
        String idHex = id.hex();
        List<String> lines = new ArrayList<String>();
        lines.add("{\"op\":\"v\",\"v\":1}");
        lines.add(fileLine("good.ogg", 10L, 100L, idHex));
        lines.add(relLine(A, "good.ogg", idHex, "pending", "", false, ""));

        // 以下 13 行全部是坏行
        lines.add("{not json");
        lines.add("[1,2,3]");
        lines.add("{\"name\":\"x.ogg\"}");
        lines.add("{\"op\":5}");
        lines.add(fileLine("../evil.ogg", 1L, 1L, ""));
        lines.add(fileLine("neg.ogg", -1L, 1L, ""));
        lines.add("{\"op\":\"file\",\"name\":\"badtype.ogg\",\"size\":\"1\","
            + "\"mtimeMs\":1,\"sha1\":\"\"}");
        lines.add(relLine(A, "good.ogg", idHex, "weird", "", false, ""));
        lines.add(relLine(LOCAL, "good.ogg", idHex, "deleted",
            LocalAudioIndex.REASON_DELETED_LEDGER, false, ""));
        lines.add(relLine(A, "good.ogg", idHex, "unsent",
            repeat('r', LocalAudioIndex.MAX_REASON_CHARS + 1), false, ""));
        lines.add(relLine(A, "good.ogg", idHex, "pending", "io_error", false, ""));
        lines.add(relLine(A, "good.ogg", idHex, "unsent",
            LocalAudioIndex.REASON_IO_ERROR, false, ""));
        lines.add(relLine(A, "good.ogg", idHex, "need_rename",
            LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, false,
            repeat('y', LocalAudioIndex.MAX_OTHER_NAME_CHARS + 1)));
        // 认不出的 op 单独计数，不算坏行
        lines.add("{\"op\":\"future\",\"payload\":1}");

        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(joinLines(lines));
        assertEquals(1, decoded.version);
        assertEquals(13, decoded.badLines);
        assertEquals(1, decoded.unknownOps);
        assertEquals(0, decoded.droppedFiles);
        assertEquals(0, decoded.droppedRelations);
        assertEquals(1, decoded.index.fileCount());
        assertEquals(id, decoded.index.identity("good.ogg").sha1());
        assertEquals(1, decoded.index.relationCount());
        LocalAudioIndex.Relation relation = decoded.index.relation(A, "good.ogg");
        assertEquals(LocalAudioIndex.State.PENDING, relation.state());
        assertEquals(id, relation.sha1());
    }

    @Test
    public void invalidShaIsTreatedAsEmptyAndUppercaseNormalizes() {
        TrackId id = sha("upper");
        TrackId other = sha("other");
        String upper = id.hex().toUpperCase(Locale.ROOT);
        List<String> lines = new ArrayList<String>();
        lines.add("{\"op\":\"v\",\"v\":1}");
        lines.add(fileLine("upper.ogg", 1L, 2L, upper));
        lines.add(fileLine("badsha.ogg", 3L, 4L, "not-a-sha"));
        lines.add("{\"op\":\"file\",\"name\":\"numsha.ogg\",\"size\":5,"
            + "\"mtimeMs\":6,\"sha1\":123}");
        lines.add(fileLine("empty.ogg", 7L, 8L, ""));
        // 身份 sha1 为空时，关系里非 40 位十六进制按空处理，正好绑定
        lines.add(relLine(A, "badsha.ogg", "garbage", "unsent", "", false, ""));
        // 身份是大写哈希归一化后的内容，关系里大写哈希同样归一化后匹配
        lines.add(relLine(B, "upper.ogg", upper, "pending", "", false, ""));
        // 身份 sha1 为空、关系却带有效哈希：绑定不上，按丢弃关系计
        lines.add(relLine(A, "empty.ogg", other.hex(), "pending", "", false, ""));

        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(joinLines(lines));
        assertEquals(1, decoded.version);
        assertEquals(1, decoded.badLines);
        assertEquals(0, decoded.unknownOps);
        assertEquals(0, decoded.droppedFiles);
        assertEquals(1, decoded.droppedRelations);
        assertEquals(3, decoded.index.fileCount());
        assertEquals(id, decoded.index.identity("upper.ogg").sha1());
        assertNull(decoded.index.identity("badsha.ogg").sha1());
        assertNull(decoded.index.identity("empty.ogg").sha1());
        assertNull("sha1 非字符串是坏行", decoded.index.identity("numsha.ogg"));
        assertEquals(2, decoded.index.relationCount());
        LocalAudioIndex.Relation badsha = decoded.index.relation(A, "badsha.ogg");
        assertNotNull(badsha);
        assertNull(badsha.sha1());
        assertEquals(LocalAudioIndex.State.UNSENT, badsha.state());
        LocalAudioIndex.Relation upperRel = decoded.index.relation(B, "upper.ogg");
        assertNotNull(upperRel);
        assertEquals(id, upperRel.sha1());
        assertEquals(LocalAudioIndex.State.PENDING, upperRel.state());
        assertNull(decoded.index.relation(A, "empty.ogg"));
    }

    @Test
    public void versionMissingOrHigherIsReportedAndRowsStillLoad() {
        String file = fileLine("a.ogg", 1L, 2L, "");

        LocalIndexCodec.Decoded missing = LocalIndexCodec.decode(file + "\n");
        assertEquals("缺少版本行记 0", 0, missing.version);
        assertEquals(0, missing.badLines);
        assertNotNull(missing.index.identity("a.ogg"));

        LocalIndexCodec.Decoded higher = LocalIndexCodec.decode(
            "{\"op\":\"v\",\"v\":2}\n" + file + "\n");
        assertEquals(2, higher.version);
        assertEquals(0, higher.badLines);
        assertNotNull(higher.index.identity("a.ogg"));

        LocalIndexCodec.Decoded multiple = LocalIndexCodec.decode(
            "{\"op\":\"v\",\"v\":2}\n{\"op\":\"v\",\"v\":1}\n");
        assertEquals("版本行取最大值", 2, multiple.version);
        assertEquals(0, multiple.badLines);

        LocalIndexCodec.Decoded malformed = LocalIndexCodec.decode(
            "{\"op\":\"v\",\"v\":0}\n"
            + "{\"op\":\"v\",\"v\":\"1\"}\n"
            + "{\"op\":\"v\"}\n" + file + "\n");
        assertEquals("非法版本行全部跳过", 0, malformed.version);
        assertEquals(3, malformed.badLines);
        assertNotNull(malformed.index.identity("a.ogg"));
    }

    @Test
    public void relationsBeforeFilesAndDuplicatesLastWin() {
        TrackId id = sha("final");
        TrackId other = sha("old");
        List<String> lines = new ArrayList<String>();
        lines.add("{\"op\":\"v\",\"v\":1}");
        // 关系行在文件行之前：两遍恢复后仍能对上最终身份
        lines.add(relLine(A, "early.ogg", id.hex(), "pending", "", false, ""));
        lines.add(fileLine("early.ogg", 10L, 100L, other.hex()));
        lines.add(fileLine("early.ogg", 20L, 200L, id.hex()));
        lines.add(relLine(A, "early.ogg", id.hex(), "unsent",
            LocalAudioIndex.REASON_IO_ERROR, true, ""));
        lines.add(relLine(B, "early.ogg", id.hex(), "pending", "", false, ""));
        lines.add(relLine(A, "missing.ogg", id.hex(), "pending", "", false, ""));
        lines.add(relLine(A, "early.ogg", other.hex(), "pending", "", false, ""));

        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(joinLines(lines));
        assertEquals(1, decoded.version);
        assertEquals(0, decoded.badLines);
        assertEquals(0, decoded.droppedFiles);
        assertEquals("身份不存在与哈希绑定不上各丢一条", 2, decoded.droppedRelations);
        assertEquals(1, decoded.index.fileCount());
        LocalAudioIndex.Identity identity = decoded.index.identity("early.ogg");
        assertEquals(20L, identity.sizeBytes());
        assertEquals(200L, identity.modifiedMs());
        assertEquals(id, identity.sha1());
        assertEquals("关系同名重复以后者为准", LocalAudioIndex.State.UNSENT,
            decoded.index.relation(A, "early.ogg").state());
        assertEquals(LocalAudioIndex.REASON_IO_ERROR,
            decoded.index.relation(A, "early.ogg").reason());
        assertTrue(decoded.index.relation(A, "early.ogg").retryable());
        assertEquals("被丢弃的过时关系不能覆盖已有结论", id,
            decoded.index.relation(A, "early.ogg").sha1());
        assertEquals(LocalAudioIndex.State.PENDING,
            decoded.index.relation(B, "early.ogg").state());
        assertNull(decoded.index.relation(A, "missing.ogg"));
        assertEquals(2, decoded.index.relationCount());
    }

    @Test
    public void fileCapTruncatesBySortedName() {
        StringBuilder text = new StringBuilder(64 + 4100 * 96);
        text.append("{\"op\":\"v\",\"v\":1}\n");
        for (int i = 0; i < LocalAudioIndex.MAX_FILES + 4; i++) {
            String name = String.format(Locale.ROOT, "f%04d.ogg", Integer.valueOf(i));
            text.append(fileLine(name, 1L, 2L, "")).append('\n');
        }
        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(text.toString());
        assertEquals(1, decoded.version);
        assertEquals(0, decoded.badLines);
        assertEquals(LocalAudioIndex.MAX_FILES, decoded.index.fileCount());
        assertEquals(4, decoded.droppedFiles);
        assertNotNull(decoded.index.identity("f0000.ogg"));
        assertNotNull(decoded.index.identity("f4095.ogg"));
        assertNull(decoded.index.identity("f4096.ogg"));
        assertNull(decoded.index.identity("f4099.ogg"));
    }

    @Test
    public void scopeCapEvictsOldestScopeOnDecode() {
        TrackId id = sha("scope");
        StringBuilder text = new StringBuilder();
        text.append("{\"op\":\"v\",\"v\":1}\n");
        text.append(fileLine("a.ogg", 10L, 100L, id.hex())).append('\n');
        for (int i = 0; i < LocalAudioIndex.MAX_SCOPES + 1; i++) {
            text.append(relLine("mp/s" + i + ".example/25565", "a.ogg", id.hex(),
                "pending", "", false, "")).append('\n');
        }
        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(text.toString());
        assertEquals(1, decoded.version);
        assertEquals(0, decoded.badLines);
        assertEquals(0, decoded.droppedRelations);
        assertEquals(LocalAudioIndex.MAX_SCOPES, decoded.index.servers().size());
        assertEquals(LocalAudioIndex.MAX_SCOPES, decoded.index.relationCount());
        assertNull("最久未活动的作用域被淘汰",
            decoded.index.relation("mp/s0.example/25565", "a.ogg"));
        assertNotNull(decoded.index.relation("mp/s1.example/25565", "a.ogg"));
        assertNotNull(decoded.index.relation("mp/s32.example/25565", "a.ogg"));
        List<String> order = new ArrayList<String>(decoded.index.servers());
        assertEquals("mp/s1.example/25565", order.get(0));
        assertEquals("mp/s32.example/25565", order.get(31));
    }

    @Test
    public void bomCrlfBlankLinesAndEmptyInputsAreTolerated() {
        String bom = new String(new char[] {(char) 0xFEFF});
        String content = bom + "{\"op\":\"v\",\"v\":1}\r\n\r\n"
            + fileLine("a.ogg", 1L, 2L, "") + "\r\n";
        LocalIndexCodec.Decoded decoded = LocalIndexCodec.decode(
            content.getBytes(StandardCharsets.UTF_8));
        assertEquals(1, decoded.version);
        assertEquals(0, decoded.badLines);
        assertEquals(0, decoded.unknownOps);
        assertEquals(1, decoded.index.fileCount());
        assertNotNull(decoded.index.identity("a.ogg"));

        LocalIndexCodec.Decoded noTrailing = LocalIndexCodec.decode(
            "{\"op\":\"v\",\"v\":1}");
        assertEquals(1, noTrailing.version);
        assertEquals(0, noTrailing.badLines);

        LocalIndexCodec.Decoded emptyString = LocalIndexCodec.decode("");
        assertEquals(0, emptyString.version);
        assertEquals(0, emptyString.badLines);
        assertEquals(0, emptyString.index.fileCount());

        LocalIndexCodec.Decoded nullString = LocalIndexCodec.decode((String) null);
        assertEquals(0, nullString.version);
        assertEquals(0, nullString.badLines);
        assertEquals(0, nullString.index.fileCount());

        LocalIndexCodec.Decoded nullBytes = LocalIndexCodec.decode((byte[]) null);
        assertEquals(0, nullBytes.version);
        assertEquals(0, nullBytes.index.fileCount());

        LocalIndexCodec.Decoded emptyBytes = LocalIndexCodec.decode(new byte[0]);
        assertEquals(0, emptyBytes.version);
        assertEquals(0, emptyBytes.index.fileCount());
    }
}
