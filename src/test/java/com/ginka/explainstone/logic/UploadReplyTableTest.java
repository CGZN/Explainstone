package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

import com.ginka.explainstone.net.PacketUploadReply;

/**
 * 决策 DX（N1）：上传回执 18 个码的纯表契约。
 *
 * <p>以前 Uploader.onReply 与 LocalMusicIndex.markUploadResult 各写一套完整 switch，
 * 新增码改漏一处只在运行时才暴露。现在两边都读 {@link UploadReplyTable}，这里逐码锁定：
 * 表项连续、码值与 PacketUploadReply 公开常量一一对应、索引落点与客户端动作符合历史映射、
 * 未知码回落 ABORTED（与旧 default 分支一致）。
 */
public class UploadReplyTableTest {

    @Test
    public void tableCoversEveryCodeContiguouslyAndOfReturnsSameRows() {
        UploadReplyTable.Reply[] all = UploadReplyTable.all();
        assertEquals(18, UploadReplyTable.CODE_COUNT);
        assertEquals(UploadReplyTable.CODE_COUNT, all.length);

        Set<String> names = new HashSet<String>();
        for (int code = 0; code < all.length; code++) {
            UploadReplyTable.Reply row = all[code];
            assertNotNull("码 " + code + " 没有表项", row);
            assertEquals("表项必须按码值排在数组里", code, row.code);
            assertNotNull(row.name);
            assertTrue("表项名称重复：" + row.name, names.add(row.name));
            assertNotNull(row.indexOutcome);
            assertNotNull("reason 不允许为 null（空串表示没有）", row.reason);
            assertNotNull(row.uiAction);
            assertNotNull("messageKey 不允许为 null（空串表示没有）", row.messageKey);
            assertNotNull(row.argKind);
            assertNotNull(row.serverUsage);
            assertSame("of(code) 必须返回表内同一行", row, UploadReplyTable.of(code));
        }
        assertEquals(UploadReplyTable.CODE_COUNT, names.size());
    }

    @Test
    public void packetUploadReplyConstantsAliasTableNamesAndValues() throws Exception {
        int count = 0;
        Set<String> names = new HashSet<String>();
        for (Field field : PacketUploadReply.class.getFields()) {
            if (field.getType() != byte.class || !Modifier.isStatic(field.getModifiers())
                || !Modifier.isFinal(field.getModifiers())) {
                continue;
            }
            count++;
            byte value = field.getByte(null);
            assertTrue("PacketUploadReply." + field.getName() + " 越界：" + value,
                value >= 0 && value < UploadReplyTable.CODE_COUNT);
            assertTrue("PacketUploadReply 常量名重复：" + field.getName(), names.add(field.getName()));
            UploadReplyTable.Reply row = UploadReplyTable.of(value);
            assertEquals("常量名必须与表项名一致：" + field.getName(), field.getName(), row.name);
            assertEquals("常量值必须与表项码一致：" + field.getName(), value, row.code);
        }
        assertEquals("PacketUploadReply 应保留 18 个公开回执码常量", 18, count);
        assertEquals(18, names.size());
    }

    @Test
    public void unknownCodesFallBackToAbortedLikeOldDefaultBranch() {
        UploadReplyTable.Reply aborted = UploadReplyTable.of(UploadReplyTable.ABORTED);
        assertEquals(UploadReplyTable.ABORTED, aborted.code);
        assertEquals(UploadReplyTable.IndexOutcome.FAILURE, aborted.indexOutcome);
        assertEquals(LocalAudioIndex.REASON_ABORTED, aborted.reason);
        assertEquals(UploadReplyTable.UiAction.FAIL, aborted.uiAction);
        assertEquals("msg.explainstone.upload.aborted", aborted.messageKey);

        int[] unknown = {-1, 18, 99, Integer.MIN_VALUE, Integer.MAX_VALUE};
        for (int code : unknown) {
            assertSame("未知码 " + code + " 必须回落 ABORTED", aborted, UploadReplyTable.of(code));
        }
    }

