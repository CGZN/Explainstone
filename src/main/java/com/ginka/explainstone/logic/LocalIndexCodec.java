package com.ginka.explainstone.logic;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.ginka.explainstone.media.TrackId;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/**
 * {@code local-index.ndjson} 的编解码（决策 DO ①）。
 *
 * <p><b>格式</b>：UTF-8、LF、一行一个 JSON 对象，末尾带换行：
 * <pre>
 *   {"op":"v","v":1}
 *   {"op":"file","name":"…","size":123,"mtimeMs":456,"sha1":"<40 位小写或空>"}
 *   {"op":"rel","server":"…","name":"…","sha1":"…","state":"unsent","reason":"…","retryable":false,"otherName":""}
 * </pre>
 * 每次保存都是全量紧凑写：版本行、按名字序的文件行、再按作用域活动顺序（每个作用域内按名字序）的
 * 关系行。字段与顺序固定，便于人工排查与 A/B 对照。
 *
 * <p><b>读取策略</b>：坏行单条忽略并计数，不抛异常；认不出的 {@code op} 单独计数跳过（为将来扩展留口）。
 * 先读完所有文件行再按行序恢复关系行，因此关系行即使写在文件行之前也能对上。<b>版本号不在此处裁决</b>：
 * 缺失返回 0、大于 1 原样返回，由存储层决定只读且不覆盖原文件；这里仍尽量把能读的行读出来。
 * {@code sha1} 不是 40 位十六进制一律按空处理；关系行若与身份行的哈希对不上或身份不存在，丢弃并计入
 * {@code droppedRelations}，不留下孤儿关系。
 *
 * <p>纯逻辑，不引用任何 Minecraft 类型；单测见 {@code LocalIndexCodecTest}。
 */
public final class LocalIndexCodec {

    /** 当前格式版本。版本行固定写它；读到更大的版本由调用方按只读处理。 */
    public static final int VERSION = 1;

    private static final String OP_VERSION = "v";
    private static final String OP_FILE = "file";
    private static final String OP_REL = "rel";

    /** 单行 JSON，不能 pretty print（否则一行变多行，整份文件不再是一行一条记录）。 */
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private LocalIndexCodec() {
    }

    /** 解码结果：索引本体与读取过程中的计数。 */
    public static final class Decoded {
        public final LocalAudioIndex index;
        /** 版本行最大值；0 = 没读到合法版本行（非空文件缺失版本由调用方按只读处理）。 */
        public final int version;
        /** 坏行条数（非法 JSON、非对象、缺 op、字段非法等），单条忽略不影响其它行。 */
        public final int badLines;
        /** 认不出的 op 条数；单独计数，不算坏行。 */
        public final int unknownOps;
        /** 文件身份超过 {@link LocalAudioIndex#MAX_FILES} 时按名字序截掉的条数。 */
        public final int droppedFiles;
        /** 关系行因身份不存在或 sha1 绑定不上而被丢弃的条数。 */
        public final int droppedRelations;

        private Decoded(LocalAudioIndex index, int version, int badLines, int unknownOps,
                        int droppedFiles, int droppedRelations) {
            this.index = index;
            this.version = version;
            this.badLines = badLines;
            this.unknownOps = unknownOps;
            this.droppedFiles = droppedFiles;
            this.droppedRelations = droppedRelations;
        }
    }

    // ------------------------------------------------------------------ 编码

    /** 编码成 UTF-8 字节（含末尾换行）。 */
    public static byte[] encode(LocalAudioIndex index) {
        return encodeToString(index).getBytes(StandardCharsets.UTF_8);
    }

