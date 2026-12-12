package com.ginka.explainstone.server;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.ginka.explainstone.logic.DeletedTracks;
import com.ginka.explainstone.media.TrackId;

/**
 * 「哪些歌被删过」的账本（`deleted.ndjson`）：条目被摘掉时记一条，同一份内容以同名重新登记时抹掉。
 *
 * <p>为什么要它：删过的东西以同一内容又传回来时，服务端要能立刻回答"这份我删过"——不能靠在
 * `store/` 与 `music/` 里找（两处都已清干净），也不能靠历史（历史是流水，只给管理员看）。
 *
 * <p>从 {@code CatalogStore} 的三本账里单独拆出来：它只回答一个问题（"这个 id 删过吗"），
 * 不参与协议版本的推进，也不参与索引的全文重写。剩下两本（索引、历史）各自更重。
 *
 * <p><b>纪律</b>：禁写闸只有一处（{@link CatalogStore#writesAllowed()}），这里不另判一次。
 */
public final class DeletedLedger {

    private static DeletedTracks tracks = new DeletedTracks();

    /** 账本版本：每变一次 +1（客户端按它判断"要不要重新问一份"）。 */
    private static int revision;

    /** 这一轮动过的 id：编码时按**当前**账本状态决定写 `add` 还是 `del`。 */
    private static final Set<String> DIRTY = new LinkedHashSet<String>();

    private DeletedLedger() {
    }

    /** 记一条（条目被摘掉）。 */
    static void record(TrackId id, String name) {
        tracks.record(id, name);
    }

    /** 抹掉一条（同一份内容以同名回来了）。@return 原来确实有这条才 true */
    static boolean forget(TrackId id) {
        return tracks.forget(id);
    }


    /** 账本变过了（记了一条 `deleted` 或抹掉一条）。 */
    static void mark(TrackId id) {
        if (id != null) {
            DIRTY.add(id.hex());
        }
    }

    static List<DeletedTracks.Record> records() {
        return new ArrayList<DeletedTracks.Record>(tracks.records());
    }

    static List<TrackId> ids() {
        List<TrackId> ids = new ArrayList<TrackId>(tracks.size());
        for (DeletedTracks.Record record : tracks.records()) {
            ids.add(record.id());
        }
        return ids;
    }

    static boolean contains(TrackId id) {
        return tracks.contains(id);
    }

    static boolean isEmpty() {
        return tracks.isEmpty();
    }

    static int size() {
        return tracks.size();
    }

    static int version() {
        return revision;
    }

    static void bump() {
        revision++;
    }

    /**
     * 读盘入口：换上加载出来的账本。
     *
     * <p>**版本不是 0**：文件里本来有东西，第一份推送就该发出去——读盘时给个非 0 值即可
     * （文件里没有版本号，也不需要：客户端的镜像每次进服都是空的）。
     */
    static void load(DeletedTracks loaded) {
        tracks = loaded == null ? new DeletedTracks() : loaded;
        DIRTY.clear();
        revision = tracks.isEmpty() ? 0 : 1;
    }

    /** 停服 / 换存档：整份作废。 */
    static void clear() {
        tracks = new DeletedTracks();
        DIRTY.clear();
        revision = 0;
    }

    /**
     * 提交变更（只编脏的那几条）。
     *
     * @return {@code true} = 走了整份重写
     */
    static boolean put(boolean urgent) {
        if (!CatalogStore.writesAllowed() || DIRTY.isEmpty()) {
            return false;
        }
        // 账本上限 512 条：脏的超过当前条数的一半就整份重写，比一堆 add/del 行更省
        if (DIRTY.size() * 2 >= tracks.size()) {
            compact(urgent);
            return true;
        }
        byte[] lines = DeletedIndex.delta(tracks, DIRTY);
        DIRTY.clear();
        WriteQueue.append(WriteQueue.Kind.DELETED, lines, urgent);
        return false;
    }

    static void compact(boolean urgent) {
        if (!CatalogStore.writesAllowed()) {
            return;
        }
        DIRTY.clear();
        WriteQueue.compact(WriteQueue.Kind.DELETED, DeletedIndex.compacted(tracks), urgent);
    }
}
