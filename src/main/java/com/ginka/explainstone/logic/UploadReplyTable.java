package com.ginka.explainstone.logic;

/**
 * 上传回执 18 个码的唯一纯表（决策 DX）：码值、本地音频索引落点与客户端提示口径都在这里。
 *
 * <p>为什么要有它：以前 {@code Uploader.onReply} 与 {@code LocalMusicIndex.markUploadResult}
 * 各维护一套完整的 switch，新增回执码要改两处、漏一处只在运行时才暴露。现在两边都按本表驱动：
 * 客户端按 {@link UiAction} / {@link ArgKind} / 提示键行动，本地索引按 {@link IndexOutcome} /
 * {@link Reply#reason} 落账；{@code logic/UploadReplyTableTest} 遍历全部码核对码值与表项一致，
 * {@code arch/UploadReplyGateTest} 钉住两边不再按码写 switch。
 *
 * <p>数值与 {@code net.PacketUploadReply} 的公开常量一一对应（那边只是本表常量的别名，
 * 供线格式与既有调用点使用）；未知码按 {@link #ABORTED} 处理，与旧 default 分支一致。
 */
public final class UploadReplyTable {

    /** 可以开始传片了。 */
    public static final byte ACCEPT = 0;
    /** 收尾成功，列表里已经有这条。 */
    public static final byte DONE = 1;
    /** 服务端已经有同样内容、同样名字：不重复收。 */
    public static final byte DUPLICATE = 2;
    /** 服务端已有同样内容、但名字是 text：不自动改名。 */
    public static final byte DUPLICATE_OTHER_NAME = 3;
    /** 名字已被另一份内容占用（text = 那个条目的 id 前 8 位）。 */
    public static final byte NAME_TAKEN = 4;
    /** 单文件超过上限（firstNumber = 上限字节）。 */
    public static final byte TOO_LARGE = 5;
    /** 空文件。 */
    public static final byte EMPTY = 6;
    /** 个人总量超配额（firstNumber = 已用 + 本次，secondNumber = 上限）。 */
    public static final byte QUOTA_BYTES = 7;
    /** 个人曲目数到顶（firstNumber = 已有数量，secondNumber = 上限）。 */
    public static final byte QUOTA_TRACKS = 8;
    /** 名字不合法（含路径分隔符、不是 .ogg）。 */
    public static final byte BAD_NAME = 9;
    /** 收齐了但摘要对不上（内容被改过 / 传输错位）。 */
    public static final byte HASH_MISMATCH = 10;
    /** 客户端说收尾，但服务端收到的字节数不够（firstNumber = 已收，secondNumber = 应有）。 */
    public static final byte SHORT = 11;
    /** 没有这个会话（超时、被新上传顶掉、服务端没收到 Query）。 */
    public static final byte NO_SESSION = 12;
    /** 服务端写盘失败。 */
    public static final byte IO_ERROR = 13;
    /** 其它中止（text = 原因，只进日志与提示）。 */
    public static final byte ABORTED = 14;
    /** 名字像 .ogg、内容不是真正的 Ogg（收齐后页结构认不出 Vorbis / Opus）。 */
    public static final byte NOT_OGG = 15;
    /** 这份内容在删除账本里，客户端还没确认（text = 服务端记的名字）。 */
    public static final byte NEED_CONFIRM = 16;
    /** 服务端的曲库满了（firstNumber = 已用 + 本次，secondNumber = 上限）。 */
    public static final byte STORE_FULL = 17;

    /** 表内码个数（0..17 连续）。 */
    public static final int CODE_COUNT = 18;

    /** 本地音频索引侧的落点。 */
    public enum IndexOutcome {
        /** ACCEPT：只是进入发片，不改结论。 */
        NONE,
        /** DONE：记 pending。 */
        PENDING,
        /** DUPLICATE：视为已登记并删关系。 */
        REGISTERED,
        /** 同内容异名：need_rename，otherName 记回执 text。 */
        NEED_RENAME_OTHER,
        /** 名字被占：need_rename，otherName 为空串。 */
        NEED_RENAME_TAKEN,
        /** 删除账本命中：deleted。 */
        DELETED,
        /** 终止 / 可重试失败：unsent + reason。 */
        FAILURE,
        /** HASH_MISMATCH：作废旧 sha1、记可重试失败并重排预哈希。 */
        FAILURE_REHASH
    }