    @Test
    public void everyRowMatchesHistoricOutcomeActionAndMessageKey() {
        assertRow(UploadReplyTable.ACCEPT, UploadReplyTable.IndexOutcome.NONE,
            UploadReplyTable.UiAction.START_SENDING, "", UploadReplyTable.ArgKind.NONE);
        assertRow(UploadReplyTable.DONE, UploadReplyTable.IndexOutcome.PENDING,
            UploadReplyTable.UiAction.FINISH, "", UploadReplyTable.ArgKind.NONE);
        assertRow(UploadReplyTable.DUPLICATE, UploadReplyTable.IndexOutcome.REGISTERED,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.duplicate",
            UploadReplyTable.ArgKind.TEXT);
        assertRow(UploadReplyTable.DUPLICATE_OTHER_NAME, UploadReplyTable.IndexOutcome.NEED_RENAME_OTHER,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.duplicate_other",
            UploadReplyTable.ArgKind.TEXT);
        assertRow(UploadReplyTable.NAME_TAKEN, UploadReplyTable.IndexOutcome.NEED_RENAME_TAKEN,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.name_taken",
            UploadReplyTable.ArgKind.TEXT);
        assertRow(UploadReplyTable.TOO_LARGE, UploadReplyTable.IndexOutcome.FAILURE,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.too_large",
            UploadReplyTable.ArgKind.NAME_AND_FIRST_MIB);
        assertRow(UploadReplyTable.EMPTY, UploadReplyTable.IndexOutcome.FAILURE,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.empty",
            UploadReplyTable.ArgKind.NAME);
        assertRow(UploadReplyTable.QUOTA_BYTES, UploadReplyTable.IndexOutcome.FAILURE,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.quota_bytes",
            UploadReplyTable.ArgKind.MIB_PAIR);
        assertRow(UploadReplyTable.QUOTA_TRACKS, UploadReplyTable.IndexOutcome.FAILURE,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.quota_tracks",
            UploadReplyTable.ArgKind.NUMBER_PAIR);
        assertRow(UploadReplyTable.BAD_NAME, UploadReplyTable.IndexOutcome.FAILURE,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.bad_name",
            UploadReplyTable.ArgKind.NAME);
        assertRow(UploadReplyTable.HASH_MISMATCH, UploadReplyTable.IndexOutcome.FAILURE_REHASH,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.hash_mismatch",
            UploadReplyTable.ArgKind.NONE);
        assertRow(UploadReplyTable.SHORT, UploadReplyTable.IndexOutcome.FAILURE,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.short",
            UploadReplyTable.ArgKind.NUMBER_PAIR);
        assertRow(UploadReplyTable.NO_SESSION, UploadReplyTable.IndexOutcome.FAILURE,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.no_session",
            UploadReplyTable.ArgKind.NONE);
        assertRow(UploadReplyTable.IO_ERROR, UploadReplyTable.IndexOutcome.FAILURE,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.io_error",
            UploadReplyTable.ArgKind.NONE);
        assertRow(UploadReplyTable.ABORTED, UploadReplyTable.IndexOutcome.FAILURE,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.aborted",
            UploadReplyTable.ArgKind.TEXT);
        assertRow(UploadReplyTable.NOT_OGG, UploadReplyTable.IndexOutcome.FAILURE,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.not_ogg",
            UploadReplyTable.ArgKind.NAME);
        assertRow(UploadReplyTable.NEED_CONFIRM, UploadReplyTable.IndexOutcome.DELETED,
            UploadReplyTable.UiAction.ASK_CONFIRM, "", UploadReplyTable.ArgKind.NONE);
        assertRow(UploadReplyTable.STORE_FULL, UploadReplyTable.IndexOutcome.FAILURE,
            UploadReplyTable.UiAction.FAIL, "msg.explainstone.upload.store_full",
            UploadReplyTable.ArgKind.MIB_PAIR);
    }

    @Test
    public void reasonsArePinnedToTheIndexOutcomeRows() {
        assertReason(UploadReplyTable.ACCEPT, "");
        assertReason(UploadReplyTable.DONE, "");
        assertReason(UploadReplyTable.DUPLICATE, "");
        assertReason(UploadReplyTable.DUPLICATE_OTHER_NAME, LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME);
        assertReason(UploadReplyTable.NAME_TAKEN, LocalAudioIndex.REASON_NAME_TAKEN);
        assertReason(UploadReplyTable.TOO_LARGE, LocalAudioIndex.REASON_TOO_LARGE);
        assertReason(UploadReplyTable.EMPTY, LocalAudioIndex.REASON_EMPTY);
        assertReason(UploadReplyTable.QUOTA_BYTES, LocalAudioIndex.REASON_QUOTA_BYTES);
        assertReason(UploadReplyTable.QUOTA_TRACKS, LocalAudioIndex.REASON_QUOTA_TRACKS);
        assertReason(UploadReplyTable.BAD_NAME, LocalAudioIndex.REASON_BAD_NAME);
        assertReason(UploadReplyTable.HASH_MISMATCH, LocalAudioIndex.REASON_HASH_MISMATCH);
        assertReason(UploadReplyTable.SHORT, LocalAudioIndex.REASON_SHORT);
        assertReason(UploadReplyTable.NO_SESSION, LocalAudioIndex.REASON_NO_SESSION);
        assertReason(UploadReplyTable.IO_ERROR, LocalAudioIndex.REASON_IO_ERROR);
        assertReason(UploadReplyTable.ABORTED, LocalAudioIndex.REASON_ABORTED);
        assertReason(UploadReplyTable.NOT_OGG, LocalAudioIndex.REASON_NOT_OGG);
        assertReason(UploadReplyTable.NEED_CONFIRM, "");
        assertReason(UploadReplyTable.STORE_FULL, LocalAudioIndex.REASON_STORE_FULL);
    }

