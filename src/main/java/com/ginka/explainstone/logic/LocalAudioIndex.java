package com.ginka.explainstone.logic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import com.ginka.explainstone.media.TrackId;

/**
 * 本地音频索引的纯逻辑模型（决策 DO）：全局文件身份 + 按服务器分组的上传结论。
 *
 * <p><b>为什么身份与关系分开</b>：同一个本机文件（名字、体积、修改时间、sha1）对所有服务器都是同一份内容；
 * 但它在一台服务器上可能已删、在另一台上从未上传。身份全局只存一份，结论按作用域键（见
 * {@link LocalServerKey}）分账，切服不会把另一台的结论带过去。
 *
 * <p><b>已登记不另占一态</b>：服务端目录确认“同名同 sha1”后直接删掉该服的关系；没有关系即表示
 * “这服没有关于它的未决结论”。四个状态只描述未登记时的结论：
 * <ul>
 *   <li>{@link State#UNSENT}：未上传；{@code reason} 为空 = 从未失败，否则是上传失败原因；</li>
 *   <li>{@link State#PENDING}：已传完，等目录刷新认下；</li>
 *   <li>{@link State#NEED_RENAME}：服务端冲突，须改名；</li>
 *   <li>{@link State#DELETED}：服务端删除账本命中；<b>本地作用域永远没有这一态</b>。</li>
 * </ul>
 *
 * <p><b>绑定不变量</b>：关系行里的 sha1 必须与当前文件身份的 sha1 一致；身份还没算出哈希时关系里的
 * sha1 为空，等哈希算出来后把旧关系绑到新哈希上。文件改名、大小或修改时间变化会清掉 sha1 与所有服
 * 的旧关系——旧结论属于旧文件。本类只做内存操作，不碰磁盘、不引用任何 Minecraft 类型。
 */
public final class LocalAudioIndex {

    /** 文件身份上限；超出按名字序截断（名字大的先丢），不动磁盘文件。 */
    public static final int MAX_FILES = 4096;

    /** 服务器作用域上限；超出淘汰最久未活动者（按作用域迭代顺序近似）。 */
    public static final int MAX_SCOPES = 32;

    /** 单层相对文件名长度上限（DO ⑥：1..255 字符）。 */
    public static final int MAX_NAME_CHARS = 255;

    /** 服务端作用域键长度上限（本地键与远端 mp/host/port 键都受它约束）。 */
    public static final int MAX_SERVER_CHARS = 512;

    /** 关系原因码长度上限。 */
    public static final int MAX_REASON_CHARS = 64;

    /** {@code otherName} 长度上限。 */
    public static final int MAX_OTHER_NAME_CHARS = 128;

    public static final String REASON_DUPLICATE_OTHER_NAME = "duplicate_other_name";
    public static final String REASON_NAME_TAKEN = "name_taken";
    public static final String REASON_DELETED_LEDGER = "deleted_ledger";

    public static final String REASON_QUOTA_BYTES = "quota_bytes";
    public static final String REASON_QUOTA_TRACKS = "quota_tracks";
    public static final String REASON_STORE_FULL = "store_full";
    public static final String REASON_TOO_LARGE = "too_large";
    public static final String REASON_NOT_OGG = "not_ogg";
    public static final String REASON_BAD_NAME = "bad_name";
    public static final String REASON_EMPTY = "empty";
    public static final String REASON_HASH_MISMATCH = "hash_mismatch";
    public static final String REASON_SHORT = "short";
    public static final String REASON_NO_SESSION = "no_session";
    public static final String REASON_IO_ERROR = "io_error";
    public static final String REASON_ABORTED = "aborted";
    public static final String REASON_READ_FAILED = "read_failed";

    /** 上传失败原因全集；与 DO ④ 的词表逐项一致，顺序不重要。 */
    private static final Set<String> FAILURE_REASONS = failureReasons();

    /** 允许自动重试的失败原因；其余失败是终止结论，自动通道必须跳过。 */
    private static final Set<String> RETRYABLE_FAILURES = retryableFailures();

