package com.ginka.explainstone.media;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.ginka.explainstone.logic.TrackNames;

/**
 * 服务端音频文件列表：**id → 条目**，外加 **名字 → id** 的别名表。
 *
 * <p>它同时承担三件事，所以值得单独一个类：
 * <ol>
 *   <li>唯一性约束：一个 id 只有一条记录；一个名字只能指向一个 id（同名不同内容在 {@link #add} 就被拒）；</li>
 *   <li>旧存档兼容：NBT 里存的是名字，读进来靠 {@link #resolveAll} 换成 id，解析不到的**保留原名标缺失**
 *       而不是删掉（决策 V）；</li>
 *   <li>版本号：{@link #version()} 一变，客户端就知道该重拉摘要（协议 4/5 号包省掉全量下发）。</li>
 * </ol>
 *
 * <p>纯逻辑类，不引用任何 Minecraft 类型。索引的持久化（读写 {@code index.ndjson}）不在这里——
 * 这里是"规则"，那里是"IO"。
 */
public final class TrackCatalog {

    /** 添加结果。区分这几种是为了让上传方能给出准确的拒绝原因。 */
    public enum AddResult {
        /** 新曲目，已收录。 */
        ADDED,
        /** 同 id 同名：幂等，什么都不做。 */
        ALREADY_PRESENT,
        /**
         * 同 id 但换了名字：**改名成功**（2026-11-25 用户决定）。
         *
         * <p>代价是旧存档里那些按老名字引用的方块会解析不到，界面显示"缺失"。
         * 用户明确接受这个不兼容——名字不是身份，`<sha1>` 才是。
         */
        RENAMED,
        /** 新名字已被另一条曲目占用：拒绝。 */
        NAME_TAKEN
    }

    /** 旧存档一批名字的解析结果。 */
    public static final class ResolvedTracks {
        private final List<TrackId> ids;
        private final List<String> missingNames;
        private final List<String> invalidNames;

        ResolvedTracks(List<TrackId> ids, List<String> missingNames, List<String> invalidNames) {
            this.ids = Collections.unmodifiableList(ids);
            this.missingNames = Collections.unmodifiableList(missingNames);
            this.invalidNames = Collections.unmodifiableList(invalidNames);
        }

        /** 解析成功的 id，保持原顺序、已去重。 */
        public List<TrackId> ids() {
            return ids;
        }

        /** 名字合法但库里没有：界面显示"缺失"，**勾选保留**。 */
        public List<String> missingNames() {
            return missingNames;
        }

        /** 名字本身不合法（含分隔符、非 .ogg）：静默丢弃，不进勾选也不报缺失。 */
        public List<String> invalidNames() {
            return invalidNames;
        }
    }

    private final Map<TrackId, TrackEntry> byId = new LinkedHashMap<TrackId, TrackEntry>();
    private final Map<String, TrackId> byName = new LinkedHashMap<String, TrackId>();
    private int version;

    /**
     * 收录一条曲目；同 id 换名字视为**改名**。
     *
     * <p>两条规则：
     * <ul>
     *   <li>同 id 同名 → 幂等（不涨版本）；</li>
     *   <li>同 id 换名 → 改名成功（旧名字的别名删除，涨版本）。旧存档里按老名字引用的方块
     *       会解析不到、显示"缺失"——这条不兼容是用户明确接受的（2026-11-25）。</li>
     * </ul>
     * 新名字若已被**别的** id 占用则拒绝：两个文件抢一个名字，玩家永远分不清播的是哪首。
     */
    public AddResult add(TrackEntry entry) {
        if (entry == null) {
            throw new IllegalArgumentException("entry 不能为空");
        }
        TrackEntry existing = byId.get(entry.id());
        if (existing != null) {
            if (existing.name().equals(entry.name())) {
                return AddResult.ALREADY_PRESENT;
            }
            TrackId nameOwner = byName.get(entry.name());
            if (nameOwner != null && !nameOwner.equals(entry.id())) {
                return AddResult.NAME_TAKEN;
            }
            byName.remove(existing.name());
            byName.put(entry.name(), entry.id());
            // 只有**改名**这一条路会把条目整份换成新的（体积/时长随之更新）：改名往往伴随
            // "重新上传了修好的文件"。同 id 同名走上面的 ALREADY_PRESENT，直接返回、**不刷新**这两项。
            byId.put(entry.id(), entry);
            version++;
            return AddResult.RENAMED;
        }
        TrackId nameOwner = byName.get(entry.name());
        if (nameOwner != null) {
            return AddResult.NAME_TAKEN;
        }
        byId.put(entry.id(), entry);
        byName.put(entry.name(), entry.id());
        version++;
        return AddResult.ADDED;
    }

