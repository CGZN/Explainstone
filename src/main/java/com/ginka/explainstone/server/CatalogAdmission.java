package com.ginka.explainstone.server;

import java.io.File;
import java.util.Locale;

import com.ginka.explainstone.logic.AdmissionRules;
import com.ginka.explainstone.logic.AdoptRules;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.logic.UploadQuota;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.TrackOwner;

/**
 * U50 批次 1：**准入 / 命名 / 配额的唯一入口**（决策 DK，住在 {@code server/}）。
 *
 * <p>为什么要单独一个类：{@code logic/AdmissionRules} 只给"一份内容合不合格"的三态判据，
 * 但三个入口（投放口登记、上传落盘、认领 store / cache）对 {@code UNDECIDED}（读不到）的
 * 处置是场景差异——投放口放行、上传拒收、认领跳过不删。处置口径与判定分在不同类里写，
 * 迟早会有一处口径漂移；收进这里后，服务端只允许本类接触 {@code AdmissionRules}，
 * 三个入口各自调对应的策略方法，读代码的人一眼能看清差异在哪。
 *
 * <p>命名规则与容量配额计账也一并收在这里：认领取名字（历史名 → {@code <sha1>.ogg} 回退）、
 * 实体名判定、曲库与玩家用量统计、单文件上限、全局 {@code storeLimitBytes}、每人字节 / 首数
 * 配额，都是"这份内容能不能进来、该叫什么"的同一件事。{@code CatalogStore} 与 {@code UploadStore}
 * 保留原来的公开 / 包级方法做转发，对外门面与既有测试不变。
 *
 * <p>拆分只改结构不改行为：拒绝码、日志关键字（{@code upload reject … why=} /
 * {@code catalog … why=}）与协议号都不动。
 */
final class CatalogAdmission {

    private CatalogAdmission() {
    }

    // ── 页头准入：三入口各自只声明 UNDECIDED 策略 ──────────────────────────────

    /**
     * 投放口登记：只有**确定认不出**才拒收；读不到（{@code UNDECIDED}）放行——
     * 不替管理员删文件，宁可多留一个坏文件。
     */
    static boolean dropRejects(OggCodec.Head head) {
        return AdmissionRules.decide(head) == AdmissionRules.Decision.REJECT;
    }

    /**
     * 上传落盘：只有认得出才收；读不到（{@code UNDECIDED}）也拒收——残片是我们自己在写的，
     * 读不出来说明这次上传已经坏了。
     *
     * @return {@code null} = 收下；否则是日志 {@code why=} 的稳定词（{@code not-ogg} / {@code unreadable}）
     */
    static String uploadRejectReason(File part) {
        AdmissionRules.Decision decision = AdmissionRules.probe(part);
        if (decision == AdmissionRules.Decision.ACCEPT) {
            return null;
        }
        return AdmissionRules.reason(decision);
    }

    /**
     * 认领（store / cache）：页头三态交给 {@link AdoptRules}；
     * 读不到（{@code UNDECIDED}）得到 {@code SKIP_UNREADABLE}，跳过不认领也不删。
     */
    static AdoptRules.Verdict adoptVerdict(String fileName, long bytes, OggCodec.Head head) {
        return AdoptRules.check(fileName, bytes, AdmissionRules.decide(head));
    }

    // ── 命名规则（认领 / 扫描共用） ─────────────────────────────────────────────

