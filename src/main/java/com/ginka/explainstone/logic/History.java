package com.ginka.explainstone.logic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import com.ginka.explainstone.media.TrackId;

/**
 * **内容历史**（U12 / 决策 BF）：服务端一份按内容哈希分组的时间线，把「上传 / 删除 / 复活」挨在一起记。
 *
 * <p>和 {@link DeletedTracks}（`deleted.ndjson`）的分工是刻意的：
 * <ul>
 *   <li>`deleted.ndjson` 是**当前状态**——"现在要不要提示玩家这首被删过"。它小、会变、还要下发给客户端，
 *       重新登记时那条会被抹掉；</li>
 *   <li>这里是**过程**——"这首歌都发生过什么"。只加不减（只在超出容量时丢最早的），不下发，
 *       只给管理员看。抹状态不能把过程一起抹掉，所以两份文件、两套结构。</li>
 * </ul>
 *
 * <p><b>为什么上传也要记在这里</b>：上传只留 {@code latest.log} 里一行，而那是滚动文件，
 * 翻旧账会被轮掉；删除只留账本里的"当前一条"。两者合到同一张按内容分组的时间线上，
 * 才能回答"这首是谁什么时候传的、什么时候没的、后来又回来了没有"。
 *
 * <p><b>身份只有内容（哈希）一条</b>：同一份内容换名字上传/删除仍归同一组（与 `deleted.ndjson` 同一条规矩）。
 * 组内每条的 {@code name} 记的是**当时**的名字，改名之后同一组里会出现不同名字——这是刻意的，
 * 记当时事实。
 *
 * <p><b>容量</b>：每组最多 {@link #MAX_EVENTS_PER_GROUP} 条，超了丢最早的并用 {@code earlier}
 * 记"更早还有 N 条"（组内不断出现"更早还有"比静默丢弃更容易被发现）；总组数最多 {@link #MAX_GROUPS}，
 * 超了淘汰**最久未活动**的组。这是**过程记录，不是永久审计**：要当审计用就得改成不丢，
 * 那是另一套容量设计。
 *
 * <p>纯逻辑（无 `net.minecraft`、无文件 IO、时间由调用方传入），存盘在 {@code server.HistoryIndex}，
 * 单测见 {@code HistoryTest}。
 */
public final class History {

    /** 每组最多留这么多条，超了丢最早的。 */
    public static final int MAX_EVENTS_PER_GROUP = 32;

    /** 最多留这么多组，超了淘汰最久未活动的。 */
    public static final int MAX_GROUPS = 1024;

    /**
     * 事件类型。
     *
     * <p>真正会写进来的只有 {@link #UPLOADED}（上传通道登记成功）、{@link #DELETED}
     * （内容两处都没了 / 被同名新内容顶掉）、{@link #REREGISTERED}（删过的内容又登记回来了）
     * 与 {@link #ADOPTED}（索引丢失后由管理员认领 `store/` 里的实体）。
     *
     * <p><b>没有"作废"这一类</b>：曾经设想过一个"子页面作废"的动作，那个子页面不做，动作也就不存在。
     * 重新登记时账本里那条由 {@code CatalogStore#forgetDeleted} 自动抹掉，并记一条 {@link #REREGISTERED}
     * ——"这条记录消失了"永远是某件事的**后果**，不单独成一条事件；同一件事记两遍只会让时间线自相矛盾。
     * 旧文件里可能留有那时的名字 {@code cleared}，{@code HistoryIndex} 认得出它并静默跳过。
     *
     * <p><b>认领是单独一类，不写成 `uploaded`</b>：认领这条路上没有上传者、也没有上传这件事，
     * 把它记成上传会让"这首是谁传的"这个问题永远得到错误答案。写进去的 {@code who} 是
     * {@code unknown}——这正是这条时间线要说的：这份内容的来源已经无从查起。
     */
    public enum Kind {
        UPLOADED,
        DELETED,
        REREGISTERED,
        ADOPTED;

        /** 存盘/读盘用的标识：全小写，手改文件时好认。 */
        public String id() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** 认不出来返回 null（**不回落成某个默认类型**：把「认不出」记成 `uploaded` 比丢一条更糟）。 */
        public static Kind byId(String id) {
            if (id == null) {
                return null;
            }
            String trimmed = id.trim();
            for (Kind kind : values()) {
                if (kind.id().equalsIgnoreCase(trimmed)) {
                    return kind;
                }
            }
            return null;
        }
    }

    /** 一条事件：什么时候、发生了什么、当时叫什么、谁做的。 */
    public static final class Event {
        private final long atMs;
        private final Kind kind;
        private final String name;
        private final String who;

        public Event(long atMs, Kind kind, String name, String who) {
            this.atMs = atMs;
            this.kind = kind;
            this.name = name == null ? "" : name;
            this.who = who == null ? "" : who;
        }

        public long atMs() {
            return atMs;
        }

        public Kind kind() {
            return kind;
        }

        /** 当时的名字（只给人看，不参与分组）。 */
        public String name() {
            return name;
        }

        /** 记玩家名 / `server`；**不记 UUID 与 IP**（见 U12 硬限制 3）。 */
        public String who() {
            return who;
        }

        @Override
        public String toString() {
            return kind.id() + "@" + atMs + " name=" + name + " who=" + who;
        }
    }

    /** 一份内容的一组事件。 */
    public static final class Group {
        private final TrackId id;
        private final List<Event> events;
        /** 更早还有多少条被容量挤掉了（0 = 完整）。 */
        private int earlier;

        private Group(TrackId id, List<Event> events, int earlier) {
            this.id = id;
            this.events = events;
            this.earlier = earlier;
        }