    /** 更新时长（服务端从 Ogg 页头解析出权威值后回写；客户端上报不写这里）。曲目不存在时返回 false。 */
    public boolean updateDuration(TrackId id, long durationMs) {
        TrackEntry existing = byId.get(id);
        if (existing == null) {
            return false;
        }
        TrackEntry updated = existing.withDuration(durationMs);
        if (updated.durationMs() == existing.durationMs()) {
            return true;
        }
        byId.put(id, updated);
        version++;
        return true;
    }

    /** 更新编码（旧索引缺 codec 字段，后台探测文件头成功后在主线程回填）。曲目不存在时返回 false。 */
    public boolean updateCodec(TrackId id, Codec codec) {
        TrackEntry existing = byId.get(id);
        if (existing == null) {
            return false;
        }
        TrackEntry updated = existing.withCodec(codec);
        if (updated.codec() == existing.codec()) {
            return true;
        }
        byId.put(id, updated);
        version++;
        return true;
    }

    /** 删除一条；名字别名一起删。返回是否真的删掉了。 */
    public boolean remove(TrackId id) {
        TrackEntry removed = byId.remove(id);
        if (removed == null) {
            return false;
        }
        byName.remove(removed.name());
        version++;
        return true;
    }

    public TrackEntry entry(TrackId id) {
        return id == null ? null : byId.get(id);
    }

    /** 名字 → id；解析不到返回 null。 */
    public TrackId resolveName(String name) {
        if (name == null) {
            return null;
        }
        return byName.get(name);
    }

    public TrackEntry entryByName(String name) {
        TrackId id = resolveName(name);
        return id == null ? null : byId.get(id);
    }

    /** id → 名字；库里没有时返回 null。 */
    public String nameOf(TrackId id) {
        TrackEntry entry = entry(id);
        return entry == null ? null : entry.name();
    }

    /**
     * 把一批名字（旧存档的 {@code Tracks}）解析成 id。
     *
     * <p>三类结果分开返回是刻意的：缺失的要显示、非法的要丢、成功的要按原顺序播。
     * 混成一个"过滤后的列表"就分不清"玩家删了文件"和"存档里本来就有脏数据"。
     */
    public ResolvedTracks resolveAll(Collection<String> names) {
        List<TrackId> ids = new ArrayList<TrackId>();
        List<String> missing = new ArrayList<String>();
        List<String> invalid = new ArrayList<String>();
        if (names != null) {
            for (String raw : names) {
                String safe = TrackNames.sanitize(raw);
                if (safe == null) {
                    if (raw != null && !raw.trim().isEmpty()) {
                        invalid.add(raw);
                    }
                    continue;
                }
                TrackId id = byName.get(safe);
                if (id == null) {
                    missing.add(safe);
                } else if (!ids.contains(id)) {
                    ids.add(id);
                }
            }
        }
        return new ResolvedTracks(ids, missing, invalid);
    }

    /** 索引版本：任何增删改都 +1。客户端拿它判断要不要重拉摘要。 */
    public int version() {
        return version;
    }

    public int size() {
        return byId.size();
    }

    public boolean isEmpty() {
        return byId.isEmpty();
    }

    /**
     * 清空索引（只给服务端关停用，见 {@code CatalogStore.reset}）。
     *
     * <p>**只清内存、不涨版本**：关停之后不存在"谁还拿着旧版本号"这件事——真要有人拿，
     * 那是下一个进程，它读的是 `index.ndjson`。涨版本反而会让日志里的版本号在两次启动之间跳。
     *
     * <p>单测里也用它做用例隔离，别在业务流程里调。
     */
    public void clear() {
        byId.clear();
        byName.clear();
        version = 0;
    }

    /** 快照，按加入顺序。调用方随便改，不影响索引。 */
    public List<TrackEntry> entries() {
        return Collections.unmodifiableList(new ArrayList<TrackEntry>(byId.values()));
    }

    /** 音频文件列表总体积，用来做配额判断。 */
    public long totalBytes() {
        long total = 0L;
        for (TrackEntry entry : byId.values()) {
            total += entry.sizeBytes();
        }
        return total;
    }
}
