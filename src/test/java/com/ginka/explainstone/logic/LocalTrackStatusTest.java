package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TrackId;

/** 上传界面那八个状态的判定：纯逻辑，不碰渲染、也不碰磁盘（输入是扫描快照）。 */
public class LocalTrackStatusTest {

    /** 造一条扫描结果：不落盘，只带名字与体积。 */
    private static LocalFile file(String name, long bytes) {
        return new LocalFile(new File(name), name, bytes, 0L, Codec.VORBIS);
    }

    private static Set<String> set(String... names) {
        return new HashSet<String>(Arrays.asList(names));
    }

    @Test
    public void uploadedWhenServerAlreadyHasTheName() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("a.ogg"), null, null, null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
        assertNull(rows.get(0).reason);
    }

    @Test
    public void uploadingWhenItIsTheCurrentOne() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set(), "a.ogg", null, set());
        assertEquals(LocalTrackStatus.State.UPLOADING, rows.get(0).state);
    }

    @Test
    public void retryingWhenItFailedBefore() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set(), "a.ogg", null, set("a.ogg"));
        assertEquals(LocalTrackStatus.State.RETRYING, rows.get(0).state);
    }

    @Test
    public void queuedWhenItIsWaitingInTheQueue() {
        // 排队中的那一首不能显示成「可上传」：否则玩家以为点击没生效，会再点一次
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("b.ogg", 10)), set(), "a.ogg", set("b.ogg"), null);
        assertEquals(LocalTrackStatus.State.QUEUED, rows.get(0).state);
        assertFalse(rows.get(0).actionable());
    }

    @Test
    public void queueHoldsMoreThanOneTrack() {
        // 队列是真队列：排三首就三行都是「等待上传」，不是只认一首
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Arrays.asList(file("b.ogg", 10), file("c.ogg", 10), file("d.ogg", 10), file("e.ogg", 10)),
            set(), "a.ogg", set("b.ogg", "c.ogg", "d.ogg"), null);
        assertEquals(LocalTrackStatus.State.QUEUED, rows.get(0).state);
        assertEquals(LocalTrackStatus.State.QUEUED, rows.get(1).state);
        assertEquals(LocalTrackStatus.State.QUEUED, rows.get(2).state);
        assertEquals(LocalTrackStatus.State.READY, rows.get(3).state);
        assertTrue(rows.get(3).actionable());
    }

    @Test
    public void readyWhenServerDoesNotHaveIt() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("b.ogg"), null, null, null);
        assertEquals(LocalTrackStatus.State.READY, rows.get(0).state);
        assertTrue(rows.get(0).actionable());
    }

    @Test
    public void blockedWhenNotOggOrEmpty() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Arrays.asList(file("note.txt", 10), file("empty.ogg", 0)), set(), null, null, null);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(0).state);
        assertEquals("not_ogg", rows.get(0).reason);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(1).state);
        assertEquals("empty", rows.get(1).reason);
    }

    @Test
    public void blockedWhenNameIsTooLong() {
        char[] big = new char[200];
        Arrays.fill(big, 'a');
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file(new String(big) + ".ogg", 10)), set(), null, null, null);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(0).state);
        assertEquals("bad_name", rows.get(0).reason);
    }

    @Test
    public void blockedWhenNameIsWindowsReservedDevice() {
        // 投放口里真有这种文件（跨系统拷进来 / 归档解出来）时，界面必须标成不可上传，
        // 不能让它看起来能点——Windows 上按这个名字开文件会落到设备而不是普通文件
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("CON.ogg", 10)), set(), null, null, null);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(0).state);
        assertEquals("bad_name", rows.get(0).reason);
        assertFalse(rows.get(0).actionable());
    }

    @Test
    public void blockedWhenTooLarge() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", LocalTrackStatus.MAX_BYTES + 1L)),
            set(), null, null, null);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(0).state);
        assertEquals("too_large", rows.get(0).reason);
    }

    @Test
    public void uploadedWinsOverUploading() {
        // 服务端已经有了：即便本机文件还在传（例如刚登记完的瞬间），也按"已上传"显示
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("a.ogg"), "a.ogg", null, null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
    }

    @Test
    public void uploadedWinsOverQueued() {
        // 排队期间服务端已经登记了这一首（例如刚被别的客户端传上去）：如实显示"已上传"
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("b.ogg", 10)), set("b.ogg"), "a.ogg", set("b.ogg"), null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
    }

    @Test
    public void uploadedRowIsNotActionable() {
        // 「已上传」在界面上是禁止项：点它不许发任何包（界面按 actionable() 分派）
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("a.ogg"), null, null, null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
        assertFalse(rows.get(0).actionable());
    }

    @Test
    public void everyStateButReadyIsNotActionable() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Arrays.asList(file("a.ogg", 10), file("b.ogg", 10), file("c.ogg", 10), file("x.txt", 10)),
            set("a.ogg"), "b.ogg", set("c.ogg"), null);
        assertEquals(LocalTrackStatus.State.UPLOADED, rows.get(0).state);
        assertEquals(LocalTrackStatus.State.UPLOADING, rows.get(1).state);
        assertEquals(LocalTrackStatus.State.QUEUED, rows.get(2).state);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(3).state);
        for (LocalTrackStatus.Row row : rows) {
            assertFalse(row.name, row.actionable());
        }
    }

    @Test
    public void unknownCatalogNeverReportsUploaded() {
        // 目录还没到（null）：一行都不能判「已上传」——界面据此整页禁用点击，等服务端答复
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), null, null, null, null);
        assertEquals(LocalTrackStatus.State.READY, rows.get(0).state);
    }

    @Test
    public void emptySnapshotBuildsNoRows() {
        assertTrue(LocalTrackStatus.build(new ArrayList<LocalFile>(), set(), null, null, null).isEmpty());
        assertTrue(LocalTrackStatus.build(null, set(), null, null, null).isEmpty());
    }

    @Test
    public void serverLimitBeatsTheProtocolConstant() {
        // 投放口总上限小于 32 MiB 时，服务端的单文件上限跟着变小（min(32 MiB, 总上限)）。
        // 界面拿常量判就会把 10 MiB 显示成「可上传」，点下去才被拒——这里按服务端报过的值判
        long eightMib = 8L * 1024L * 1024L;
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10L * 1024L * 1024L)),
            set(), null, null, null, eightMib);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(0).state);
        assertEquals("too_large", rows.get(0).reason);
    }

    @Test
    public void zeroLimitFallsBackToTheConstant() {
        // 没收到服务端上限（或收到 0）时不能把所有文件都判成超限
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 1024L)), set(), null, null, null, 0L);
        assertEquals(LocalTrackStatus.State.READY, rows.get(0).state);
    }

    // ------------------------------------------------------------------ 需改名（U48）

    @Test
    public void needRenameWhenRelationSaysDuplicateOtherName() {
        LocalAudioIndex index = new LocalAudioIndex();
        index.observeFile("a.ogg", 10L, 0L);
        LocalAudioIndex.Relation relation = relationOfNeedRename(index, "a.ogg",
            LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, "server.ogg");
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set(), null, null, null, 0L,
            single("a.ogg", relation));
        assertEquals(LocalTrackStatus.State.NEED_RENAME, rows.get(0).state);
        assertEquals(LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, rows.get(0).reason);
        assertEquals("server.ogg", rows.get(0).otherName);
        assertFalse(rows.get(0).actionable());
    }

    @Test
    public void needRenameWhenRelationSaysNameTaken() {
        LocalAudioIndex index = new LocalAudioIndex();
        index.observeFile("a.ogg", 10L, 0L);
        LocalAudioIndex.Relation relation = relationOfNeedRename(index, "a.ogg",
            LocalAudioIndex.REASON_NAME_TAKEN, "");
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set(), null, null, null, 0L,
            single("a.ogg", relation));
        assertEquals(LocalTrackStatus.State.NEED_RENAME, rows.get(0).state);
        assertEquals(LocalAudioIndex.REASON_NAME_TAKEN, rows.get(0).reason);
        assertEquals("", rows.get(0).otherName);
        assertFalse(rows.get(0).actionable());
    }

    @Test
    public void needRenameWinsOverUploadedForSameNameDifferentContent() {
        LocalAudioIndex index = new LocalAudioIndex();
        index.observeFile("a.ogg", 10L, 0L);
        LocalAudioIndex.Relation relation = relationOfNeedRename(index, "a.ogg",
            LocalAudioIndex.REASON_NAME_TAKEN, "");
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Collections.singletonList(file("a.ogg", 10)), set("a.ogg"), null, null, null, 0L,
            single("a.ogg", relation));
        assertEquals(LocalTrackStatus.State.NEED_RENAME, rows.get(0).state);
        assertEquals(LocalAudioIndex.REASON_NAME_TAKEN, rows.get(0).reason);
        assertFalse(rows.get(0).actionable());
    }

    @Test
    public void blockedValidationBeatsNeedRename() {
        LocalAudioIndex index = new LocalAudioIndex();
        index.observeFile("note.txt", 10L, 0L);
        index.observeFile("empty.ogg", 0L, 0L);
        index.observeFile("big.ogg", LocalTrackStatus.MAX_BYTES + 1L, 0L);
        Map<String, LocalAudioIndex.Relation> relations =
            new HashMap<String, LocalAudioIndex.Relation>();
        relations.put("note.txt", relationOfNeedRename(index, "note.txt",
            LocalAudioIndex.REASON_NAME_TAKEN, ""));
        relations.put("empty.ogg", relationOfNeedRename(index, "empty.ogg",
            LocalAudioIndex.REASON_NAME_TAKEN, ""));
        relations.put("big.ogg", relationOfNeedRename(index, "big.ogg",
            LocalAudioIndex.REASON_NAME_TAKEN, ""));
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Arrays.asList(file("note.txt", 10), file("empty.ogg", 0),
                file("big.ogg", LocalTrackStatus.MAX_BYTES + 1L)),
            set(), null, null, null, 0L, relations);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(0).state);
        assertEquals("not_ogg", rows.get(0).reason);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(1).state);
        assertEquals("empty", rows.get(1).reason);
        assertEquals(LocalTrackStatus.State.BLOCKED, rows.get(2).state);
        assertEquals("too_large", rows.get(2).reason);
    }

    @Test
    public void onlyNeedRenameRelationChangesTheRow() {
        LocalAudioIndex unsent = new LocalAudioIndex();
        unsent.observeFile("a.ogg", 10L, 0L);
        assertTrue(unsent.markUploadFailure(SERVER, "a.ogg", LocalAudioIndex.REASON_IO_ERROR));
        LocalAudioIndex pending = new LocalAudioIndex();
        pending.observeFile("b.ogg", 10L, 0L);
        assertTrue(pending.applyHash("b.ogg", 10L, 0L, sha("pending")));
        assertTrue(pending.markPending(SERVER, "b.ogg"));
        LocalAudioIndex deleted = new LocalAudioIndex();
        deleted.observeFile("c.ogg", 10L, 0L);
        assertTrue(deleted.applyHash("c.ogg", 10L, 0L, sha("deleted")));
        assertTrue(deleted.markDeleted(SERVER, "c.ogg"));

        Map<String, LocalAudioIndex.Relation> relations =
            new HashMap<String, LocalAudioIndex.Relation>();
        relations.put("a.ogg", unsent.relation(SERVER, "a.ogg"));
        relations.put("b.ogg", pending.relation(SERVER, "b.ogg"));
        relations.put("c.ogg", deleted.relation(SERVER, "c.ogg"));
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.build(
            Arrays.asList(file("a.ogg", 10), file("b.ogg", 10), file("c.ogg", 10)),
            set(), null, null, null, 0L, relations);
        assertEquals(LocalTrackStatus.State.READY, rows.get(0).state);
        assertEquals(LocalTrackStatus.State.READY, rows.get(1).state);
        assertEquals(LocalTrackStatus.State.READY, rows.get(2).state);
    }

    private static final String SERVER = "mp/a.example/25565";

    private static LocalAudioIndex.Relation relationOfNeedRename(LocalAudioIndex index,
            String name, String reason, String otherName) {
        assertTrue(index.markNeedRename(SERVER, name, reason, otherName));
        return index.relation(SERVER, name);
    }

    private static Map<String, LocalAudioIndex.Relation> single(String name,
            LocalAudioIndex.Relation relation) {
        Map<String, LocalAudioIndex.Relation> map = new HashMap<String, LocalAudioIndex.Relation>();
        map.put(name, relation);
        return map;
    }

    private static TrackId sha(String seed) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-1");
            return TrackId.fromDigest(digest.digest(seed.getBytes(
                java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