    @Test
    public void sideEffectsAreOnlyEnabledWhereHistoricBranchesHadThem() {
        for (UploadReplyTable.Reply row : UploadReplyTable.all()) {
            boolean fail = row.uiAction == UploadReplyTable.UiAction.FAIL;
            boolean quotaBytes = row.code == UploadReplyTable.QUOTA_BYTES;
            boolean quotaTracks = row.code == UploadReplyTable.QUOTA_TRACKS;
            assertEquals("只有 TOO_LARGE 学习单文件上限",
                row.code == UploadReplyTable.TOO_LARGE, row.learnsLimit);
            UploadReplyTable.ServerUsage expectedUsage = quotaBytes
                ? UploadReplyTable.ServerUsage.BYTES
                : (quotaTracks ? UploadReplyTable.ServerUsage.TRACKS
                    : UploadReplyTable.ServerUsage.NONE);
            assertEquals("服务端用量回填只挂在两个配额码上：" + row.name, expectedUsage, row.serverUsage);
            assertEquals("失败后重排队列只挂在两个配额码上：" + row.name,
                quotaBytes || quotaTracks, row.prunesQueue);
            if (fail) {
                assertTrue("FAIL 行必须有上传提示键：" + row.name,
                    row.messageKey.startsWith("msg.explainstone.upload.")
                        && row.messageKey.length() > "msg.explainstone.upload.".length());
            } else {
                assertEquals("非 FAIL 行不带提示键：" + row.name, "", row.messageKey);
                assertEquals("非 FAIL 行不带参数形状：" + row.name,
                    UploadReplyTable.ArgKind.NONE, row.argKind);
                assertFalse("非 FAIL 行不该带副作用：" + row.name, row.learnsLimit);
                assertEquals(UploadReplyTable.ServerUsage.NONE, row.serverUsage);
                assertFalse(row.prunesQueue);
            }
            boolean needsReason = row.indexOutcome == UploadReplyTable.IndexOutcome.NEED_RENAME_OTHER
                || row.indexOutcome == UploadReplyTable.IndexOutcome.NEED_RENAME_TAKEN
                || row.indexOutcome == UploadReplyTable.IndexOutcome.FAILURE
                || row.indexOutcome == UploadReplyTable.IndexOutcome.FAILURE_REHASH;
            if (needsReason) {
                assertFalse("索引失败/改名行必须带原因码：" + row.name, row.reason.isEmpty());
            } else {
                assertEquals("其余行不带原因码：" + row.name, "", row.reason);
            }
        }
    }

    @Test
    public void allReturnsDefensiveCopy() {
        UploadReplyTable.Reply[] first = UploadReplyTable.all();
        first[0] = null;
        UploadReplyTable.Reply[] second = UploadReplyTable.all();
        assertNotNull("改返回值不得改坏表本身", second[0]);
        assertEquals(UploadReplyTable.ACCEPT, second[0].code);
    }

    private static void assertRow(byte code, UploadReplyTable.IndexOutcome outcome,
                                  UploadReplyTable.UiAction action, String messageKey,
                                  UploadReplyTable.ArgKind argKind) {
        UploadReplyTable.Reply row = UploadReplyTable.of(code);
        assertEquals("码 " + row.name + " 的索引落点", outcome, row.indexOutcome);
        assertEquals("码 " + row.name + " 的客户端动作", action, row.uiAction);
        assertEquals("码 " + row.name + " 的提示键", messageKey, row.messageKey);
        assertEquals("码 " + row.name + " 的参数形状", argKind, row.argKind);
    }

    private static void assertReason(byte code, String reason) {
        assertEquals("码 " + UploadReplyTable.of(code).name + " 的原因码", reason,
            UploadReplyTable.of(code).reason);
    }
}