    private static Set<String> failureReasons() {
        Set<String> reasons = new HashSet<String>();
        reasons.add(REASON_QUOTA_BYTES);
        reasons.add(REASON_QUOTA_TRACKS);
        reasons.add(REASON_STORE_FULL);
        reasons.add(REASON_TOO_LARGE);
        reasons.add(REASON_NOT_OGG);
        reasons.add(REASON_BAD_NAME);
        reasons.add(REASON_EMPTY);
        reasons.add(REASON_HASH_MISMATCH);
        reasons.add(REASON_SHORT);
        reasons.add(REASON_NO_SESSION);
        reasons.add(REASON_IO_ERROR);
        reasons.add(REASON_ABORTED);
        reasons.add(REASON_READ_FAILED);
        return Collections.unmodifiableSet(reasons);
    }

    private static Set<String> retryableFailures() {
        Set<String> reasons = new HashSet<String>();
        reasons.add(REASON_HASH_MISMATCH);
        reasons.add(REASON_SHORT);
        reasons.add(REASON_NO_SESSION);
        reasons.add(REASON_IO_ERROR);
        reasons.add(REASON_ABORTED);
        reasons.add(REASON_READ_FAILED);
        return Collections.unmodifiableSet(reasons);
    }

    /** 关系四态；持久化词与 DO ④ 一致。 */
    public enum State {
        UNSENT("unsent"),
        PENDING("pending"),
        NEED_RENAME("need_rename"),
        DELETED("deleted");

        private final String token;

        State(String token) {
            this.token = token;
        }

        /** 落盘用的状态词。 */
        public String token() {
            return token;
        }

        /** 严格解析状态词；不认识返回 null（由调用方按坏行处理，不做拼写纠错）。 */
        public static State parseOrNull(String token) {
            if (token == null) {
                return null;
            }
            for (State state : values()) {
                if (state.token.equals(token)) {
                    return state;
                }
            }
            return null;
        }
    }

    /** 一个本机文件的全局身份。不可变；sha1 为 null 表示尚未算出或刚被作废。 */
    public static final class Identity {
        private final String name;
        private final long sizeBytes;
        private final long modifiedMs;
        private final TrackId sha1;

        private Identity(String name, long sizeBytes, long modifiedMs, TrackId sha1) {
            this.name = name;
            this.sizeBytes = sizeBytes;
            this.modifiedMs = modifiedMs;
            this.sha1 = sha1;
        }

        public String name() {
            return name;
        }

        public long sizeBytes() {
            return sizeBytes;
        }

        public long modifiedMs() {
            return modifiedMs;
        }

        public TrackId sha1() {
            return sha1;
        }