    /** 客户端上传任务的下一步。 */
    public enum UiAction { START_SENDING, FINISH, ASK_CONFIRM, FAIL }

    /** 失败提示的参数形状（决定 Uploader 怎样填 GuiText.format）。 */
    public enum ArgKind { NONE, TEXT, NAME, NAME_AND_FIRST_MIB, MIB_PAIR, NUMBER_PAIR }

    /** 拒绝回执附带的服务端用量信息：要回填哪一个估计。 */
    public enum ServerUsage { NONE, BYTES, TRACKS }

    /** 表里的一行；所有字段不可变，供客户端与索引侧共用。 */
    public static final class Reply {

        public final byte code;
        public final String name;
        public final IndexOutcome indexOutcome;
        /** 索引原因码（need_rename / failed 行必填，其余为空串）。 */
        public final String reason;
        public final UiAction uiAction;
        /** 失败提示的本地化键（仅 FAIL 行非空）。 */
        public final String messageKey;
        public final ArgKind argKind;
        /** TOO_LARGE：回执 firstNumber 是服务端单文件上限，客户端要记住。 */
        public final boolean learnsLimit;
        /** QUOTA_BYTES / QUOTA_TRACKS：按 firstNumber 回填本会话用量估计。 */
        public final ServerUsage serverUsage;
        /** QUOTA_BYTES / QUOTA_TRACKS：失败后立刻按新用量重排队列。 */
        public final boolean prunesQueue;

        Reply(byte code, String name, IndexOutcome indexOutcome, String reason,
              UiAction uiAction, String messageKey, ArgKind argKind,
              boolean learnsLimit, ServerUsage serverUsage, boolean prunesQueue) {
            this.code = code;
            this.name = name;
            this.indexOutcome = indexOutcome;
            this.reason = reason;
            this.uiAction = uiAction;
            this.messageKey = messageKey;
            this.argKind = argKind;
            this.learnsLimit = learnsLimit;
            this.serverUsage = serverUsage;
            this.prunesQueue = prunesQueue;
        }
    }

