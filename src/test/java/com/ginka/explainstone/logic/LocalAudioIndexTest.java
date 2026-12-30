package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

import com.ginka.explainstone.media.TrackId;

/**
 * {@link LocalAudioIndex}：身份、哈希、按服关系、四态流转与容量截断的纯逻辑测试。
 *
 * <p>覆盖 U47-C4（换服只切账本，本地无 deleted）与 U47-C5 的逻辑层（DONE→pending→目录确认/冲突、
 * 删除镜像命中/恢复、失败原因与 retryable 对应），以及文件 4096 / 作用域 32 的边界。
 */
public class LocalAudioIndexTest {

    private static final String LOCAL = LocalServerKey.local();
    private static final String A = "mp/a.example/25565";
    private static final String B = "mp/b.example/25565";
    private static final String C = "mp/c.example/25565";

    private static TrackId sha(String seed) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-1");
            return TrackId.fromDigest(digest.digest(seed.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void observeFileReusesIdentityAndChangesClearHashAndRelations() {
        LocalAudioIndex index = new LocalAudioIndex();
        assertTrue(index.observeFile("a.ogg", 100L, 1000L));

        // 同一 (name, size, mtimeMs)：不重算、不动已有结论
        assertFalse(index.observeFile("a.ogg", 100L, 1000L));
        LocalAudioIndex.Identity identity = index.identity("a.ogg");
        assertNotNull(identity);
        assertEquals(100L, identity.sizeBytes());
        assertEquals(1000L, identity.modifiedMs());
        assertNull(identity.sha1());
        assertEquals("", identity.sha1Hex());

        TrackId id = sha("content-a");
        assertTrue(index.applyHash("a.ogg", 100L, 1000L, id));
        assertEquals(id, index.knownId("a.ogg", 100L, 1000L));
        assertNull(index.knownId("a.ogg", 101L, 1000L));
        assertNull(index.knownId("a.ogg", 100L, 1001L));
        assertTrue(index.markUploadFailure(A, "a.ogg", LocalAudioIndex.REASON_QUOTA_BYTES));
        assertNotNull(index.relation(A, "a.ogg"));

        // 体积变了：旧哈希与所有服的旧关系一起清掉
        assertTrue(index.observeFile("a.ogg", 101L, 1000L));
        assertFalse(index.identity("a.ogg").sha1Hex().length() > 0);
        assertNull(index.knownId("a.ogg", 101L, 1000L));
        assertNull(index.relation(A, "a.ogg"));

        // 哈希期间文件又变了：旧三元组的摘要回写被忽略
        assertFalse(index.applyHash("a.ogg", 100L, 1000L, id));
        assertNull(index.identity("a.ogg").sha1());
        assertTrue(index.applyHash("a.ogg", 101L, 1000L, id));

        // 只有 mtime 变了同样作废旧哈希
        assertTrue(index.observeFile("a.ogg", 101L, 1001L));
        assertNull(index.identity("a.ogg").sha1());

        // 负 mtime 按 0 归一化，查询与回写都按归一化后的值比较
        assertTrue(index.observeFile("b.ogg", 5L, -7L));
        assertEquals(0L, index.identity("b.ogg").modifiedMs());
        assertTrue(index.applyHash("b.ogg", 5L, -3L, id));
        assertEquals(id, index.knownId("b.ogg", 5L, 0L));
    }

    @Test
    public void applyHashBindsPreHashRelationAndNewHashClearsOldRelations() {
        LocalAudioIndex index = new LocalAudioIndex();
        index.observeFile("a.ogg", 10L, 100L);
        assertTrue(index.markUploadFailure(A, "a.ogg", LocalAudioIndex.REASON_NOT_OGG));
        assertNull(index.relation(A, "a.ogg").sha1());

        TrackId first = sha("first");
        assertTrue(index.applyHash("a.ogg", 10L, 100L, first));
        assertEquals(first, index.identity("a.ogg").sha1());
        assertEquals("首次算出时把旧关系绑到新哈希", first,
            index.relation(A, "a.ogg").sha1());
        assertEquals(LocalAudioIndex.State.UNSENT, index.relation(A, "a.ogg").state());
        assertEquals(LocalAudioIndex.REASON_NOT_OGG, index.relation(A, "a.ogg").reason());
        assertFalse(index.applyHash("a.ogg", 10L, 100L, first));

        TrackId second = sha("second");
        assertTrue(index.applyHash("a.ogg", 10L, 100L, second));
        assertNull("哈希换了，旧结论属于旧内容", index.relation(A, "a.ogg"));
        assertEquals(second, index.identity("a.ogg").sha1());

        assertTrue(index.markPending(A, "a.ogg"));
        assertTrue(index.invalidateHash("a.ogg"));
        assertNull(index.identity("a.ogg").sha1());
        assertNull(index.relation(A, "a.ogg"));
        assertFalse(index.invalidateHash("a.ogg"));
    }

    @Test
    public void removeFileDropsIdentityAndRelationsAcrossServers() {
        LocalAudioIndex index = new LocalAudioIndex();
        index.observeFile("a.ogg", 10L, 100L);
        TrackId id = sha("a");
        index.applyHash("a.ogg", 10L, 100L, id);
        assertTrue(index.markPending(A, "a.ogg"));
        assertTrue(index.markNeedRename(B, "a.ogg",
            LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, "other.ogg"));
        assertTrue(index.removeFile("a.ogg"));
        assertNull(index.identity("a.ogg"));
        assertTrue(index.files().isEmpty());
        assertTrue(index.servers().isEmpty());
        assertEquals(0, index.relationCount());
        assertNull(index.relation(A, "a.ogg"));
        assertNull(index.relation(B, "a.ogg"));
        assertFalse(index.removeFile("a.ogg"));
    }

    @Test
    public void copyIsAnIndependentSnapshot() {
        LocalAudioIndex index = new LocalAudioIndex();
        index.observeFile("a.ogg", 10L, 100L);
        TrackId id = sha("a");
        index.applyHash("a.ogg", 10L, 100L, id);
        index.markPending(A, "a.ogg");
        index.markUploadFailure(B, "a.ogg", LocalAudioIndex.REASON_IO_ERROR);

        LocalAudioIndex copy = index.copy();
        assertEquals(index.files(), copy.files());
        assertEquals(index.relations(), copy.relations());
        assertEquals(new ArrayList<String>(index.servers()),
            new ArrayList<String>(copy.servers()));

        // 改原表不影响快照；改快照也不影响原表
        assertTrue(index.removeRelation(B, "a.ogg"));
        assertTrue(index.observeFile("a.ogg", 11L, 101L));
        assertEquals(id, copy.identity("a.ogg").sha1());
        assertEquals(10L, copy.identity("a.ogg").sizeBytes());
        assertEquals(LocalAudioIndex.State.PENDING, copy.relation(A, "a.ogg").state());
        assertEquals(LocalAudioIndex.State.UNSENT, copy.relation(B, "a.ogg").state());

        assertTrue(copy.observeFile("b.ogg", 1L, 1L));
        assertNull(index.identity("b.ogg"));
    }

    @Test
    public void scopesAreIsolatedAndLocalNeverGetsDeleted() {
        LocalAudioIndex index = new LocalAudioIndex();
        index.observeFile("a.ogg", 10L, 100L);
        TrackId id = sha("a");
        index.applyHash("a.ogg", 10L, 100L, id);

        assertTrue(index.markDeleted(A, "a.ogg"));
        assertTrue(index.markPending(B, "a.ogg"));
        assertTrue(index.markUploadFailure(LOCAL, "a.ogg",
            LocalAudioIndex.REASON_QUOTA_TRACKS));

        LocalAudioIndex.Relation deleted = index.relation(A, "a.ogg");
        assertEquals(LocalAudioIndex.State.DELETED, deleted.state());
        assertEquals(LocalAudioIndex.REASON_DELETED_LEDGER, deleted.reason());
        assertFalse(deleted.retryable());
        assertEquals(id, deleted.sha1());
        assertEquals(LocalAudioIndex.State.PENDING, index.relation(B, "a.ogg").state());
        assertEquals(LocalAudioIndex.State.UNSENT, index.relation(LOCAL, "a.ogg").state());
        assertEquals(LocalAudioIndex.REASON_QUOTA_TRACKS, index.relation(LOCAL, "a.ogg").reason());
        assertNull("别服没有结论", index.relation(C, "a.ogg"));

        // 本地作用域永不写、也不认 deleted
        assertFalse(index.markDeleted(LOCAL, "a.ogg"));
        assertFalse(index.applyDeletedMirror(LOCAL, Collections.singleton(id)));
        assertEquals(LocalAudioIndex.State.UNSENT, index.relation(LOCAL, "a.ogg").state());

        // 删除镜像命中 B：B 变 deleted；A 已有 deleted 不动；本地不动
        Set<TrackId> hit = new HashSet<TrackId>(Arrays.asList(id));
        assertTrue(index.applyDeletedMirror(B, hit));
        assertEquals(LocalAudioIndex.State.DELETED, index.relation(B, "a.ogg").state());
        assertFalse("同一结论重复校准不算变化", index.applyDeletedMirror(B, hit));
        assertEquals(LocalAudioIndex.State.UNSENT, index.relation(LOCAL, "a.ogg").state());

        // 镜像更新后不再含该 sha1：A 的 deleted 回 unsent（空原因）；B 仍 deleted
        assertTrue(index.applyDeletedMirror(A, Collections.<TrackId>emptySet()));
        LocalAudioIndex.Relation restored = index.relation(A, "a.ogg");
        assertEquals(LocalAudioIndex.State.UNSENT, restored.state());
        assertEquals("", restored.reason());
        assertFalse(restored.retryable());
        assertEquals(LocalAudioIndex.State.DELETED, index.relation(B, "a.ogg").state());

        // 镜像里没有该 sha 时，其它状态（pending / need_rename）不被抹掉
        assertTrue(index.markPending(C, "a.ogg"));
        TrackId other = sha("other");
        assertFalse(index.applyDeletedMirror(C, Collections.singleton(other)));
        assertEquals(LocalAudioIndex.State.PENDING, index.relation(C, "a.ogg").state());
        assertFalse(index.applyDeletedMirror(C, null));
        assertEquals(LocalAudioIndex.State.PENDING, index.relation(C, "a.ogg").state());
    }

    @Test
    public void pendingAndCatalogReconcileTransitions() {
        LocalAudioIndex index = new LocalAudioIndex();
        index.observeFile("a.ogg", 10L, 100L);
        TrackId id = sha("a");
        index.applyHash("a.ogg", 10L, 100L, id);

        assertTrue(index.markPending(A, "a.ogg"));
        assertFalse(index.markPending(A, "a.ogg"));
        assertEquals(LocalAudioIndex.State.PENDING, index.relation(A, "a.ogg").state());

        // DONE -> pending -> 目录同名同 sha1：已登记，删关系
        assertTrue(index.reconcileCatalog(A, Collections.singletonMap("a.ogg", id), true));
        assertNull(index.relation(A, "a.ogg"));
        assertFalse(index.reconcileCatalog(A, Collections.singletonMap("a.ogg", id), true));

        // 同名异 sha1：name_taken
        TrackId otherContent = sha("other-content");
        assertTrue(index.reconcileCatalog(B,
            Collections.singletonMap("a.ogg", otherContent), true));
        LocalAudioIndex.Relation taken = index.relation(B, "a.ogg");
        assertEquals(LocalAudioIndex.State.NEED_RENAME, taken.state());
        assertEquals(LocalAudioIndex.REASON_NAME_TAKEN, taken.reason());
        assertFalse(taken.retryable());
        assertEquals("", taken.otherName());
        assertEquals(id, taken.sha1());

        // 同 sha1 异名：duplicate_other_name；多个别名取名字序最小者，结果确定
        Map<String, TrackId> aliases = new LinkedHashMap<String, TrackId>();
        aliases.put("z.ogg", id);
        aliases.put("m.ogg", id);
        assertTrue(index.reconcileCatalog(C, aliases, true));
        LocalAudioIndex.Relation duplicate = index.relation(C, "a.ogg");
        assertEquals(LocalAudioIndex.State.NEED_RENAME, duplicate.state());
        assertEquals(LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, duplicate.reason());
        assertEquals("m.ogg", duplicate.otherName());

        // pending 在目录答复里仍不存在：非刷新答复保持 pending，刷新答复回落 unsent
        String d = "mp/d.example/25565";
        assertTrue(index.markPending(d, "a.ogg"));
        assertFalse(index.reconcileCatalog(d, Collections.<String, TrackId>emptyMap(), false));
        assertEquals(LocalAudioIndex.State.PENDING, index.relation(d, "a.ogg").state());
        assertTrue(index.reconcileCatalog(d, Collections.<String, TrackId>emptyMap(), true));
        assertEquals(LocalAudioIndex.State.UNSENT, index.relation(d, "a.ogg").state());
        assertEquals("", index.relation(d, "a.ogg").reason());
        assertFalse(index.relation(d, "a.ogg").retryable());

        // deleted 由删除镜像负责，目录对账不擅自反转
        String e = "mp/e.example/25565";
        assertTrue(index.markDeleted(e, "a.ogg"));
        assertFalse(index.reconcileCatalog(e, Collections.<String, TrackId>emptyMap(), true));
        assertEquals(LocalAudioIndex.State.DELETED, index.relation(e, "a.ogg").state());

        // 从未有结论且目录里没有：显式记 unsent（从未失败）
        String f = "mp/f.example/25565";
        assertTrue(index.reconcileCatalog(f, Collections.<String, TrackId>emptyMap(), true));
        assertEquals(LocalAudioIndex.State.UNSENT, index.relation(f, "a.ogg").state());
        assertEquals("", index.relation(f, "a.ogg").reason());

        assertFalse(index.reconcileCatalog(A, null, true));
        assertFalse(index.reconcileCatalog("garbage", Collections.<String, TrackId>emptyMap(), true));
    }

    @Test
    public void preconditionsAndFailureReasonMapping() {
        LocalAudioIndex index = new LocalAudioIndex();
        index.observeFile("a.ogg", 10L, 100L);
        // 没有当前哈希不能记 pending / deleted
        assertFalse(index.markPending(A, "a.ogg"));
        assertFalse(index.markDeleted(A, "a.ogg"));
        assertFalse(index.markPending(A, "missing.ogg"));

        // need_rename 没有哈希也可记；otherName 超长截到 128 字符
        assertTrue(index.markNeedRename(A, "a.ogg",
            LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, "other.ogg"));
        LocalAudioIndex.Relation rename = index.relation(A, "a.ogg");
        assertEquals(LocalAudioIndex.State.NEED_RENAME, rename.state());
        assertEquals(LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, rename.reason());
        assertEquals("other.ogg", rename.otherName());
        assertFalse(rename.retryable());
        assertNull(rename.sha1());
        assertFalse(index.markNeedRename(A, "a.ogg", "bogus", ""));
        assertFalse(index.markNeedRename(A, "missing.ogg",
            LocalAudioIndex.REASON_NAME_TAKEN, ""));
        assertFalse(index.markNeedRename(A, "a.ogg", null, ""));

        char[] longOther = new char[200];
        Arrays.fill(longOther, 'x');
        assertTrue(index.markNeedRename(A, "a.ogg",
            LocalAudioIndex.REASON_NAME_TAKEN, new String(longOther)));
        assertEquals(LocalAudioIndex.MAX_OTHER_NAME_CHARS,
            index.relation(A, "a.ogg").otherName().length());

        TrackId id = sha("a");
        assertTrue(index.applyHash("a.ogg", 10L, 100L, id));

        String[] retryableReasons = {
            LocalAudioIndex.REASON_HASH_MISMATCH,
            LocalAudioIndex.REASON_SHORT,
            LocalAudioIndex.REASON_NO_SESSION,
            LocalAudioIndex.REASON_IO_ERROR,
            LocalAudioIndex.REASON_ABORTED,
            LocalAudioIndex.REASON_READ_FAILED
        };
        for (String reason : retryableReasons) {
            assertTrue(reason, index.markUploadFailure(A, "a.ogg", reason));
            LocalAudioIndex.Relation relation = index.relation(A, "a.ogg");
            assertEquals(LocalAudioIndex.State.UNSENT, relation.state());
            assertEquals(reason, relation.reason());
            assertTrue(reason, relation.retryable());
            assertTrue(reason, LocalAudioIndex.isRetryableFailure(reason));
            assertTrue(reason, LocalAudioIndex.autoAllowed(relation));
            assertEquals(id, relation.sha1());
            assertEquals("", relation.otherName());
            assertFalse("重复记同一失败不算变化", index.markUploadFailure(A, "a.ogg", reason));
        }

        String[] terminalReasons = {
            LocalAudioIndex.REASON_QUOTA_BYTES,
            LocalAudioIndex.REASON_QUOTA_TRACKS,
            LocalAudioIndex.REASON_STORE_FULL,
            LocalAudioIndex.REASON_TOO_LARGE,
            LocalAudioIndex.REASON_NOT_OGG,
            LocalAudioIndex.REASON_BAD_NAME,
            LocalAudioIndex.REASON_EMPTY
        };
        for (String reason : terminalReasons) {
            assertTrue(reason, index.markUploadFailure(A, "a.ogg", reason));
            LocalAudioIndex.Relation relation = index.relation(A, "a.ogg");
            assertEquals(LocalAudioIndex.State.UNSENT, relation.state());
            assertEquals(reason, relation.reason());
            assertFalse(reason, relation.retryable());
            assertFalse(reason, LocalAudioIndex.isRetryableFailure(reason));
            assertFalse(reason, LocalAudioIndex.autoAllowed(relation));
        }

        assertFalse(index.markUploadFailure(A, "a.ogg", ""));
        assertFalse(index.markUploadFailure(A, "a.ogg", LocalAudioIndex.REASON_NAME_TAKEN));
        assertFalse(index.markUploadFailure(A, "a.ogg", null));
        assertFalse(index.markUploadFailure(A, "missing.ogg",
            LocalAudioIndex.REASON_QUOTA_BYTES));
        assertEquals(LocalAudioIndex.REASON_EMPTY, index.relation(A, "a.ogg").reason());

        // 没有关系的文件（从未对账）允许自动上传；unsent 空原因同样允许
        assertTrue(LocalAudioIndex.autoAllowed(null));
        String g = "mp/g.example/25565";
        assertTrue(index.reconcileCatalog(g, Collections.<String, TrackId>emptyMap(), true));
        assertTrue(LocalAudioIndex.autoAllowed(index.relation(g, "a.ogg")));

        // 其余三态都不允许自动上传
        assertTrue(index.markPending(g, "a.ogg"));
        assertFalse(LocalAudioIndex.autoAllowed(index.relation(g, "a.ogg")));
        assertTrue(index.markNeedRename(g, "a.ogg",
            LocalAudioIndex.REASON_NAME_TAKEN, ""));
        assertFalse(LocalAudioIndex.autoAllowed(index.relation(g, "a.ogg")));
        assertTrue(index.markDeleted(g, "a.ogg"));
        assertFalse(LocalAudioIndex.autoAllowed(index.relation(g, "a.ogg")));

        // 注册成功即删关系
        assertTrue(index.markPending(g, "a.ogg"));
        assertTrue(index.markRegistered(g, "a.ogg"));
        assertNull(index.relation(g, "a.ogg"));
        assertFalse(index.markRegistered(g, "a.ogg"));
    }

    @Test
    public void fileCapKeepsLexicographicallyFirst4096() {
        LocalAudioIndex index = new LocalAudioIndex();
        for (int i = 0; i < LocalAudioIndex.MAX_FILES; i++) {
            String name = String.format(Locale.ROOT, "f%04d.ogg", Integer.valueOf(i));
            assertTrue(index.observeFile(name, 10L, 100L));
        }
        assertEquals(LocalAudioIndex.MAX_FILES, index.fileCount());

        // 已存在名字的更新不受容量影响
        assertTrue(index.observeFile("f0000.ogg", 11L, 101L));
        assertEquals(LocalAudioIndex.MAX_FILES, index.fileCount());

        // 给当前最大名字挂一条关系，再插入更靠前的新名字：最大名字及其关系被截掉
        assertTrue(index.markUploadFailure(A, "f4095.ogg",
            LocalAudioIndex.REASON_QUOTA_BYTES));
        assertTrue(index.observeFile("a.ogg", 1L, 1L));
        assertEquals(LocalAudioIndex.MAX_FILES, index.fileCount());
        assertNull(index.identity("f4095.ogg"));
        assertNull(index.relation(A, "f4095.ogg"));
        assertTrue(index.servers().isEmpty());
        assertNotNull(index.identity("a.ogg"));

        // 排在现存最大名字之后的新名字没有位置，直接忽略（不顶掉中间的条目）
        assertFalse(index.observeFile("z.ogg", 1L, 1L));
        assertNull(index.identity("z.ogg"));
        assertEquals(LocalAudioIndex.MAX_FILES, index.fileCount());
    }

    @Test
    public void scopeCapEvictsLeastRecentlyActiveAndTouchReorders() {
        LocalAudioIndex index = new LocalAudioIndex();
        index.observeFile("a.ogg", 10L, 100L);
        for (int i = 0; i < LocalAudioIndex.MAX_SCOPES; i++) {
            String server = "mp/s" + i + ".example/25565";
            assertTrue(index.markUploadFailure(server, "a.ogg",
                LocalAudioIndex.REASON_QUOTA_BYTES));
        }
        assertEquals(LocalAudioIndex.MAX_SCOPES, index.servers().size());
        List<String> before = new ArrayList<String>(index.servers());
        assertEquals("mp/s0.example/25565", before.get(0));
        assertEquals("mp/s31.example/25565", before.get(31));

        assertTrue(index.touchScope("mp/s0.example/25565"));
        List<String> touched = new ArrayList<String>(index.servers());
        assertEquals("mp/s1.example/25565", touched.get(0));
        assertEquals("mp/s0.example/25565", touched.get(31));
        assertFalse("不存在的作用域不建空壳", index.touchScope("mp/none.example/25565"));

        // 第 33 个作用域加入：淘汰最久未活动者 s1（不是刚 touch 过的 s0）
        String newServer = "mp/s32.example/25565";
        assertTrue(index.markUploadFailure(newServer, "a.ogg",
            LocalAudioIndex.REASON_QUOTA_BYTES));
        assertEquals(LocalAudioIndex.MAX_SCOPES, index.servers().size());
        assertNull(index.relation("mp/s1.example/25565", "a.ogg"));
        assertNotNull(index.relation("mp/s0.example/25565", "a.ogg"));
        assertNotNull(index.relation(newServer, "a.ogg"));
        List<String> afterEvict = new ArrayList<String>(index.servers());
        assertEquals(newServer, afterEvict.get(31));

        // 作用域空了就摘掉，不占名额
        assertTrue(index.removeRelation(newServer, "a.ogg"));
        assertEquals(LocalAudioIndex.MAX_SCOPES - 1, index.servers().size());
        assertFalse(index.touchScope(newServer));
    }

    @Test
    public void invalidNamesServersAndStatesAreRejected() {
        LocalAudioIndex index = new LocalAudioIndex();
        String backslash = "a" + Character.toString((char) 92) + "b.ogg";
        String control = "a" + Character.toString((char) 10) + "b.ogg";
        assertFalse(index.observeFile(null, 1L, 1L));
        assertFalse(index.observeFile("", 1L, 1L));
        assertFalse(index.observeFile(".", 1L, 1L));
        assertFalse(index.observeFile("..", 1L, 1L));
        assertFalse(index.observeFile("a/b.ogg", 1L, 1L));
        assertFalse(index.observeFile(backslash, 1L, 1L));
        assertFalse(index.observeFile(control, 1L, 1L));
        assertFalse(index.observeFile("a.ogg", -1L, 1L));
        assertEquals(0, index.fileCount());

        char[] max = new char[LocalAudioIndex.MAX_NAME_CHARS];
        Arrays.fill(max, 'a');
        assertTrue(index.observeFile(new String(max), 1L, 1L));
        char[] tooLong = new char[LocalAudioIndex.MAX_NAME_CHARS + 1];
        Arrays.fill(tooLong, 'a');
        assertFalse(index.observeFile(new String(tooLong), 1L, 1L));

        assertTrue(LocalAudioIndex.isValidServerKey(LOCAL));
        assertTrue(LocalAudioIndex.isValidServerKey("mp/example.com/25565"));
        assertFalse(LocalAudioIndex.isValidServerKey(null));
        assertFalse(LocalAudioIndex.isValidServerKey(""));
        assertFalse(LocalAudioIndex.isValidServerKey("x"));
        assertFalse(LocalAudioIndex.isValidServerKey("mp//25565"));
        assertFalse(LocalAudioIndex.isValidServerKey("mp/host/0"));
        assertFalse(LocalAudioIndex.isValidServerKey("mp/host/65536"));
        assertFalse(LocalAudioIndex.isValidServerKey("mp/host/abc"));
        assertFalse(LocalAudioIndex.isValidServerKey("mp/a/b/25565"));
        assertFalse(index.markUploadFailure("garbage", "a.ogg",
            LocalAudioIndex.REASON_QUOTA_BYTES));

        assertFalse(index.applyHash("a.ogg", 1L, 1L, null));
        assertFalse(index.applyHash("missing.ogg", 1L, 1L, sha("x")));

        assertEquals("unsent", LocalAudioIndex.State.UNSENT.token());
        assertEquals("pending", LocalAudioIndex.State.PENDING.token());
        assertEquals("need_rename", LocalAudioIndex.State.NEED_RENAME.token());
        assertEquals("deleted", LocalAudioIndex.State.DELETED.token());
        assertEquals(LocalAudioIndex.State.PENDING,
            LocalAudioIndex.State.parseOrNull("pending"));
        assertNull(LocalAudioIndex.State.parseOrNull("PENDING"));
        assertNull(LocalAudioIndex.State.parseOrNull(null));
    }
}
