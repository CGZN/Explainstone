package com.ginka.explainstone.server;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.TrackOwner;

/**
 * 写路径的幂等判定与补偿出口（U56，决策 DL）。
 *
 * <p>为什么单独一个类：哈希登记、上传收尾、store 认领、cache 认领这四条写路径各写过一份
 * "同 id / 同名怎么判"与"失败时删不删实体、怎么摘索引、怎么落账"。判定口径与补偿动作
 * 分散在各调用点，新增一条写路径就要再抄一份，漏一处就留半成品（已登记但没文件 /
 * 实体在但索引没更新）。这里只放四条路径共用的判定与补偿本体；各路径自己的结果码、
 * 日志关键字与落盘时机仍留在调用点，差异显式可见。
 *
 * <p>线程：每个方法都在 {@code CatalogStore.class} 类锁内完成（调用方已持有时可重入），
 * 与读线程的索引查询用同一把锁，避免读写并发；后台哈希 / 上传收尾只把结果交回主线程，
 * 不在后台调本类。
 */
final class CatalogWrites {

    private CatalogWrites() {
    }

    /** 一条待登记内容与目录现状的关系（幂等判定的唯一口径）。 */
    enum State {
        /** 目录里既没有这个 id，也没有别的内容占这个名字。 */
        NEW,
        /** 同 id 同名已在目录里：重复登记，不改任何状态。 */
        ALREADY_PRESENT,
        /** 同 id 已以别的名字登记：扫描只补反查，上传回"已存在"。 */
        SAME_CONTENT_OTHER_NAME,
        /** 名字被别的内容占着：上传拒收，扫描顶替旧条目，认领跳过或换名。 */
        NAME_TAKEN
    }

    /** 一次实体回滚的结果；调用点只据此按各自原来的日志关键字报告。 */
    enum Rollback {
        /** 实体本来就不在。 */
        ABSENT,
        /** 文件在，但不是本次写入产生的（移出 / 复制失败不能删别人的实体）。 */
        KEPT_NOT_OWNED,
        /** 目录仍引用这个 id（共享实体不能删）。 */
        KEPT_REFERENCED,
        /** 删掉了。 */
        DELETED,
        /** 删除失败（被占用 / 权限）；文件仍在，由调用点记原 WARN。 */
        FAILED
    }

    /** 目录里是否已有这个 id；只给认领这类先按 id 判存在性的路径用。 */
    static boolean known(TrackId id) {
        synchronized (CatalogStore.class) {
            return id != null && IndexLedger.CATALOG.entry(id) != null;
        }
    }

    /**
     * 统一幂等判定：先看 id 在不在目录里，再看名字被谁占着。
     *
     * <p>四条写路径对同一状态的后续动作不同（扫描不替玩家改名、上传直接拒、认领换名或跳过），
     * 判定本身只有这一份；调用方只负责把自己的结果码翻译出来。
     */
    static State decide(TrackId id, String name) {
        synchronized (CatalogStore.class) {
            TrackEntry existing = id == null ? null : IndexLedger.CATALOG.entry(id);
            if (existing != null) {
                return existing.name().equals(name)
                    ? State.ALREADY_PRESENT : State.SAME_CONTENT_OTHER_NAME;
            }
            TrackId owner = name == null ? null : IndexLedger.CATALOG.resolveName(name);
            if (owner != null && !owner.equals(id)) {
                return State.NAME_TAKEN;
            }
            return State.NEW;
        }
    }

    /**
     * 实体回滚的唯一出口：只有索引不引用、且确实由本次写入产生时，才删 `store/<id>.ogg`。
     *
     * <p>为什么删之前要查目录：同一个 id 对应唯一一份内容寻址实体，别的路径（扫描 / 上传 /
     * 认领）可能已经把它登记进目录；删掉它等于删掉正在播放的实体。删失败不抛错：文件仍在，
     * 下一次启动由孤儿清扫或审计处理。
     *
     * @param mayDelete 本次写入是否真的移出 / 落成了这份实体（例如上传收尾的 `movedTarget`）
     */
    static Rollback rollbackEntity(TrackId id, boolean mayDelete) {
        synchronized (CatalogStore.class) {
            if (id == null) {
                return Rollback.ABSENT;
            }
            File entity = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
            if (!entity.isFile()) {
                return Rollback.ABSENT;
            }
            if (IndexLedger.CATALOG.entry(id) != null) {
                return Rollback.KEPT_REFERENCED;
            }
            if (!mayDelete) {
                return Rollback.KEPT_NOT_OWNED;
            }
            return entity.delete() ? Rollback.DELETED : Rollback.FAILED;
        }
    }

    /**
     * 索引摘除的唯一出口：清掉一个 id 在内存目录、时长缓存、名字反查、mtime 与来源记录里的全部痕迹。
     *
     * <p>名字反查表的别名一次摘净：`sameContentOtherName` 会给同一个 id 记多个名字，
     * 只删主名会留下"这个名字指向不存在的 id"，直到下次重启。删除账本、历史、版本号与落盘时机
     * 仍由调用方显式处理（三条删除路径的记录口径不同）。
     */
    static void unlink(TrackId id, String primaryName) {
        synchronized (CatalogStore.class) {
            if (id == null) {
                return;
            }
            List<String> names = new ArrayList<String>(IndexLedger.namesOf(id));
            TrackEntry existing = IndexLedger.CATALOG.entry(id);
            if (existing != null && !names.contains(existing.name())) {
                names.add(existing.name());
            }
            if (primaryName != null && !names.contains(primaryName)) {
                names.add(primaryName);
            }
            IndexLedger.CATALOG.remove(id);
            CatalogMediaProbe.SERVER_DURATIONS.remove(id);
            for (int i = 0; i < names.size(); i++) {
                String name = names.get(i);
                IndexLedger.IDS.remove(name);
                IndexLedger.MTIME.remove(name);
            }
            IndexLedger.OWNERS.remove(id);
        }
    }

    /**
     * 新增 / 改名成功后的公共落账：反查、mtime、来源、版本号、脏标记与脏 id 集合收成一处。
     *
     * <p>落盘策略不在这里定：上传走立即落盘、扫描 / cache 认领走延迟合并、store 认领整份压缩，
     * 由各调用点显式调用（顺序与既有行为一致）。
     *
     * @param writeMtime    是否同时记投放口文件的 mtime（上传没有投放口原件，不记）
     * @param owner         {@code null} = 不动来源记录；否则写入或保留已有记录
     * @param ownerIfAbsent {@code true} = 只在没有来源记录时写（扫描首次见到的 `addedAt`）
     */
    static void commitAdded(String name, TrackId id, long mtimeMs, boolean writeMtime,
                            TrackOwner owner, boolean ownerIfAbsent) {
        synchronized (CatalogStore.class) {
            IndexLedger.IDS.put(name, id);
            if (writeMtime) {
                IndexLedger.MTIME.put(name, Long.valueOf(mtimeMs));
            }
            if (owner != null && (!ownerIfAbsent || !IndexLedger.OWNERS.containsKey(id))) {
                IndexLedger.OWNERS.put(id, owner);
            }
            IndexLedger.bump();
            CatalogPersistence.dirty = true;
            IndexLedger.mark(id);
        }
    }
}