    private static final Reply[] ALL = {
        new Reply(ACCEPT, "ACCEPT", IndexOutcome.NONE, "",
            UiAction.START_SENDING, "", ArgKind.NONE, false, ServerUsage.NONE, false),
        new Reply(DONE, "DONE", IndexOutcome.PENDING, "",
            UiAction.FINISH, "", ArgKind.NONE, false, ServerUsage.NONE, false),
        new Reply(DUPLICATE, "DUPLICATE", IndexOutcome.REGISTERED, "",
            UiAction.FAIL, "msg.explainstone.upload.duplicate", ArgKind.TEXT,
            false, ServerUsage.NONE, false),
        new Reply(DUPLICATE_OTHER_NAME, "DUPLICATE_OTHER_NAME", IndexOutcome.NEED_RENAME_OTHER,
            LocalAudioIndex.REASON_DUPLICATE_OTHER_NAME, UiAction.FAIL,
            "msg.explainstone.upload.duplicate_other", ArgKind.TEXT,
            false, ServerUsage.NONE, false),
        new Reply(NAME_TAKEN, "NAME_TAKEN", IndexOutcome.NEED_RENAME_TAKEN,
            LocalAudioIndex.REASON_NAME_TAKEN, UiAction.FAIL,
            "msg.explainstone.upload.name_taken", ArgKind.TEXT,
            false, ServerUsage.NONE, false),
        new Reply(TOO_LARGE, "TOO_LARGE", IndexOutcome.FAILURE, LocalAudioIndex.REASON_TOO_LARGE,
            UiAction.FAIL, "msg.explainstone.upload.too_large", ArgKind.NAME_AND_FIRST_MIB,
            true, ServerUsage.NONE, false),
        new Reply(EMPTY, "EMPTY", IndexOutcome.FAILURE, LocalAudioIndex.REASON_EMPTY,
            UiAction.FAIL, "msg.explainstone.upload.empty", ArgKind.NAME,
            false, ServerUsage.NONE, false),
        new Reply(QUOTA_BYTES, "QUOTA_BYTES", IndexOutcome.FAILURE, LocalAudioIndex.REASON_QUOTA_BYTES,
            UiAction.FAIL, "msg.explainstone.upload.quota_bytes", ArgKind.MIB_PAIR,
            false, ServerUsage.BYTES, true),
        new Reply(QUOTA_TRACKS, "QUOTA_TRACKS", IndexOutcome.FAILURE, LocalAudioIndex.REASON_QUOTA_TRACKS,
            UiAction.FAIL, "msg.explainstone.upload.quota_tracks", ArgKind.NUMBER_PAIR,
            false, ServerUsage.TRACKS, true),
        new Reply(BAD_NAME, "BAD_NAME", IndexOutcome.FAILURE, LocalAudioIndex.REASON_BAD_NAME,
            UiAction.FAIL, "msg.explainstone.upload.bad_name", ArgKind.NAME,
            false, ServerUsage.NONE, false),
        new Reply(HASH_MISMATCH, "HASH_MISMATCH", IndexOutcome.FAILURE_REHASH,
            LocalAudioIndex.REASON_HASH_MISMATCH, UiAction.FAIL,
            "msg.explainstone.upload.hash_mismatch", ArgKind.NONE,
            false, ServerUsage.NONE, false),
        new Reply(SHORT, "SHORT", IndexOutcome.FAILURE, LocalAudioIndex.REASON_SHORT,
            UiAction.FAIL, "msg.explainstone.upload.short", ArgKind.NUMBER_PAIR,
            false, ServerUsage.NONE, false),
        new Reply(NO_SESSION, "NO_SESSION", IndexOutcome.FAILURE, LocalAudioIndex.REASON_NO_SESSION,
            UiAction.FAIL, "msg.explainstone.upload.no_session", ArgKind.NONE,
            false, ServerUsage.NONE, false),
        new Reply(IO_ERROR, "IO_ERROR", IndexOutcome.FAILURE, LocalAudioIndex.REASON_IO_ERROR,
            UiAction.FAIL, "msg.explainstone.upload.io_error", ArgKind.NONE,
            false, ServerUsage.NONE, false),
        new Reply(ABORTED, "ABORTED", IndexOutcome.FAILURE, LocalAudioIndex.REASON_ABORTED,
            UiAction.FAIL, "msg.explainstone.upload.aborted", ArgKind.TEXT,
            false, ServerUsage.NONE, false),
        new Reply(NOT_OGG, "NOT_OGG", IndexOutcome.FAILURE, LocalAudioIndex.REASON_NOT_OGG,
            UiAction.FAIL, "msg.explainstone.upload.not_ogg", ArgKind.NAME,
            false, ServerUsage.NONE, false),
        new Reply(NEED_CONFIRM, "NEED_CONFIRM", IndexOutcome.DELETED, "",
            UiAction.ASK_CONFIRM, "", ArgKind.NONE, false, ServerUsage.NONE, false),
        new Reply(STORE_FULL, "STORE_FULL", IndexOutcome.FAILURE, LocalAudioIndex.REASON_STORE_FULL,
            UiAction.FAIL, "msg.explainstone.upload.store_full", ArgKind.MIB_PAIR,
            false, ServerUsage.NONE, false)
    };

    private static final Reply[] BY_CODE = buildByCode();

    private UploadReplyTable() {
    }

    /** 按码取表项；未知码与旧 default 分支一致，回落到 ABORTED。 */
    public static Reply of(int code) {
        if (code < 0 || code >= BY_CODE.length) {
            return BY_CODE[ABORTED];
        }
        Reply reply = BY_CODE[code];
        return reply == null ? BY_CODE[ABORTED] : reply;
    }

    /** 全部表项（按码值 0..17 排；返回副本，防调用方改表）。 */
    public static Reply[] all() {
        return ALL.clone();
    }

    private static Reply[] buildByCode() {
        Reply[] byCode = new Reply[CODE_COUNT];
        for (int i = 0; i < ALL.length; i++) {
            Reply reply = ALL[i];
            if (reply == null || reply.code < 0 || reply.code >= CODE_COUNT) {
                throw new IllegalStateException("upload reply table code out of range");
            }
            if (byCode[reply.code] != null) {
                throw new IllegalStateException("upload reply table duplicate code=" + reply.code);
            }
            byCode[reply.code] = reply;
        }
        for (int code = 0; code < byCode.length; code++) {
            if (byCode[code] == null) {
                throw new IllegalStateException("upload reply table missing code=" + code);
            }
        }
        return byCode;
    }
}