        /** 40 位小写十六进制；未算出时为空串（对应落盘格式的空串字段）。 */
        public String sha1Hex() {
            return sha1 == null ? "" : sha1.hex();
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof Identity)) {
                return false;
            }
            Identity that = (Identity) other;
            return sizeBytes == that.sizeBytes
                && modifiedMs == that.modifiedMs
                && name.equals(that.name)
                && Objects.equals(sha1, that.sha1);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, Long.valueOf(sizeBytes), Long.valueOf(modifiedMs), sha1);
        }

        @Override
        public String toString() {
            return "Identity{name=" + name + ", size=" + sizeBytes + ", mtimeMs=" + modifiedMs
                + ", sha1=" + sha1Hex() + "}";
        }
    }

    /**
     * 某台服务器对某个本机文件的结论。不可变；{@code server} 与 {@code name} 是键的冗余副本，
     * 方便快照与编码逐行读取。已登记不保留关系，所以这里只有四态。
     */
    public static final class Relation {
        private final String server;
        private final String name;
        private final TrackId sha1;
        private final State state;
        private final String reason;
        private final boolean retryable;
        private final String otherName;

        private Relation(String server, String name, TrackId sha1, State state,
                         String reason, boolean retryable, String otherName) {
            this.server = server;
            this.name = name;
            this.sha1 = sha1;
            this.state = state;
            this.reason = reason;
            this.retryable = retryable;
            this.otherName = otherName;
        }

        public String server() {
            return server;
        }

        public String name() {
            return name;
        }

        public TrackId sha1() {
            return sha1;
        }

        public String sha1Hex() {
            return sha1 == null ? "" : sha1.hex();
        }

        public State state() {
            return state;
        }

        public String reason() {
            return reason;
        }

        public boolean retryable() {
            return retryable;
        }

        public String otherName() {
            return otherName;
        }

        private Relation withSha1(TrackId nextSha1) {
            return new Relation(server, name, nextSha1, state, reason, retryable, otherName);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof Relation)) {
                return false;
            }
            Relation that = (Relation) other;
            return retryable == that.retryable
                && server.equals(that.server)
                && name.equals(that.name)
                && state == that.state
                && Objects.equals(sha1, that.sha1)
                && reason.equals(that.reason)
                && otherName.equals(that.otherName);
        }

        @Override
        public int hashCode() {
            return Objects.hash(server, name, sha1, state, reason, Boolean.valueOf(retryable), otherName);
        }

        @Override
        public String toString() {
            return "Relation{server=" + server + ", name=" + name + ", sha1=" + sha1Hex()
                + ", state=" + state.token + ", reason=" + reason + ", retryable=" + retryable
                + ", otherName=" + otherName + "}";
        }
    }

    /** 全局文件身份：按名字排序，便于截断与确定性编码。 */
    private final TreeMap<String, Identity> identities = new TreeMap<String, Identity>();

    /**
     * 作用域 → 名字 → 关系。外层用 LinkedHashMap：插入顺序即活动顺序，越靠后越新；
     * 内层按名字排序，保证同一份状态每次编码出来的字节一致。
     */
    private final LinkedHashMap<String, Map<String, Relation>> scopes =
        new LinkedHashMap<String, Map<String, Relation>>();

    // ------------------------------------------------------------------ 只读访问

    /** 全部文件身份的只读副本（按名字序）。 */
    public Map<String, Identity> files() {
        return Collections.unmodifiableMap(new TreeMap<String, Identity>(identities));
    }

    public Identity identity(String name) {
        if (name == null) {
            return null;
        }
        return identities.get(name);
    }

    /** 作用域键的只读副本，按最久未活动 → 最近活动排列。 */
    public Set<String> servers() {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(scopes.keySet()));
    }

    public Relation relation(String server, String name) {
        if (server == null || name == null) {
            return null;
        }
        Map<String, Relation> inner = scopes.get(server);
        return inner == null ? null : inner.get(name);
    }

    /** 某个作用域的全部关系只读副本（按名字序）；没有关系返回空表。 */
    public Map<String, Relation> relationsOf(String server) {
        if (server == null) {
            return Collections.emptyMap();
        }
        Map<String, Relation> inner = scopes.get(server);
        if (inner == null) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new TreeMap<String, Relation>(inner));
    }

    /** 全部关系的只读深副本，外层保持作用域活动顺序。 */
    public Map<String, Map<String, Relation>> relations() {
        Map<String, Map<String, Relation>> copy =
            new LinkedHashMap<String, Map<String, Relation>>();
        for (Map.Entry<String, Map<String, Relation>> entry : scopes.entrySet()) {
            copy.put(entry.getKey(),
                Collections.unmodifiableMap(new TreeMap<String, Relation>(entry.getValue())));
        }
        return Collections.unmodifiableMap(copy);
    }

    public int fileCount() {
        return identities.size();
    }

    public int relationCount() {
        int count = 0;
        for (Map<String, Relation> inner : scopes.values()) {
            count += inner.size();
        }
        return count;
    }

    /**
     * 拍一份独立的只读快照：身份与关系对象本身不可变，可以共享；两张表各复制一份，
     * 之后原对象怎么改都不会影响快照。用于主线程拍快照、后台线程编码写盘。
     */
    public LocalAudioIndex copy() {
        LocalAudioIndex copy = new LocalAudioIndex();
        copy.identities.putAll(identities);
        for (Map.Entry<String, Map<String, Relation>> entry : scopes.entrySet()) {
            copy.scopes.put(entry.getKey(),
                new TreeMap<String, Relation>(entry.getValue()));
        }
        return copy;
    }

    // ------------------------------------------------------------------ 身份与哈希

    /**
     * 对账一次目录扫描：登记新文件或更新变化过的文件。
     *
     * <p>同一 {@code (name, size, mtimeMs)} 视为没变，已有 sha1 与所有关系原样复用（重启不必重算）。
     * 体积或修改时间变了就清掉旧 sha1 与所有服务器上的旧关系。mtime 为负按 0 归一化。
     *
     * @return 索引真的变了才 true（被容量截断掉的新名字也算没变）
     */
    public boolean observeFile(String name, long sizeBytes, long modifiedMs) {
        if (!isValidName(name) || sizeBytes < 0L) {
            return false;
        }
        long mtime = modifiedMs < 0L ? 0L : modifiedMs;
        Identity existing = identities.get(name);
        if (existing != null) {
            if (existing.sizeBytes() == sizeBytes && existing.modifiedMs() == mtime) {
                return false;
            }
            identities.put(name, new Identity(name, sizeBytes, mtime, null));
            clearRelationsForName(name);
            return true;
        }
        if (identities.size() >= MAX_FILES) {
            if (identities.isEmpty()) {
                return false;
            }
            String last = identities.lastKey();
            // 按名字序截断：新名字排在现存最大名字之后就没有位置，不能把中间的条目顶掉
            if (name.compareTo(last) > 0) {
                return false;
            }
            identities.remove(last);
            clearRelationsForName(last);
        }
        identities.put(name, new Identity(name, sizeBytes, mtime, null));
        return true;
    }

    /**
     * 回写后台算出的 sha1。只有身份仍然存在且 {@code (size, mtimeMs)} 完全一致才接受
     * ——哈希期间文件被改动说明这份摘要是旧的，直接忽略。
     *
     * <p>首次算出时把该名字下尚未绑定哈希的关系绑到新哈希上（失败原因仍有效）；
     * 已有不同哈希时清掉所有旧关系（旧结论属于旧内容）。同一个哈希重复回写不算变化。
     */
    public boolean applyHash(String name, long sizeBytes, long modifiedMs, TrackId sha1) {
        if (!isValidName(name) || sizeBytes < 0L || sha1 == null) {
            return false;
        }
        long mtime = modifiedMs < 0L ? 0L : modifiedMs;
        Identity existing = identities.get(name);
        if (existing == null || existing.sizeBytes() != sizeBytes || existing.modifiedMs() != mtime) {
            return false;
        }
        TrackId oldSha1 = existing.sha1();
        if (sha1.equals(oldSha1)) {
            return false;
        }
        identities.put(name, new Identity(name, sizeBytes, mtime, sha1));
        if (oldSha1 != null) {
            clearRelationsForName(name);
        } else {
            bindRelationsToHash(name, sha1);
        }
        return true;
    }

    /** 作废一份已算出的哈希（如服务端回报 HASH_MISMATCH）；旧关系一并清掉等待重算。 */
    public boolean invalidateHash(String name) {
        if (!isValidName(name)) {
            return false;
        }
        Identity existing = identities.get(name);
        if (existing == null || existing.sha1() == null) {
            return false;
        }
        identities.put(name, new Identity(name, existing.sizeBytes(), existing.modifiedMs(), null));
        clearRelationsForName(name);
        return true;
    }

    /** 查询与当前磁盘三元组匹配的缓存 sha1；没算过或已变化返回 null。 */
    public TrackId knownId(String name, long sizeBytes, long modifiedMs) {
        if (!isValidName(name) || sizeBytes < 0L) {
            return null;
        }
        long mtime = modifiedMs < 0L ? 0L : modifiedMs;
        Identity existing = identities.get(name);
        if (existing == null || existing.sha1() == null
            || existing.sizeBytes() != sizeBytes || existing.modifiedMs() != mtime) {
            return null;
        }
        return existing.sha1();
    }

    /** 文件已从目录消失：身份与它在所有服务器上的关系一起摘掉。 */
    public boolean removeFile(String name) {
        if (!isValidName(name)) {
            return false;
        }
        if (identities.remove(name) == null) {
            return false;
        }
        clearRelationsForName(name);
        return true;
    }

    // ------------------------------------------------------------------ 作用域与关系流转

    /** 已有作用域标记为最近活动；空作用域不占位，返回 false。 */
    public boolean touchScope(String server) {
        if (!isValidServerKey(server)) {
            return false;
        }
        Map<String, Relation> inner = scopes.remove(server);
        if (inner == null) {
            return false;
        }
        scopes.put(server, inner);
        return true;
    }

    /** 上传完成（DONE）：记 pending 等目录刷新认下；没有当前哈希不能记。 */
    public boolean markPending(String server, String name) {
        if (!isValidServerKey(server) || !isValidName(name)) {
            return false;
        }
        Identity identity = identities.get(name);
        if (identity == null || identity.sha1() == null) {
            return false;
        }
        Relation next = new Relation(server, name, identity.sha1(), State.PENDING, "", false, "");
        return putRelation(server, name, next);
    }

    /**
     * 服务端冲突：记 need_rename。{@code reason} 只接受 duplicate_other_name / name_taken；
     * {@code otherName} 超长按 128 字符截断。没有哈希也可记（冲突按名字就已确定）。
     */
    public boolean markNeedRename(String server, String name, String reason, String otherName) {
        if (!isValidServerKey(server) || !isValidName(name)) {
            return false;
        }
        if (!REASON_DUPLICATE_OTHER_NAME.equals(reason) && !REASON_NAME_TAKEN.equals(reason)) {
            return false;
        }
        Identity identity = identities.get(name);
        if (identity == null) {
            return false;
        }
        String safeOther = otherName == null ? "" : otherName;
        if (safeOther.length() > MAX_OTHER_NAME_CHARS) {
            safeOther = safeOther.substring(0, MAX_OTHER_NAME_CHARS);
        }
        Relation next = new Relation(server, name, identity.sha1(), State.NEED_RENAME, reason,
            false, safeOther);
        return putRelation(server, name, next);
    }

    /**
     * 服务端删除账本命中：记 deleted。按内容哈希记账，所以必须已有 sha1；
     * 本地作用域永不写 deleted（本地游戏没有远端删除账本）。
     */
    public boolean markDeleted(String server, String name) {
        if (!isValidServerKey(server) || LocalServerKey.isLocal(server) || !isValidName(name)) {
            return false;
        }
        Identity identity = identities.get(name);
        if (identity == null || identity.sha1() == null) {
            return false;
        }
        Relation next = new Relation(server, name, identity.sha1(), State.DELETED,
            REASON_DELETED_LEDGER, false, "");
        return putRelation(server, name, next);
    }

    /** 上传失败：记 unsent 与原因；retryable 严格由原因码决定，不信任调用方另传。 */
    public boolean markUploadFailure(String server, String name, String reason) {
        if (!isValidServerKey(server) || !isValidName(name) || !isValidFailureReason(reason)) {
            return false;
        }
        Identity identity = identities.get(name);
        if (identity == null) {
            return false;
        }
        Relation next = new Relation(server, name, identity.sha1(), State.UNSENT, reason,
            isRetryableFailure(reason), "");
        return putRelation(server, name, next);
    }

    /** 目录已认下（同名同 sha1 或 DUPLICATE 回执）：删掉该服关系，视为已登记。 */
    public boolean markRegistered(String server, String name) {
        return removeRelation(server, name);
    }

    /** 删掉某服对某名字的结论；作用域空了就把作用域也摘掉。 */
    public boolean removeRelation(String server, String name) {
        if (!isValidServerKey(server) || !isValidName(name)) {
            return false;
        }
        Map<String, Relation> inner = scopes.get(server);
        if (inner == null || inner.remove(name) == null) {
            return false;
        }
        if (inner.isEmpty()) {
            scopes.remove(server);
        }
        return true;
    }

    /**
     * 用一次服务端目录快照对账当前服。
     *
     * <p>只对已有 sha1 的身份判定：同名同 sha1 删关系（已登记）；同名异 sha1 记
     * {@code name_taken}；同 sha1 异名记 {@code duplicate_other_name}（{@code otherName} 取名字序
     * 最小者，保证同样输入得到同样结果）；目录里完全没有时，无关系者记 unsent，pending 在
     * {@code freshAnswer} 为真时回 unsent。{@code deleted} 与已有失败结论等由删除镜像或下一轮上传
     * 负责，不在这里擅自抹掉。
     *
     * @param catalog     服务端目录（名字 → 内容 id）；null 表示答复不可用，直接不动
     * @param freshAnswer 这是不是一次完整目录刷新答复（false 时 pending 不回落）
     */
    public boolean reconcileCatalog(String server, Map<String, TrackId> catalog, boolean freshAnswer) {
        if (!isValidServerKey(server) || catalog == null) {
            return false;
        }
        TreeMap<String, TrackId> byName = new TreeMap<String, TrackId>();
        for (Map.Entry<String, TrackId> entry : catalog.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            if (!isValidName(entry.getKey())) {
                continue;
            }
            byName.put(entry.getKey(), entry.getValue());
        }
        Map<String, String> nameBySha = new HashMap<String, String>();
        for (Map.Entry<String, TrackId> entry : byName.entrySet()) {
            String hex = entry.getValue().hex();
            if (!nameBySha.containsKey(hex)) {
                nameBySha.put(hex, entry.getKey());
            }
        }
        boolean changed = false;
        List<Identity> snapshot = new ArrayList<Identity>(identities.values());
        for (Identity identity : snapshot) {
            TrackId sha1 = identity.sha1();
            if (sha1 == null) {
                continue;
            }
            String name = identity.name();
            Relation existing = relation(server, name);
            TrackId sameName = byName.get(name);
            if (sameName != null) {
                if (sameName.equals(sha1)) {
                    if (existing != null && removeRelation(server, name)) {
                        changed = true;
                    }
                } else {
                    Relation next = new Relation(server, name, sha1, State.NEED_RENAME,
                        REASON_NAME_TAKEN, false, "");
                    if (putRelation(server, name, next)) {
                        changed = true;
                    }
                }
                continue;
            }
            String otherName = nameBySha.get(sha1.hex());
            if (otherName != null) {
                String safeOther = otherName.length() > MAX_OTHER_NAME_CHARS
                    ? otherName.substring(0, MAX_OTHER_NAME_CHARS) : otherName;
                Relation next = new Relation(server, name, sha1, State.NEED_RENAME,
                    REASON_DUPLICATE_OTHER_NAME, false, safeOther);
                if (putRelation(server, name, next)) {
                    changed = true;
                }
                continue;
            }
            if (existing == null) {
                Relation next = new Relation(server, name, sha1, State.UNSENT, "", false, "");
                if (putRelation(server, name, next)) {
                    changed = true;
                }
            } else if (freshAnswer && (existing.state() == State.PENDING
                || existing.state() == State.NEED_RENAME)) {
                // 冲突已消失（freshAnswer 完整快照里既无同名也无同 sha）：PENDING 与 NEED_RENAME
                // 都回落 UNSENT（AUD-C1-1 / L-1），不再长期卡在「需改名」。
                Relation next = new Relation(server, name, sha1, State.UNSENT, "", false, "");
                if (putRelation(server, name, next)) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    /**
     * 用远端删除账本镜像校准当前服：命中 sha1 记 deleted；镜像里不再含该 sha1 时把原来的
     * deleted 回退成 unsent（空原因）。其它状态不改；{@code local} 忽略，{@code ids == null}
     * 表示镜像不可用、同样不动。
     */
    public boolean applyDeletedMirror(String server, Set<TrackId> ids) {
        if (!isValidServerKey(server) || LocalServerKey.isLocal(server) || ids == null) {
            return false;
        }
        Set<String> hexes = new HashSet<String>();
        for (TrackId id : ids) {
            if (id != null) {
                hexes.add(id.hex());
            }
        }
        boolean changed = false;
        List<Identity> snapshot = new ArrayList<Identity>(identities.values());
        for (Identity identity : snapshot) {
            TrackId sha1 = identity.sha1();
            if (sha1 == null) {
                continue;
            }
            String name = identity.name();
            if (hexes.contains(sha1.hex())) {
                Relation next = new Relation(server, name, sha1, State.DELETED,
                    REASON_DELETED_LEDGER, false, "");
                if (putRelation(server, name, next)) {
                    changed = true;
                }
            } else {
                Relation existing = relation(server, name);
                if (existing != null && existing.state() == State.DELETED) {
                    Relation next = new Relation(server, name, sha1, State.UNSENT, "", false, "");
                    if (putRelation(server, name, next)) {
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    // ------------------------------------------------------------------ 供编解码恢复（包内可见）

    /** 恢复一条已校验过的身份行；仍兜底执行名字/数值与容量上限。 */
    void restoreIdentity(String name, long sizeBytes, long modifiedMs, TrackId sha1) {
        if (!isValidName(name) || sizeBytes < 0L || modifiedMs < 0L) {
            return;
        }
        if (!identities.containsKey(name) && identities.size() >= MAX_FILES) {
            if (identities.isEmpty() || name.compareTo(identities.lastKey()) > 0) {
                return;
            }
            String last = identities.lastKey();
            identities.remove(last);
            clearRelationsForName(last);
        }
        identities.put(name, new Identity(name, sizeBytes, modifiedMs, sha1));
        while (identities.size() > MAX_FILES) {
            String last = identities.lastKey();
            identities.remove(last);
            clearRelationsForName(last);
        }
    }

    /**
     * 恢复一条已校验过字段的关系行。身份不存在、sha1 绑定不上当前身份或字段语义不合法时返回
     * false（由编解码计入丢弃关系数），不留下孤儿关系。
     */
    boolean restoreRelation(String server, String name, TrackId sha1, State state,
                            String reason, boolean retryable, String otherName) {
        if (!isValidRelationSpec(server, name, state, reason, retryable, otherName)) {
            return false;
        }
        Identity identity = identities.get(name);
        if (identity == null || !sameSha(identity.sha1(), sha1)) {
            return false;
        }
        Relation next = new Relation(server, name, sha1, state, reason, retryable, otherName);
        putRelation(server, name, next);
        return true;
    }

    // ------------------------------------------------------------------ 规则判定

    /** 单层相对文件名：1..255 字符，不含路径分隔符与控制字符，不是 . 或 ..。 */
    public static boolean isValidName(String name) {
        if (name == null) {
            return false;
        }
        int length = name.length();
        if (length == 0 || length > MAX_NAME_CHARS) {
            return false;
        }
        if (".".equals(name) || "..".equals(name)) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '/' || c == '\\') {
                return false;
            }
        }
        return true;
    }

    /** 作用域键只允许 local 或 mp/<host>/<port>（端口 1..65535，总长不超过 512）。 */
    public static boolean isValidServerKey(String server) {
        if (server == null) {
            return false;
        }
        int length = server.length();
        if (length == 0 || length > MAX_SERVER_CHARS) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            char c = server.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return false;
            }
        }
        if (LocalServerKey.isLocal(server)) {
            return true;
        }
        if (!server.startsWith(LocalServerKey.REMOTE_PREFIX)) {
            return false;
        }
        int slash = server.lastIndexOf('/');
        if (slash < LocalServerKey.REMOTE_PREFIX.length()) {
            return false;
        }
        String host = server.substring(LocalServerKey.REMOTE_PREFIX.length(), slash);
        if (host.isEmpty() || host.length() > LocalServerKey.MAX_HOST_CHARS
            || host.indexOf('/') >= 0) {
            return false;
        }
        String portText = server.substring(slash + 1);
        if (portText.isEmpty() || portText.length() > 5) {
            return false;
        }
        for (int i = 0; i < portText.length(); i++) {
            char c = portText.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        int port = Integer.parseInt(portText);
        return port >= 1 && port <= 65535;
    }

    public static boolean isValidFailureReason(String reason) {
        return reason != null && FAILURE_REASONS.contains(reason);
    }

    /** 失败原因是否允许自动重试；非失败原因返回 false。 */
    public static boolean isRetryableFailure(String reason) {
        return reason != null && RETRYABLE_FAILURES.contains(reason);
    }

    /**
     * 自动上传是否可挑这份文件：没有关系（从未有结论）可以；只有 unsent 且（从未失败或失败可重试）
     * 可以。其余状态与终止失败一律跳过。手动上传与确认不受此判定限制。
     */
    public static boolean autoAllowed(Relation relation) {
        if (relation == null) {
            return true;
        }
        if (relation.state() != State.UNSENT) {
            return false;
        }
        return relation.reason().isEmpty() || relation.retryable();
    }

    /** 关系字段的语义校验（不含 sha1 绑定，绑定取决于当前身份）；编解码与恢复共用。 */
    static boolean isValidRelationSpec(String server, String name, State state,
                                       String reason, boolean retryable, String otherName) {
        if (!isValidServerKey(server) || !isValidName(name) || state == null
            || reason == null || otherName == null) {
            return false;
        }
        if (reason.length() > MAX_REASON_CHARS || otherName.length() > MAX_OTHER_NAME_CHARS) {
            return false;
        }
        switch (state) {
            case UNSENT:
                if (reason.isEmpty()) {
                    return !retryable && otherName.isEmpty();
                }
                return isValidFailureReason(reason)
                    && retryable == isRetryableFailure(reason)
                    && otherName.isEmpty();
            case PENDING:
                return reason.isEmpty() && !retryable && otherName.isEmpty();
            case NEED_RENAME:
                return (REASON_DUPLICATE_OTHER_NAME.equals(reason)
                    || REASON_NAME_TAKEN.equals(reason))
                    && !retryable;
            case DELETED:
                return !LocalServerKey.isLocal(server)
                    && REASON_DELETED_LEDGER.equals(reason)
                    && !retryable
                    && otherName.isEmpty();
            default:
                return false;
        }
    }

    private static boolean sameSha(TrackId left, TrackId right) {
        return left == null ? right == null : left.equals(right);
    }

    // ------------------------------------------------------------------ 内部修改

    private boolean putRelation(String server, String name, Relation next) {
        Map<String, Relation> existingScope = scopes.get(server);
        if (existingScope != null) {
            Relation existing = existingScope.get(name);
            if (existing != null && existing.equals(next)) {
                return false;
            }
        }
        // 先摘再放：把作用域挪到末尾，表示最近活动
        Map<String, Relation> inner = scopes.remove(server);
        if (inner == null) {
            inner = new TreeMap<String, Relation>();
        }
        scopes.put(server, inner);
        inner.put(name, next);
        while (scopes.size() > MAX_SCOPES) {
            Iterator<Map.Entry<String, Map<String, Relation>>> iterator =
                scopes.entrySet().iterator();
            iterator.next();
            iterator.remove();
        }
        return true;
    }

    private void bindRelationsToHash(String name, TrackId sha1) {
        Iterator<Map.Entry<String, Map<String, Relation>>> outer = scopes.entrySet().iterator();
        while (outer.hasNext()) {
            Map<String, Relation> inner = outer.next().getValue();
            Relation relation = inner.get(name);
            if (relation != null) {
                if (relation.sha1() == null) {
                    inner.put(name, relation.withSha1(sha1));
                } else if (!sha1.equals(relation.sha1())) {
                    // 防御：正常情况下不应出现与身份不一致的非空关系哈希
                    inner.remove(name);
                }
            }
            if (inner.isEmpty()) {
                outer.remove();
            }
        }
    }

    private boolean clearRelationsForName(String name) {
        boolean changed = false;
        Iterator<Map.Entry<String, Map<String, Relation>>> outer = scopes.entrySet().iterator();
        while (outer.hasNext()) {
            Map<String, Relation> inner = outer.next().getValue();
            if (inner.remove(name) != null) {
                changed = true;
            }
            if (inner.isEmpty()) {
                outer.remove();
            }
        }
        return changed;
    }
}