        public TrackId id() {
            return id;
        }

        /** 组内事件，按时间先后。 */
        public List<Event> events() {
            return Collections.unmodifiableList(events);
        }

        public int size() {
            return events.size();
        }

        public int earlier() {
            return earlier;
        }

        /** 最近一次活动的名字（没有事件时为空串）。 */
        public String latestName() {
            return events.isEmpty() ? "" : events.get(events.size() - 1).name();
        }

        private Group snapshot() {
            return new Group(id, new ArrayList<Event>(events), earlier);
        }
    }

    /** 组按"最后一次活动"排序：最早活动的在前，刚动过的在最后（淘汰从 0 开始）。 */
    private final List<Group> groups = new ArrayList<Group>();

    /**
     * 记一条事件。
     *
     * <p>**所有写入都必须走这一个方法**（U12 硬限制 1）：四个事件点各自拼一份结构的话，
     * 迟早出现"有 `deleted` 没 `reregistered`"这种半截时间线。
     *
     * @param atMs 事件时间（epoch 毫秒）；由调用方给，纯逻辑不读时钟
     */
    public void record(TrackId id, Kind kind, String name, String who, long atMs) {
        if (id == null || kind == null) {
            return;
        }
        Group group = detach(id);
        if (group == null) {
            group = new Group(id, new ArrayList<Event>(), 0);
        }
        group.events.add(new Event(atMs, kind, name, who));
        while (group.events.size() > MAX_EVENTS_PER_GROUP) {
            group.events.remove(0);
            group.earlier++;
        }
        // 动过的组放到队尾：淘汰时从队首拿，"最久未活动"就是队首
        groups.add(group);
        while (groups.size() > MAX_GROUPS) {
            groups.remove(0);
        }
    }

    /**
     * 从盘上恢复一组（{@code server.HistoryIndex} 读文件时用）。
     *
     * <p>与 {@link #record} 分开是因为**恢复不能改变组内已有顺序**：文件里是第一手顺序，
     * 逐条 record 会把每一条都当成"刚发生"，组也会被反复挪到队尾——结果反而是对的，但
     * 32 条的容量修剪会以错误的方向丢数据（应丢最早的）。这里整组落位，容量规矩仍照旧执行。
     */
    public void restore(TrackId id, int earlier, List<Event> events) {
        if (id == null || events == null || events.isEmpty()) {
            return;
        }
        // 先过滤再决定是否合并（AUD-L-3）：无效元素全部过滤后不能把旧组 detach 掉再直接 return。
        List<Event> incoming = new ArrayList<Event>(events.size());
        for (Event event : events) {
            if (event != null && event.kind() != null) {
                incoming.add(event);
            }
        }
        if (incoming.isEmpty()) {
            return;
        }
        // 同 id 两次 restore（旧版 JSON 迁移遇同 id 两组）合并保留前组事件（AUD-L-3）。
        Group old = detach(id);
        List<Event> copy;
        int dropped = Math.max(0, earlier);
        if (old != null) {
            copy = new ArrayList<Event>(old.events.size() + incoming.size());
            copy.addAll(old.events);
            copy.addAll(incoming);
            dropped = Math.max(dropped, old.earlier);
        } else {
            copy = incoming;
        }
        // 裁剪量与文件里的 earlier 取最大值（AUD-S2-5）：replay 已把 earlier 记成含本次裁剪的累计值，
        // 这里再自增会把 earlier 放大成 2k，每轮溢出+重启继续放大。
        int trimmed = 0;
        while (copy.size() > MAX_EVENTS_PER_GROUP) {
            copy.remove(0);
            trimmed++;
        }
        dropped = Math.max(dropped, trimmed);
        groups.add(new Group(id, copy, dropped));
        while (groups.size() > MAX_GROUPS) {
            groups.remove(0);
        }
    }

    /** 把同 id 的组从列表里摘出来（保持它原来的事件，调用方决定是追加还是丢弃）。 */
    private Group detach(TrackId id) {
        for (int i = 0; i < groups.size(); i++) {
            if (id.equals(groups.get(i).id())) {
                return groups.remove(i);
            }
        }
        return null;
    }

    /** 快照（深拷贝：调用方拿到的不会随之后的写入变化）。 */
    public List<Group> groups() {
        List<Group> copy = new ArrayList<Group>(groups.size());
        for (Group group : groups) {
            copy.add(group.snapshot());
        }
        return Collections.unmodifiableList(copy);
    }

    /** 某份内容的那一组；没有就 null。 */
    public Group group(TrackId id) {
        if (id == null) {
            return null;
        }
        for (Group group : groups) {
            if (id.equals(group.id())) {
                return group.snapshot();
            }
        }
        return null;
    }

    /**
     * 某份内容"更早还有 N 条"（0 = 完整，没有这一组也是 0）。
     *
     * <p>为什么不直接用 {@link #group}：那个做实参是**深拷贝**（复制整组事件）。
     * 追加写要按组取这一条数字来落盘，几千条待追加事件时，深拷贝的分配量会变成主要成本。
     */
    public int earlierOf(TrackId id) {
        if (id == null) {
            return 0;
        }
        for (Group group : groups) {
            if (id.equals(group.id())) {
                return group.earlier;
            }
        }
        return 0;
    }

    /** 有多少组（= 有多少份内容留下过痕迹）。 */
    public int groupCount() {
        return groups.size();
    }

    /** 一共多少条事件。 */
    public int eventCount() {
        int total = 0;
        for (Group group : groups) {
            total += group.events.size();
        }
        return total;
    }

    public boolean isEmpty() {
        return groups.isEmpty();
    }

    public void clear() {
        groups.clear();
    }
}
