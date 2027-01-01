package com.ginka.explainstone.logic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「本机这一首能不能传、传到哪一步了」——纯逻辑，不碰渲染，**也不碰磁盘**。
 *
 * <p>输入是 {@link LocalFile} 快照（由 {@code LocalMusicIndex} 在后台扫好），所以这里只做判断：
 * 不 {@code isFile()}、不 {@code length()}。上传界面每 0.5 秒重建一次，这条路径上不该有任何系统调用。
 *
 * <p>八态就是界面上那八个词（前七态用于投放口的行，第八态只来自 {@code rejected/}）：
 * <ul>
 *   <li>{@link State#UPLOADED} 已上传：**服务端目录里已经有这个名字**（服务端权威，不猜内容）；</li>
 *   <li>{@link State#UPLOADING} 上传中：正在传的就是这一首；</li>
 *   <li>{@link State#RETRYING} 重传中：这一首此前失败过，现在又在传；</li>
 *   <li>{@link State#QUEUED} 等待上传：排在正在传的那首后面等着（**队列里可以有多首**）；</li>
 *   <li>{@link State#BLOCKED} 不可上传：名字不合规 / 空文件 / 超 32 MiB（服务端必然拒收）；</li>
 *   <li>{@link State#NEED_RENAME} 需改名：当前服已记了同内容异名 / 同名异内容冲突
 *       （决策 AV），要改名或删除重复文件；</li>
 *   <li>{@link State#READY} 可上传：其余情况——点一下就开始传。</li>
 * </ul>
 *
 * <p>第八态 {@link State#REJECTED} 不属于投放口：它是 {@code rejected/} 里那些**已经被挪出去**的
 * 失败品，由 {@link #withRejected} 追加在列表尾部。它不可点、也不参与「全部上传」——只是让
 * "我拖进去的歌怎么不见了"有个看得见的下落。
 *
 * <p>为什么"已上传"默认只看名字：服务端的目录是按名字索引的；同名不同内容 / 同内容异名由
 * 本地索引（{@link LocalAudioIndex.Relation} 的 {@code need_rename} 结论）单独传入判断，
 * 冲突行显示「需改名」而不是「已上传」。界面在这里只需要回答"还要不要我传"，不重新算哈希、
 * 不和"服务端权威"的原则打架。
 */
public final class LocalTrackStatus {

    /** 与两端共用的同一个上限（{@link TransferLimits#MAX_TRACK_BYTES}），不再各写一份。 */
    public static final long MAX_BYTES = TransferLimits.MAX_TRACK_BYTES;

    public enum State {
        UPLOADED,
        UPLOADING,
        RETRYING,
        QUEUED,
        BLOCKED,
        /** 当前服已记下冲突（同内容异名 / 同名异内容），需改名后再传。 */
        NEED_RENAME,
        READY,
        /** 已经在 {@code rejected/} 里：被投放口挪出来的失败品，或下架后剩下的实体。 */
        REJECTED
    }

    /** 一行：名字、字节数、状态、状态原因（BLOCKED 时是 {@code not_ogg}/{@code bad_name}/{@code empty}/{@code too_large}；
     * REJECTED 时是 {@code not_ogg}/{@code empty}/{@code too_large}/{@code detached}；
     * NEED_RENAME 时是 {@code duplicate_other_name}/{@code name_taken}）。 */
    public static final class Row {

        public final String name;
        public final long size;
        public final State state;
        public final String reason;
        /** NEED_RENAME 且原因为 {@code duplicate_other_name} 时是服务端现有名字；其余为空串。 */
        public final String otherName;

        Row(String name, long size, State state, String reason) {
            this(name, size, state, reason, "");
        }

        Row(String name, long size, State state, String reason, String otherName) {
            this.name = name;
            this.size = size;
            this.state = state;
            this.reason = reason;
            this.otherName = otherName == null ? "" : otherName;
        }

        /** 这一行能不能点（只有可上传的能点）。 */
        public boolean actionable() {
            return state == State.READY;
        }
    }

    private LocalTrackStatus() {
    }

    /**
     * 把本机目录的文件快照分成逐行状态（按协议上限 {@link #MAX_BYTES} 判"超限"）。
     *
     * @param files        本机 {@code music/} 的文件快照（可含非 .ogg，会被判 BLOCKED）
     * @param serverNames  服务端音频文件列表里的名字（{@code null} 视为"还不知道"，一律不判已上传）
     * @param uploadingName 正在上传的名字，没有就传 {@code null}
     * @param queuedNames  排队中的名字（**可能有多首**，顺序就是轮到的顺序），没有就传 {@code null}
     * @param failedNames  本次会话里失败过的名字（用来区分"上传中"与"重传中"）
     */
    public static List<Row> build(List<LocalFile> files, Set<String> serverNames,
                                  String uploadingName, Set<String> queuedNames,
                                  Set<String> failedNames) {
        return build(files, serverNames, uploadingName, queuedNames, failedNames, MAX_BYTES);
    }

    /**
     * 同上，但"超限"按**本服实际的单文件上限**判。
     *
     * <p>为什么要这个重载：单文件上限 = {@code min(32 MiB, 投放口总上限)}，服主把总上限
     * 设成 8 MiB 时，10 MiB 的文件按 32 MiB 判是「可上传」，点下去才被服务端拒——界面的判断
     * 与服务的结论不一致，玩家只会觉得"它明明让我传"。
     *
     * @param limitBytes 本服单文件上限（字节）；{@code <= 0} 时回落到 {@link #MAX_BYTES}
     */
    public static List<Row> build(List<LocalFile> files, Set<String> serverNames,
                                  String uploadingName, Set<String> queuedNames,
                                  Set<String> failedNames, long limitBytes) {
        return build(files, serverNames, uploadingName, queuedNames, failedNames, limitBytes, null);
    }

    /**
     * 同上，并带上当前服对每个名字的关系结论（{@code relations} 可空）。
     *
     * <p>只认 {@link LocalAudioIndex.State#NEED_RENAME}：冲突优先于「服务端目录里有同名」，
     * 否则同名异内容会被错显示成「已上传」。没有关系时与七态判定完全一致。
     *
     * @param relations 名字 → 本地索引关系（由 {@code LocalMusicIndex.relationOf} 取当前作用域快照）
     */
    public static List<Row> build(List<LocalFile> files, Set<String> serverNames,
                                  String uploadingName, Set<String> queuedNames,
                                  Set<String> failedNames, long limitBytes,
                                  Map<String, LocalAudioIndex.Relation> relations) {
        if (files == null || files.isEmpty()) {
            return Collections.emptyList();
        }
        long limit = limitBytes > 0L ? limitBytes : MAX_BYTES;
        List<Row> rows = new ArrayList<Row>(files.size());
        for (LocalFile file : files) {
            if (file == null) {
                continue;
            }
            String raw = file.name();
            long size = file.sizeBytes();
            if (raw == null || !raw.toLowerCase(java.util.Locale.ROOT).endsWith(".ogg")) {
                rows.add(new Row(raw == null ? "?" : raw, size, State.BLOCKED, "not_ogg"));
                continue;
            }
            String name = TrackNames.sanitize(raw);
            if (name == null || !name.equals(raw)) {
                // 原名带首尾空白等：服务端 validName 要求 sanitize(name)==name，必须按原名阻断
                // （AUD-L-2），不能 trim 后判 READY——点击按 trim 名找文件 not_found、自动上传被拒。
                rows.add(new Row(raw, size, State.BLOCKED, "bad_name"));
                continue;
            }
            if (size <= 0L) {
                rows.add(new Row(name, size, State.BLOCKED, "empty"));
                continue;
            }
            if (size > limit) {
                rows.add(new Row(name, size, State.BLOCKED, "too_large"));
                continue;
            }
            LocalAudioIndex.Relation relation = relations == null ? null : relations.get(name);
            if (relation != null && relation.state() == LocalAudioIndex.State.NEED_RENAME) {
                rows.add(new Row(name, size, State.NEED_RENAME, relation.reason(),
                    relation.otherName()));
                continue;
            }
            if (serverNames != null && serverNames.contains(name)) {
                rows.add(new Row(name, size, State.UPLOADED, null));
                continue;
            }
            if (name.equals(uploadingName)) {
                boolean retry = failedNames != null && failedNames.contains(name);
                rows.add(new Row(name, size, retry ? State.RETRYING : State.UPLOADING, null));
                continue;
            }
            // 排队中的那几首：不点也不该显示成"可上传"，否则玩家以为它还没被受理
            if (queuedNames != null && queuedNames.contains(name)) {
                rows.add(new Row(name, size, State.QUEUED, null));
                continue;
            }
            rows.add(new Row(name, size, State.READY, null));
        }
        return rows;
    }

    /**
     * 把 {@code rejected/} 里那几份接在投放口的行**后面**。
     *
     * <p>不混排：这一格里的东西**传不了**，混进去会让"哪几首能传"只能靠颜色分辨；接在尾部是
     * 一段独立的下落说明，「全部上传」也永远碰不到它们。
     *
     * <p>原因在这里推而不是落清单：{@code DropStore} 挪文件时只写日志，而界面要回答的那句恰好
     * 能从"名字 + 体积"重算（判据与投放口同源）；推不出的一律 {@code detached}——确实在那一格里，
     * 但不在曲库里了（下架残留，或管理员手动挪进去的）。
     *
     * @param rows   投放口那几行（{@code null} 视为空）
     * @param files  拒收区快照（{@code null} 视为空）
     * @param limitBytes 本服单文件上限；{@code <= 0} 回落到 {@link #MAX_BYTES}
     */
    public static List<Row> withRejected(List<Row> rows, List<LocalFile> files, long limitBytes) {
        List<Row> out = new ArrayList<Row>(rows == null ? 0 : rows.size());
        if (rows != null) {
            out.addAll(rows);
        }
        if (files == null || files.isEmpty()) {
            return out;
        }
        long limit = limitBytes > 0L ? limitBytes : MAX_BYTES;
        for (LocalFile file : files) {
            if (file == null) {
                continue;
            }
            // 名字照抄磁盘上的那个：这一行点到的作用是"让你在 rejected/ 里找得到它"，
            // sanitize 之后反而对不上文件夹里看到的名字
            String raw = file.name() == null ? "?" : file.name();
            out.add(new Row(raw, file.sizeBytes(), State.REJECTED,
                rejectReason(raw, file.sizeBytes(), limit)));
        }
        return out;
    }

    /** 从"名字 + 体积"反推它当初为什么被挪出去；判不出原因就是 {@code detached}。 */
    private static String rejectReason(String name, long size, long limit) {
        if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".ogg")) {
            return "not_ogg";
        }
        if (size <= 0L) {
            return "empty";
        }
        if (size > limit) {
            return "too_large";
        }
        return "detached";
    }
}
