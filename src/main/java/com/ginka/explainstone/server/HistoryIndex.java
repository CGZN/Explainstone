package com.ginka.explainstone.server;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * `history.ndjson` 的读写（U12 / 决策 BF）：服务端本地的**内容历史**，按哈希分组。
 *
 * <p><b>只是 IO，规矩不在这里</b>：分组、容量、事件类型全在 {@link History}（纯逻辑、有单测）。
 *
 * <p><b>为什么这份最适合追加写</b>：它本来就是"只加不减"的事件流水（除了容量淘汰）。
 * 每记一条事件就重写整份分组结构的话，事件越多、写得越贵，方向是反的。
 * 现在一条事件就是一行，写成本与历史总量无关。
 *
 * <p>行格式：
 * <pre>
 *   {"op":"v","v":1}                                    ← 压缩恒写：空历史也不是 0 字节
 *   {"op":"ev","id":"&lt;sha1&gt;","earlier":0,"at":1764000000000,"kind":"uploaded",
 *    "name":"x.ogg","who":"Steve"}
 * </pre>
 *
 * <p>{@code earlier} 是**组级**的"更早还有 N 条被容量挤掉了"。它只在组内事件超过
 * {@link History#MAX_EVENTS_PER_GROUP} 时才涨，而追加写的时候不知道"这一组最终会涨到多少"，
 * 所以每行都带上**编码那一刻**的值，重放时取该组所有行里的**最大值**（它只会单调增长；
 * 取"最后一条"会被手改乱序的文件带偏）。
 *
 * <p>压缩时同组每条事件都写同一个（最终的）{@code earlier}，重放结果与内存完全一致。
 *
 * <p><b>不下发、不进协议</b>：客户端不需要它，也不该为它多一次同步。认不出的 `kind` 只会被跳过
 * 并记一行日志——将来加了事件类型，旧版本读新文件不至于整份丢掉。{@code cleared} 是退役的旧名字
 * （见 {@link History.Kind}），单独认出来静默跳掉：它不该被记成坏行，也不该每次启动都告警。
 */
final class HistoryIndex {

    private static final String OP_EVENT = "ev";
    private static final String OP_VERSION = "v";

    /**
     * 压缩时**无论有没有事件**都先写的那一行。
     *
     * <p>空历史压缩出来本来是 0 字节，于是"0 字节"既是"还没有事件"也是"被外部清空"，
     * 两者分不开——时间线被清空时不会有任何提示。恒写这一行之后，正常的历史文件永远不是
     * 0 字节：读到 0 字节就是被清空 / 截断，可以报警（同 {@code index.ndjson} 的 {@code v} 行）。
     */
    private static final String MARKER = "{\"op\":\"" + OP_VERSION + "\",\"v\":1}\n";

    private static final Gson GSON = new GsonBuilder().create();

    private HistoryIndex() {
    }

    static File file() {
        return WriteQueue.file(WriteQueue.Kind.HISTORY);
    }

    /**
     * 读盘：优先 ndjson，没有再读迁移前的整份 {@code history.json}。
     *
     * @return 读到的历史；{@code migrated = true} 表示读的是旧格式，调用方要立刻压缩一份 ndjson
     */
    static Load load() {
        File ndjson = file();
        // **0 字节 = 被清空**：压缩无论有没有事件都会先写一行标记（{@link #MARKER}），
        // 所以正常的历史文件永远不可能是 0 字节。看到 0 字节就报一行 error，并让调用方
        // 重写一份带标记的空历史——不回退旧格式：迁移后旧 `history.json` 还在，一回退就每次都读回来。
        if (ndjson.isFile()) {
            if (Ndjson.sizeOf(ndjson) == 0L) {
                Log.error("history empty file, treating as wiped file="
                    + ndjson.getAbsolutePath());
                return new Load(new History(), false, true, true);
            }
            return replay(ndjson);
        }
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.HISTORY);
        if (legacy.isFile()) {
            return migrate(legacy);
        }
        return new Load(new History(), false, true, false);
    }

    /** 读盘结果 + 是否需要迁移。 */
    static final class Load {
        final History history;
        final boolean migrated;
        /**
         * 读出来了吗。{@code false} = 文件在、但读失败（占用 / 权限 / 盘错）：此时是空历史，
         * **不能拿它去落盘**——一次压缩就会把盘上真实时间线覆盖成"只剩新事件"。
         */
        final boolean ok;

        /**
         * 文件在、但是 0 字节：时间线被清空 / 截断了（正常压缩一定写出标记行）。
         *
         * <p>调用方要重写一份带标记的空历史。不影响 {@link #ok}：时间线丢了只影响管理员回看，
         * 不值得为此禁写整台服。
         */
        final boolean emptyFile;

        Load(History history, boolean migrated, boolean ok, boolean emptyFile) {
            this.history = history;
            this.migrated = migrated;
            this.ok = ok;
            this.emptyFile = emptyFile;
        }
    }

    /**
     * 逐行重放。
     *
     * <p>先把事件按 id 归拢（{@code remove} 再 {@code put} 把组挪到队尾，与 {@link History#record}
     * 的"动过的组放队尾"一致），再整组 {@link History#restore}——**不能逐条 record**，
     * 那会把每条都当成"刚发生"，容量修剪会以错误的方向丢数据（应丢最早的）。
     */
    private static Load replay(File file) {
        List<String> lines = Ndjson.readLines(file);
        if (lines == null) {
            Log.warn("history read failed file=" + file.getAbsolutePath());
            return new Load(new History(), false, false, false);
        }
        Map<String, Acc> byId = new LinkedHashMap<String, Acc>();
        int bad = 0;
        for (String text : lines) {
            Line line;
            try {
                line = GSON.fromJson(text, Line.class);
            } catch (RuntimeException e) {
                bad++;
                continue;
            }
            if (line == null || line.op == null) {
                bad++;
                continue;
            }
            if (OP_VERSION.equals(line.op)) {
                // 压缩写的标记行（{@link #MARKER}）：不是事件，也不算坏行
                continue;
            }
            if (!OP_EVENT.equals(line.op)) {
                bad++;
                continue;
            }
            TrackId id = TrackId.parseOrNull(line.id);
            History.Kind kind = History.Kind.byId(line.kind);
            if (id == null) {
                bad++;
                continue;
            }
            if (kind == null) {
                if (isRetiredKind(line.kind)) {
                    // 退役类型：认得、但不是事件，静默丢掉。记成坏行会让每次启动都告警，
                    // 而它本来就没有对应的动作，没有丢失可言。
                    continue;
                }
                // 认不出的事件类型：跳过这一条，不影响同组其它事件（将来加类型时的前向兼容）。
                // **必须说清是哪个 kind**：静默丢掉的话，手改文件或版本错配时看起来就是"没生效"。
                bad++;
                if (bad <= 8) {
                    Log.warn("history event skipped kind=" + line.kind + " file="
                        + file.getAbsolutePath() + " (history is read at startup only)");
                }
                continue;
            }
            Acc acc = byId.remove(id.hex());
            if (acc == null) {
                acc = new Acc(id);
            }
            acc.events.add(new History.Event(line.at, kind, line.name, line.who));
            // earlier 只会单调增长：取最大值而不是"最后一条"——手改过、行序乱了的时候，
            // 最后一条可能比前面小，按它走会把"更早还有 N 条"倒退回去
            acc.earlier = Math.max(acc.earlier, Math.max(0, line.earlier));
            byId.put(id.hex(), acc);
        }
        History history = new History();
        for (Acc acc : byId.values()) {
            history.restore(acc.id, acc.earlier, acc.events);
        }
        if (bad > 0) {
            Log.warn("history rows skipped count=" + bad + " file=" + file.getAbsolutePath()
                + " (history.ndjson is read at startup only)");
        }
        Log.info("history loaded groups=" + history.groupCount()
            + " events=" + history.eventCount() + " file=" + file.getAbsolutePath());
        return new Load(history, false, true, false);
    }

    /**
     * 已退役的 {@code kind}：读得出、但不是事件。
     *
     * <p>`cleared` 是"子页面作废"那个动作的名字，而那个动作不做。旧文件里若还有这一行，静默跳过——
     * 记成坏行会让每次启动都告警，当成未知类型又会提示"版本错配"，两者都不对。
     *
     * <p>名单只有这一个名字：它不是"将来废弃类型的登记处"，多了就得跟着容量与文档一起维护。
     */
    private static boolean isRetiredKind(String kind) {
        return kind != null && "cleared".equalsIgnoreCase(kind.trim());
    }

    /** 迁移路径：4.2.6 的 {@code { version, groups:[{id,earlier,events:[…]}] }}。 */
    private static Load migrate(File file) {
        Model model;
        try {
            String text = new String(java.nio.file.Files.readAllBytes(file.toPath()),
                StandardCharsets.UTF_8);
            model = GSON.fromJson(text, Model.class);
        } catch (java.io.IOException e) {
            Log.warn("history read failed", e);
            return new Load(new History(), false, false, false);
        } catch (RuntimeException e) {
            Log.warn("history corrupt, starting empty", e);
            return new Load(new History(), false, false, false);
        }
        History history = new History();
        if (model == null || model.groups == null) {
            return new Load(history, true, true, false);
        }
        int skipped = 0;
        for (GroupRow row : model.groups) {
            if (row == null) {
                skipped++;
                continue;
            }
            TrackId id = TrackId.parseOrNull(row.id);
            if (id == null || row.events == null || row.events.isEmpty()) {
                skipped++;
                continue;
            }
            List<History.Event> events = new ArrayList<History.Event>(row.events.size());
            for (EventRow event : row.events) {
                if (event == null) {
                    continue;
                }
                History.Kind kind = History.Kind.byId(event.kind);
                if (kind == null) {
                    skipped++;
                    continue;
                }
                events.add(new History.Event(event.at, kind, event.name, event.who));
            }
            history.restore(id, row.earlier, events);
        }
        if (skipped > 0) {
            Log.warn("history rows skipped count=" + skipped
                + " file=" + file.getAbsolutePath());
        }
        Log.info("history legacy migrated groups=" + history.groupCount()
            + " events=" + history.eventCount() + " file=" + file.getAbsolutePath());
        return new Load(history, true, true, false);
    }

    // ------------------------------------------------------------------ 增量

    /**
     * 一条待追加的事件：id + 事件本体。由 {@code CatalogStore} 在记历史时同时入队。
     *
     * <p>为什么不用"脏 id 集合"那一套：历史是**流水**，不是状态。同一个 id 动两次要在文件里
     * 留下两行，用集合会把前一次挤掉——时间线就断了。
     */
    static final class Pending {
        final TrackId id;
        final History.Event event;

        Pending(TrackId id, History.Event event) {
            this.id = id;
            this.event = event;
        }
    }

    /** 把待追加的事件编成行（主线程调用）。 */
    static byte[] delta(History history, List<Pending> pending) {
        if (pending == null || pending.isEmpty()) {
            return new byte[0];
        }
        StringBuilder builder = new StringBuilder(pending.size() * 120);
        for (Pending item : pending) {
            // earlierOf 不做深拷贝：待追加事件可能有几千条，复制整组事件在这里是纯浪费
            int earlier = history.earlierOf(item.id);
            History.Event event = item.event;
            builder.append("{\"op\":\"").append(OP_EVENT).append("\",\"id\":\"")
                .append(item.id.hex()).append("\",\"earlier\":").append(earlier)
                .append(",\"at\":").append(event.atMs())
                .append(",\"kind\":").append(GSON.toJson(event.kind().id()))
                .append(",\"name\":").append(GSON.toJson(event.name()))
                .append(",\"who\":").append(GSON.toJson(event.who()))
                .append("}\n");
        }
        return builder.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ 压缩

    /**
     * 拍一份全量快照（主线程）：把分组/事件复制成不可变数据，之后不再看 {@code history}。
     *
     * <p>{@link History#groups()} 本身已把分组和事件列表深拷贝成独立对象，而 {@code History.Group}
     * 的字段不可变、没有对外改事件的方法——直接持有这份拷贝就够。旧实现又在外面抄了一层
     * {@code GroupCopy}（同一份数据复制两遍）。编码也改成流式（{@link #encodeTo}）：写线程
     * 一边格式化一边写入临时文件，不再在堆里同时压着 StringBuilder、String 与 byte[]。
     */
    static WriteQueue.Snapshot compacted(History history) {
        if (history == null) {
            return null;
        }
        // groups() 返回的组已是拷贝：外部拿不到可改它的引用
        final List<History.Group> groups = history.groups();
        return new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try {
                    encodeTo(bytes);
                } catch (IOException e) {
                    // ByteArrayOutputStream 不会抛 IO 异常；真发生只能是 JDK 层异常，按运行时错误抛出
                    throw new RuntimeException(e);
                }
                return bytes.toByteArray();
            }

            @Override
            public void encodeTo(OutputStream out) throws IOException {
                BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(out, StandardCharsets.UTF_8), 8192);
                // 空历史也要有这一行，否则它和"被清空"长得一模一样
                writer.write(MARKER);
                StringBuilder row = new StringBuilder(160);
                for (History.Group group : groups) {
                    String idHex = group.id().hex();
                    int earlier = group.earlier();
                    for (History.Event event : group.events()) {
                        row.setLength(0);
                        row.append("{\"op\":\"").append(OP_EVENT).append("\",\"id\":\"")
                            .append(idHex).append("\",\"earlier\":").append(earlier)
                            .append(",\"at\":").append(event.atMs())
                            .append(",\"kind\":").append(GSON.toJson(event.kind().id()))
                            .append(",\"name\":").append(GSON.toJson(event.name()))
                            .append(",\"who\":").append(GSON.toJson(event.who()))
                            .append("}\n");
                        writer.append(row);
                    }
                }
                writer.flush();
            }
        };
    }

    /** 重放时的聚合累加器。 */
    private static final class Acc {
        final TrackId id;
        final List<History.Event> events = new ArrayList<History.Event>();
        int earlier;

        Acc(TrackId id) {
            this.id = id;
        }
    }

    // ------------------------------------------------------------------ 行模型

    /** 迁移前的整份 JSON。 */
    private static final class Model {
        int version;
        List<GroupRow> groups;
    }

    private static final class GroupRow {
        String id;
        int earlier;
        List<EventRow> events;
    }

    private static final class EventRow {
        long at;
        String kind;
        String name;
        String who;
    }

    /** 一行业务记录。 */
    private static final class Line {
        String op;
        String id;
        int earlier;
        long at;
        String kind;
        String name;
        String who;
    }
}