    /** 名字是不是本模组写的实体（40 位十六进制 + .ogg）。 */
    static boolean isEntityName(String name) {
        if (name == null || name.length() != TrackId.HEX_LENGTH + 4
            || !name.toLowerCase(Locale.ROOT).endsWith(".ogg")) {
            return false;
        }
        String base = name.substring(0, TrackId.HEX_LENGTH);
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    private static boolean takenByOther(String name, TrackId id) {
        TrackId owner = IndexLedger.CATALOG.resolveName(name);
        return owner != null && !owner.equals(id);
    }

    /** 认领时给一条实体取名字：优先历史里最后一次的名字，冲突就退回 `<sha1>.ogg`。 */
    static String adoptedName(TrackId id, String preferred) {
        String fallback = id.hex() + ".ogg";
        if (preferred != null) {
            String safe = TrackNames.sanitize(preferred);
            if (safe != null && !takenByOther(safe, id)) {
                return safe;
            }
        }
        return takenByOther(fallback, id) ? null : fallback;
    }

    /**
     * 某份内容在历史里最后用过的名字；没有返回 {@code null}。
     *
     * <p>这里用 {@link History#group} 的深拷贝版本：认领是管理员手动触发的低频动作，
     * 一次几十上百份内容，拷贝量可以忽略（热路径才需要 {@code earlierOf} 那种不吃拷贝的取法）。
     */
    static String historyNameOf(TrackId id) {
        History.Group group = HistoryLog.group(id);
        if (group == null) {
            return null;
        }
        String latest = group.latestName();
        return latest == null || latest.isEmpty() ? null : latest;
    }

    // ── 容量配额：用量计账与判定（唯一入口） ────────────────────────────────────

    /**
     * 曲库总占用（字节）：**索引里所有条目**的大小之和（不是 `store/` 目录的实测占用），
     * `/es server usage` 用它报账，`storeLimitBytes` 也按它判。
     */
    static long storeBytes() {
        // bootstrap 读盘不持类锁（决策 DN）：先读完再进锁内读内存索引
        CatalogStore.bootstrap();
        synchronized (CatalogStore.class) {
            long total = 0L;
            for (TrackEntry entry : IndexLedger.CATALOG.entries()) {
                total += entry.sizeBytes();
            }
            return total;
        }
    }

    /** 某个玩家已上传的总字节数（配额判定用）。只算"上传"的，管理员放进投放口的不算谁的。 */
    static long uploadedBytesOf(String playerUuid) {
        CatalogStore.bootstrap();
        synchronized (CatalogStore.class) {
            if (playerUuid == null || playerUuid.isEmpty()) {
                return 0L;
            }
            long total = 0L;
            for (TrackEntry entry : IndexLedger.CATALOG.entries()) {
                TrackOwner owner = IndexLedger.OWNERS.get(entry.id());
                if (owner != null && owner.belongsTo(playerUuid)) {
                    total += entry.sizeBytes();
                }
            }
            return total;
        }
    }

    /** 某个玩家已上传的曲目数（配额判定用）。 */
    static int uploadedCountOf(String playerUuid) {
        CatalogStore.bootstrap();
        synchronized (CatalogStore.class) {
            if (playerUuid == null || playerUuid.isEmpty()) {
                return 0;
            }
            int count = 0;
            for (TrackEntry entry : IndexLedger.CATALOG.entries()) {
                TrackOwner owner = IndexLedger.OWNERS.get(entry.id());
                if (owner != null && owner.belongsTo(playerUuid)) {
                    count++;
                }
            }
            return count;
        }
    }

    /** 本服单文件上限 = min(协议 32 MiB, 投放口总上限)：扫描与上传受理共用这一处。 */
    static long singleFileLimit() {
        return DropCapacity.singleFileLimit(ServerSettings.bytes());
    }

    /** 单文件上限判定（与 {@link #singleFileLimit()} 同一口径）。 */
    static boolean overSingleFileLimit(long totalBytes, long singleFileLimit) {
        return totalBytes > singleFileLimit;
    }

    /** `settings.json` 里的 `storeLimitBytes`（0 = 不限）。 */
    static long storeLimitBytes() {
        return ServerSettings.storeBytes();
    }

    /**
     * 再收 {@code addBytes} 会不会把曲库顶过全局上限：已用 + 在途 + 本次 &gt; 上限。
     *
     * <p>"在途必须先占位"（否则并发上传超卖），{@code limit <= 0} 表示不限。纯算术，单独成方法给单测。
     */
    static boolean overStoreLimit(long storeUsed, long pendingInFlight, long addBytes, long limit) {
        if (limit <= 0L) {
            return false;
        }
        return storeUsed + pendingInFlight + addBytes > limit;
    }

    /** 每人配额结论：判定按先字节、后首数（与 {@link UploadQuota} 同一顺序）。 */
    static final class QuotaCheck {

        /** 含本次新增后的预计已用字节（日志 / 回执的 bytes= 同口径）。 */
        final long usedBytes;
        /**
         * 含本次新增后的预计曲目数（日志 tracks= 同口径）；
         * 回执 {@code QUOTA_TRACKS} 的 firstNumber 按协议传<b>已有数量</b>（即 {@code usedTracks - 1}）。
         */
        final int usedTracks;
        private final UploadQuota.Verdict verdict;

        QuotaCheck(long usedBytes, int usedTracks, UploadQuota.Verdict verdict) {
            this.usedBytes = usedBytes;
            this.usedTracks = usedTracks;
            this.verdict = verdict;
        }

        boolean fits() {
            return verdict == UploadQuota.Verdict.FITS;
        }

        boolean overBytes() {
            return verdict == UploadQuota.Verdict.BYTES;
        }

        boolean overTracks() {
            return verdict == UploadQuota.Verdict.TRACKS;
        }
    }

    /**
     * 上传配额判定（受理 Query / 收尾 Done / 落盘后登记前三处共用）：传入**含本次新增**后的
     * 预计已用字节数与曲目数，阈值与顺序仍由 {@link UploadQuota} 唯一给出。
     */
    static QuotaCheck uploadQuota(long usedBytesIncludingNew, int usedTracksIncludingNew) {
        // UploadQuota.admit 的语义是"已有 held + 新增 add"：这里传入的已经是含新增后的值，
        // 所以 add=0、heldTracks=usedTracks-1（admit 会再 +1 判首数），比较口径与旧调用点逐字一致。
        UploadQuota.Verdict verdict = UploadQuota.admit(usedBytesIncludingNew,
            Math.max(0, usedTracksIncludingNew - 1), 0L);
        return new QuotaCheck(usedBytesIncludingNew, usedTracksIncludingNew, verdict);
    }
}
