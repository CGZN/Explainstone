package com.ginka.explainstone.server;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.ginka.explainstone.logic.DeletedTracks;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * `deleted.ndjson` 的读写：服务端「哪些歌被删过」的账本。
 *
 * <p>为什么单独一个文件、不塞进 `index.ndjson`：`index.ndjson` 是**当前事实**（决策 AF：唯一事实来源），
 * 被删掉的东西不在事实里；这个账本恰恰记的是"已经不存在的那些"。两者混在一起，
 * 一次索引重写/迁移就可能把账本一起丢掉，而它丢了的后果是"提交时不再提示"，属于静默退化。
 *
 * <p><b>行格式</b>：
 * <pre>
 *   {"op":"v","v":1}                               ← 压缩恒写：空账本也不是 0 字节
 *   {"op":"add","id":"&lt;sha1&gt;","name":"x.ogg"}
 *   {"op":"del","id":"&lt;sha1&gt;"}
 * </pre>
 * 旧格式是 `<sha1>\t<名字>` 一行一条（4.2.6 及以前写下的文件仍要读）。用 JSON 行是为了和另外两份共用同一套
 * 解析与压缩（坏行规则、op 语义都一致），代价是每行多几十字节——账本上限 {@link
 * DeletedTracks#MAX_RECORDS} 条，总共差几十 KB，可以接受。
 *
 * <p>迁移：`deleted.ndjson` 不存在时读 `deleted.json` 一次，并由调用方立刻压缩出 ndjson。
 */
final class DeletedIndex {

    private static final String OP_ADD = "add";
    private static final String OP_DELETE = "del";
    private static final String OP_VERSION = "v";

    /**
     * 压缩时**无论有没有记录**都先写的那一行。
     *
     * <p>空账本压缩出来本来是 0 字节，于是"0 字节"既是"没有记录"也是"被外部清空"，
     * 两者分不开——账本被清空时不会有任何提示，删过的歌下次上传就悄悄复活。
     * 恒写这一行之后，磁盘上正常的账本永远不是 0 字节：读到 0 字节就是被清空 / 截断，
     * 可以报警并按"空账本"重建（同 {@code index.ndjson} 的 {@code v} 行）。
     */
    private static final String MARKER = "{\"op\":\"" + OP_VERSION + "\",\"v\":1}\n";

    private static final Gson GSON = new GsonBuilder().create();

    private DeletedIndex() {
    }

    static File file() {
        return WriteQueue.file(WriteQueue.Kind.DELETED);
    }

    /**
     * 读盘：优先 ndjson，没有再读迁移前的行式文件。
     *
     * @return 读到的账本；{@code migrated = true} 表示读的是旧格式，调用方要立刻压缩一份 ndjson
     */
    static Load load() {
        File ndjson = file();
        // **0 字节 = 被清空**：压缩无论有没有记录都会先写一行标记（{@link #MARKER}），
        // 所以正常的账本永远不可能是 0 字节。看到 0 字节就报一行 error，并让调用方重写一份
        // 带标记的空账本——不回退旧格式：迁移后旧 `deleted.json` 还在，一回退就每次都读回来。
        if (ndjson.isFile()) {
            if (Ndjson.sizeOf(ndjson) == 0L) {
                Log.error("deleted empty file, treating as wiped file="
                    + ndjson.getAbsolutePath());
                return new Load(new DeletedTracks(), false, true, true);
            }
            return replay(ndjson);
        }
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.DELETED);
        if (legacy.isFile()) {
            return migrate(legacy);
        }
        return new Load(new DeletedTracks(), false, true, false);
    }

    /** 读盘结果 + 是否需要迁移。 */
    static final class Load {
        final DeletedTracks tracks;
        final boolean migrated;
        /**
         * 读出来了吗。{@code false} = 文件在、但读失败（占用 / 权限 / 盘错）：此时 {@link #tracks}
         * 是空账本，**不能拿它去落盘**——一次压缩就会把盘上真实的那份账本覆盖成空。
         */
        final boolean ok;

        /**
         * 文件在、但是 0 字节：账本被清空 / 截断了（正常压缩一定写出标记行）。
         *
         * <p>调用方要重写一份带标记的空账本，让下一次启动能区分"没有记录"与"又被清空"。
         * 它不影响 {@link #ok}：账本丢了只少一句"这首歌被删过"的提示，不值得为此禁写整台服。
         */
        final boolean emptyFile;

        Load(DeletedTracks tracks, boolean migrated, boolean ok, boolean emptyFile) {
            this.tracks = tracks;
            this.migrated = migrated;
            this.ok = ok;
            this.emptyFile = emptyFile;
        }
    }

    private static Load replay(File file) {
        List<String> lines = Ndjson.readLines(file);
        if (lines == null) {
            Log.warn("deleted read failed file=" + file.getAbsolutePath());
            return new Load(new DeletedTracks(), false, false, false);
        }
        DeletedTracks tracks = new DeletedTracks();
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
                // 压缩写的标记行（{@link #MARKER}）：不是记录，也不算坏行
                continue;
            }
            TrackId id = TrackId.parseOrNull(line.id);
            if (id == null) {
                bad++;
                continue;
            }
            if (OP_DELETE.equals(line.op)) {
                tracks.forget(id);
                continue;
            }
            if (OP_ADD.equals(line.op)) {
                // record 自带"按 id 去重并放队尾"的语义，重放顺序与原文件一致
                tracks.record(id, line.name == null ? "" : line.name);
                continue;
            }
            bad++;
        }
        if (bad > 0) {
            Log.warn("deleted rows skipped count=" + bad + " file=" + file.getAbsolutePath());
        }
        return new Load(tracks, false, true, false);
    }

    /** 迁移路径：4.2.6 的 `<sha1>\t<名字>` 一行一条。 */
    private static Load migrate(File file) {
        List<String> lines = Ndjson.readLines(file);
        if (lines == null) {
            Log.warn("deleted read failed file=" + file.getAbsolutePath());
            return new Load(new DeletedTracks(), false, false, false);
        }
        DeletedTracks tracks = DeletedTracks.fromLines(new java.util.ArrayList<String>(lines));
        Log.info("deleted legacy migrated records=" + tracks.size()
            + " file=" + file.getAbsolutePath());
        return new Load(tracks, true, true, false);
    }

    // ------------------------------------------------------------------ 增量

    /**
     * 把"这一轮动过的 id"按**当前账本状态**编成 add / del 行（主线程调用）。
     *
     * <p>与 {@link CatalogIndex#delta} 同一条思路：只编变过的那几条，不重写整本账。
     */
    static byte[] delta(DeletedTracks tracks, Collection<String> dirtyHex) {
        if (dirtyHex == null || dirtyHex.isEmpty()) {
            return new byte[0];
        }
        // 一次遍历建索引：账本上限 512 条，比逐条 dirty × 逐条账本(O(n²))便宜得多
        Map<String, String> names = new HashMap<String, String>(tracks.size() * 2);
        for (DeletedTracks.Record record : tracks.records()) {
            if (record.id() != null) {
                names.put(record.id().hex(), record.name() == null ? "" : record.name());
            }
        }
        StringBuilder builder = new StringBuilder(dirtyHex.size() * 80);
        for (String hex : dirtyHex) {
            TrackId id = TrackId.parseOrNull(hex);
            if (id == null) {
                continue;
            }
            String name = names.get(id.hex());
            if (name == null) {
                builder.append("{\"op\":\"").append(OP_DELETE).append("\",\"id\":\"")
                    .append(id.hex()).append("\"}\n");
            } else {
                builder.append("{\"op\":\"").append(OP_ADD).append("\",\"id\":\"")
                    .append(id.hex()).append("\",\"name\":").append(GSON.toJson(name))
                    .append("}\n");
            }
        }
        return builder.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ 压缩

    /** 拍一份全量快照（主线程）：把当前账本复制成行文本，之后不再看 {@code tracks}。 */
    static WriteQueue.Snapshot compacted(DeletedTracks tracks) {
        if (tracks == null) {
            return null;
        }
        final List<DeletedTracks.Record> records =
            new java.util.ArrayList<DeletedTracks.Record>(tracks.records());
        return new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                StringBuilder builder = new StringBuilder(MARKER.length() + records.size() * 80);
                // 空账本也要有这一行，否则它和"被清空"长得一模一样
                builder.append(MARKER);
                for (DeletedTracks.Record record : records) {
                    if (record.id() == null) {
                        continue;
                    }
                    builder.append("{\"op\":\"").append(OP_ADD).append("\",\"id\":\"")
                        .append(record.id().hex()).append("\",\"name\":")
                        .append(GSON.toJson(record.name() == null ? "" : record.name()))
                        .append("}\n");
                }
                return builder.toString().getBytes(StandardCharsets.UTF_8);
            }
        };
    }

    /** 一行记录。 */
    private static final class Line {
        String op;
        String id;
        String name;
    }
}