    /** 编码成字符串（LF 分行，含末尾换行）。{@code index == null} 按空索引处理。 */
    public static String encodeToString(LocalAudioIndex index) {
        LocalAudioIndex source = index == null ? new LocalAudioIndex() : index;
        StringBuilder out = new StringBuilder(64 + source.fileCount() * 160);
        out.append(GSON.toJson(new VersionRow())).append('\n');
        for (LocalAudioIndex.Identity identity : source.files().values()) {
            out.append(GSON.toJson(new FileRow(identity.name(), identity.sizeBytes(),
                identity.modifiedMs(), identity.sha1Hex()))).append('\n');
        }
        for (Map.Entry<String, Map<String, LocalAudioIndex.Relation>> scope
            : source.relations().entrySet()) {
            for (LocalAudioIndex.Relation relation : scope.getValue().values()) {
                out.append(GSON.toJson(new RelRow(relation.server(), relation.name(),
                    relation.sha1Hex(), relation.state().token(), relation.reason(),
                    relation.retryable(), relation.otherName()))).append('\n');
            }
        }
        return out.toString();
    }

    // ------------------------------------------------------------------ 解码

    /** 解码字节；null / 空数组按空索引（版本 0）。自动去掉 UTF-8 BOM。 */
    public static Decoded decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return new Decoded(new LocalAudioIndex(), 0, 0, 0, 0, 0);
        }
        return decode(new String(bytes, StandardCharsets.UTF_8));
    }

    /** 解码文本；null / 空串按空索引（版本 0）。容忍 BOM、CRLF 与空行。 */
    public static Decoded decode(String text) {
        LocalAudioIndex index = new LocalAudioIndex();
        if (text == null || text.isEmpty()) {
            return new Decoded(index, 0, 0, 0, 0, 0);
        }
        if (text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        int version = 0;
        int badLines = 0;
        int unknownOps = 0;
        TreeMap<String, FileData> fileRows = new TreeMap<String, FileData>();
        List<RelData> relRows = new ArrayList<RelData>();

        int start = 0;
        while (start < text.length()) {
            int newline = text.indexOf('\n', start);
            int end = newline < 0 ? text.length() : newline;
            String line = text.substring(start, end);
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            start = newline < 0 ? text.length() : newline + 1;
            if (line.trim().isEmpty()) {
                continue;
            }
            try {
                JsonElement root = new JsonParser().parse(line);
                if (root == null || !root.isJsonObject()) {
                    badLines++;
                    continue;
                }
                JsonObject object = root.getAsJsonObject();
                String op = requireString(object, "op");
                if (OP_VERSION.equals(op)) {
                    long rawVersion = requireLong(object, "v", 1L);
                    int value = rawVersion > Integer.MAX_VALUE
                        ? Integer.MAX_VALUE : (int) rawVersion;
                    version = Math.max(version, value);
                } else if (OP_FILE.equals(op)) {
                    String name = requireString(object, "name");
                    if (!LocalAudioIndex.isValidName(name)) {
                        throw new BadRowException();
                    }
                    long size = requireLong(object, "size", 0L);
                    long mtimeMs = requireLong(object, "mtimeMs", 0L);
                    TrackId sha1 = optionalSha1(object, "sha1");
                    // 同名多行以后者为准；TreeMap 同时保证最终按名字序截断
                    fileRows.put(name, new FileData(name, size, mtimeMs, sha1));
                } else if (OP_REL.equals(op)) {
                    String server = requireString(object, "server");
                    String name = requireString(object, "name");
                    String stateText = requireString(object, "state");
                    LocalAudioIndex.State state = LocalAudioIndex.State.parseOrNull(stateText);
                    String reason = optionalString(object, "reason", "");
                    String otherName = optionalString(object, "otherName", "");
                    boolean retryable = optionalBoolean(object, "retryable", false);
                    TrackId sha1 = optionalSha1(object, "sha1");
                    if (!LocalAudioIndex.isValidRelationSpec(server, name, state, reason,
                        retryable, otherName)) {
                        throw new BadRowException();
                    }
                    relRows.add(new RelData(server, name, sha1, state, reason, retryable,
                        otherName));
                } else {
                    // 认不出的 op：将来扩展记录类型时旧实现只跳过，不把整份文件当坏文件
                    unknownOps++;
                }
            } catch (BadRowException e) {
                badLines++;
            } catch (RuntimeException e) {
                // JSON 语法错误、深层结构异常等：单行坏，不影响其它行
                badLines++;
            }
        }

        int droppedFiles = 0;
        int keptFiles = 0;
        for (FileData row : fileRows.values()) {
            if (keptFiles >= LocalAudioIndex.MAX_FILES) {
                droppedFiles++;
                continue;
            }
            index.restoreIdentity(row.name, row.sizeBytes, row.modifiedMs, row.sha1);
            keptFiles++;
        }
        int droppedRelations = 0;
        for (RelData row : relRows) {
            if (!index.restoreRelation(row.server, row.name, row.sha1, row.state, row.reason,
                row.retryable, row.otherName)) {
                droppedRelations++;
            }
        }
        return new Decoded(index, version, badLines, unknownOps, droppedFiles, droppedRelations);
    }

    // ------------------------------------------------------------------ 行解析辅助

    private static String requireString(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive()
            || !element.getAsJsonPrimitive().isString()) {
            throw new BadRowException();
        }
        return element.getAsString();
    }

    private static String optionalString(JsonObject object, String key, String defaultValue) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) {
            return defaultValue;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new BadRowException();
        }
        return element.getAsString();
    }

    private static boolean optionalBoolean(JsonObject object, String key, boolean defaultValue) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) {
            return defaultValue;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
            throw new BadRowException();
        }
        return element.getAsBoolean();
    }

    /** 严格整数：只接受整数字面量（拒绝字符串、布尔、小数、指数与负值低于下限）。 */
    private static long requireLong(JsonObject object, String key, long minimum) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive()) {
            throw new BadRowException();
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (!primitive.isNumber()) {
            throw new BadRowException();
        }
        String raw = primitive.getAsString();
        if (raw.indexOf('.') >= 0 || raw.indexOf('e') >= 0 || raw.indexOf('E') >= 0) {
            throw new BadRowException();
        }
        long value;
        try {
            value = Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new BadRowException();
        }
        if (value < minimum) {
            throw new BadRowException();
        }
        return value;
    }

    /** sha1 字段：缺失、null 或不是 40 位十六进制都按空处理；非字符串类型算坏行。 */
    private static TrackId optionalSha1(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || element.isJsonNull()) {
            return null;
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new BadRowException();
        }
        return TrackId.parseOrNull(element.getAsString());
    }

    private static final class BadRowException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }

    private static final class FileData {
        private final String name;
        private final long sizeBytes;
        private final long modifiedMs;
        private final TrackId sha1;

        private FileData(String name, long sizeBytes, long modifiedMs, TrackId sha1) {
            this.name = name;
            this.sizeBytes = sizeBytes;
            this.modifiedMs = modifiedMs;
            this.sha1 = sha1;
        }
    }

    private static final class RelData {
        private final String server;
        private final String name;
        private final TrackId sha1;
        private final LocalAudioIndex.State state;
        private final String reason;
        private final boolean retryable;
        private final String otherName;

        private RelData(String server, String name, TrackId sha1, LocalAudioIndex.State state,
                        String reason, boolean retryable, String otherName) {
            this.server = server;
            this.name = name;
            this.sha1 = sha1;
            this.state = state;
            this.reason = reason;
            this.retryable = retryable;
            this.otherName = otherName;
        }
    }

    // ------------------------------------------------------------------ 行模型（字段顺序即 JSON 字段顺序）

    private static final class VersionRow {
        String op = OP_VERSION;
        int v = VERSION;
    }

    private static final class FileRow {
        String op = OP_FILE;
        String name;
        long size;
        long mtimeMs;
        String sha1;

        FileRow(String name, long size, long mtimeMs, String sha1) {
            this.name = name;
            this.size = size;
            this.mtimeMs = mtimeMs;
            this.sha1 = sha1;
        }
    }

    private static final class RelRow {
        String op = OP_REL;
        String server;
        String name;
        String sha1;
        String state;
        String reason;
        boolean retryable;
        String otherName;

        RelRow(String server, String name, String sha1, String state, String reason,
               boolean retryable, String otherName) {
            this.server = server;
            this.name = name;
            this.sha1 = sha1;
            this.state = state;
            this.reason = reason;
            this.retryable = retryable;
            this.otherName = otherName;
        }
    }
}
