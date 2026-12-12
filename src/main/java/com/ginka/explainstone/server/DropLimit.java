package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.DropFormats;
import com.ginka.explainstone.util.Log;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * 投放口与拒收区容量、以及**投放口支持的格式**的配置读写：`config/explainstone/limit.json`。
 *
 * <p><b>为什么单独一个文件</b>：`index.ndjson` 是数据、`history.ndjson` 是历史，改坏了都要心疼；
 * 这个文件只有两个上限和一份格式名单，改坏了最坏就是回默认值，不该和它们挤在一起。
 *
 * <p><b>文件不在就写一份默认值</b>：不写的话，管理员根本不知道有这些开关——"上限"与"格式名单"
 * 都是隐性行为，发现不了就等于没有。写出来的那份带 `_comment` 字段（Gson 读不认的字段会忽略），
 * 说明单位、下限与格式的写法。
 *
 * <p><b>老文件缺字段按默认值</b>：4.2.5 才有 `rejectLimitBytes`，4.2.8 才有 `dropFormats`。已经存在的
 * `limit.json` 里只有旧字段时，缺的那几项按默认走，**不回头改写人家的文件**——那会把管理员手写的
 * 注释、格式一并冲掉，而且他改的值本来就还在。
 *
 * <p><b>格式条目只认本构建真的能收的</b>：写成 {@code ["ogg","mp3"]} 也不会让模组突然能播 mp3，
 * 只会让 mp3 文件留在投放口里变成一首谁也播不了的歌。所以本构建不支持的格式**忽略并记一行 WARN**
 * （判据见 {@link DropFormats#normalize}）。改名册之后**重启生效**。
 *
 * <p><b>读一次就缓存</b>：它在扫描节拍里被调用（每 2 秒），每 tick 读盘没有意义。改完配置重启生效——
 * 这句话同时写在文件注释里，免得有人改完看不到效果。
 *
 * <p>文件结构：
 * <pre>
 *   { "_comment": "...", "dropLimitBytes": 1073741824, "storeLimitBytes": 0,
 *     "rejectLimitBytes": 536870912, "dropFormats": ["ogg"] }
 * </pre>
 */
final class DropLimit {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** 一份配置的三个值（读一次盘同时拿到，免得同一份文件读三遍）。 */
    static final class Values {
        /** 投放口（`music/`）总上限，已过 {@link DropCapacity#sanitizeLimit}。 */
        final long dropBytes;
        /** 曲库（`store/`）总上限；**0 = 不限**（负数也按 0 处理）。 */
        final long storeBytes;
        /** 拒收区（`rejected/`）总上限，已过 {@link DropCapacity#sanitizeRejectLimit}。 */
        final long rejectBytes;
        /** 投放口认的格式（已过 {@link DropFormats#normalize}）；非空。 */
        final List<String> formats;
        /** 哈希线程数；<b>0 = 自动</b>（集成服务端 2、专用服 1），1–8 之间有效。 */
        final int hashThreads;

        Values(long dropBytes, long storeBytes, long rejectBytes, List<String> formats,
               int hashThreads) {
            this.dropBytes = dropBytes;
            this.storeBytes = storeBytes;
            this.rejectBytes = rejectBytes;
            this.formats = formats == null || formats.isEmpty() ? DropFormats.DEFAULTS : formats;
            this.hashThreads = hashThreads;
        }
    }

    /** 缓存；{@code null} = 还没读过。{@link #reset()} 之后重新读。 */
    private static Values cached;

    private DropLimit() {
    }

    static File file() {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), "limit.json");
    }

    /** 投放口总上限（字节），已过 {@link DropCapacity#sanitizeLimit}。 */
    static synchronized long bytes() {
        return values().dropBytes;
    }

    /** 曲库（`store/`）总上限（字节）；**0 = 不限**。 */
    static synchronized long storeBytes() {
        return values().storeBytes;
    }

    /** 拒收区总上限（字节），已过 {@link DropCapacity#sanitizeRejectLimit}。 */
    static synchronized long rejectBytes() {
        return values().rejectBytes;
    }

    /** 投放口认的格式（小写、不带点、至少一项）。 */
    static synchronized List<String> formats() {
        return values().formats;
    }

    /**
     * 哈希线程数；0 = 自动（由调用方按"集成服务端 / 专用服"决定）。
     *
     * <p>为什么放在这份文件里：不值得为它再开一个配置文件。它不是"容量"，但同样是
     * "服主按自己的机器该改的那一栏"——机械盘 / 网络盘上把它设成 1，NVMe 上可以到 4–8。
     * 超过 8 一律按 8 算：再多只会让磁盘排队，还会和游戏抢核。
     */
    static synchronized int hashThreads() {
        return values().hashThreads;
    }

    /** 哈希线程数：缺项 / 负数 / 0 都是"自动"；上限 8。 */
    private static int hashThreads(Integer configured) {
        if (configured == null) {
            return 0;
        }
        int value = configured.intValue();
        if (value <= 0) {
            return 0;
        }
        return Math.min(value, 8);
    }

    /** 服务端关停时清缓存：换存档 / 重进世界后重新读一次盘，行为不依赖"上一次进程里读到了什么"。 */
    static synchronized void reset() {
        cached = null;
    }

    private static Values values() {
        if (cached == null) {
            cached = load();
        }
        return cached;
    }

    private static Values load() {
        File file = file();
        if (!file.isFile()) {
            Values written = writeDefault();
            Log.info("drop limit bytes=" + written.dropBytes
                + " reject=" + written.rejectBytes
                + " formats=" + written.formats
                + " source=default file=" + file.getAbsolutePath());
            return written;
        }
        Model model = readConfigured(file);
        if (model == null) {
            Log.warn("drop limit unusable, using defaults bytes=" + DropCapacity.DEFAULT_BYTES
                + " reject=" + DropCapacity.DEFAULT_REJECT_BYTES
                + " formats=" + DropFormats.DEFAULTS
                + " file=" + file.getAbsolutePath());
            return new Values(DropCapacity.DEFAULT_BYTES, 0L, DropCapacity.DEFAULT_REJECT_BYTES,
                DropFormats.DEFAULTS, 0);
        }
        Values values = new Values(dropLimit(model.dropLimitBytes, file),
            storeLimit(model.storeLimitBytes, file),
            rejectLimit(model.rejectLimitBytes, file),
            formats(model.dropFormats, file),
            hashThreads(model.hashThreads));
        Log.info("drop limit bytes=" + values.dropBytes + " source=file"
            + " store=" + (values.storeBytes == 0L ? "unlimited" : values.storeBytes)
            + " reject=" + values.rejectBytes
            + " formats=" + values.formats
            + " hashThreads=" + (values.hashThreads == 0 ? "auto" : values.hashThreads)
            + " file=" + file.getAbsolutePath());
        return values;
    }

    /**
     * 投放口上限：缺字段回默认值（不告警——老版本的配置文件本来就没有这一项），
     * 填得太小抬到下限（**必须告警**：否则管理员会以为自己的配置生效了）。
     */
    private static long dropLimit(Long configured, File file) {
        if (configured == null) {
            return DropCapacity.DEFAULT_BYTES;
        }
        long value = configured.longValue();
        long sanitized = DropCapacity.sanitizeLimit(value);
        warnRaised("drop", value, sanitized, DropCapacity.MIN_BYTES, file);
        return sanitized;
    }

    /** 拒收区上限：同上，但下限是 {@link DropCapacity#MIN_REJECT_BYTES}（与投放口不同）。 */
    private static long rejectLimit(Long configured, File file) {
        if (configured == null) {
            // 4.2.5 之前写下的 limit.json 里没有这个字段：按默认走，不回头改人家的文件
            return DropCapacity.DEFAULT_REJECT_BYTES;
        }
        long value = configured.longValue();
        long sanitized = DropCapacity.sanitizeRejectLimit(value);
        warnRaised("reject", value, sanitized, DropCapacity.MIN_REJECT_BYTES, file);
        return sanitized;
    }

    /**
     * 曲库（`store/`）总上限：**0 = 不限**（缺项也是 0）。
     *
     * <p>为什么默认不限：这个数一设，满了就是"谁也传不上去"，而 `store/` 里删一首等于对全体玩家
     * 下架（决策 AL 不允许自动淘汰）。所以先把账目和刹车装上，等真实用量出来再定数——
     * 没有测量的上限只是猜。
     *
     * <p>负数按 0 处理（当"不限"）并告警：那几乎一定是想写"不限"却多敲了一个负号。
     */
    private static long storeLimit(Long configured, File file) {
        if (configured == null) {
            return 0L;
        }
        long value = configured.longValue();
        if (value < 0L) {
            Log.warn("store limit negative, treated as unlimited configured=" + value
                + " file=" + file.getAbsolutePath());
            return 0L;
        }
        return value;
    }

    /**
     * 投放口格式：缺字段回默认（老配置文件没有这一项）；写了本构建不认的格式**必须告警**——
     * 否则管理员会以为那些文件会被收下，实际却会被挪进 `rejected/`。
     */
    private static List<String> formats(List<String> configured, File file) {
        if (configured == null) {
            return DropFormats.DEFAULTS;
        }
        List<String> effective = DropFormats.normalize(configured);
        List<String> ignored = DropFormats.ignored(configured);
        if (!ignored.isEmpty()) {
            Log.warn("drop format ignored formats=" + ignored
                + " effective=" + effective
                + " (this build can only ingest " + DropFormats.DEFAULTS + ")"
                + " file=" + file.getAbsolutePath());
        }
        if (effective.equals(DropFormats.DEFAULTS) && configured.isEmpty()) {
            Log.warn("drop format empty, using defaults formats=" + effective
                + " file=" + file.getAbsolutePath());
        }
        return effective;
    }

    private static void warnRaised(String scope, long configured, long sanitized, long min,
                                   File file) {
        if (sanitized != configured) {
            Log.warn("drop limit too small scope=" + scope + " raised bytes=" + sanitized
                + " configured=" + configured + " min=" + min
                + " file=" + file.getAbsolutePath());
        }
    }

    /** 读配置；文件坏了返回 {@code null}（调用方回默认值并记日志）。 */
    private static Model readConfigured(File file) {
        try {
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            return GSON.fromJson(text, Model.class);
        } catch (IOException e) {
            Log.warn("drop limit read failed", e);
            return null;
        } catch (RuntimeException e) {
            Log.warn("drop limit corrupt", e);
            return null;
        }
    }

    /**
     * 写一份默认配置。
     *
     * <p>写失败只记一行——配置读不到时会回默认值，容量治理照常工作，不该因此让服务端起不来。
     */
    private static Values writeDefault() {
        Values values = new Values(DropCapacity.DEFAULT_BYTES, 0L,
            DropCapacity.DEFAULT_REJECT_BYTES, DropFormats.DEFAULTS, 0);
        File file = file();
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            Log.warn("drop limit dir create failed: " + parent);
            return values;
        }
        String json = "{\n"
            + "  \"_comment\": \"dropLimitBytes = total size of the drop folder "
            + "(config/explainstone/music) in bytes; rejectLimitBytes = total size of the "
            + "quarantine folder (config/explainstone/rejected); dropFormats = file extensions "
            + "the drop folder accepts (lower-case, no dot). Files with any other extension are "
            + "moved to rejected/ on the next scan. Values below the minimum are raised to it. "
            + "Restart to apply. music min: " + DropCapacity.MIN_BYTES
            + ", rejected min: " + DropCapacity.MIN_REJECT_BYTES
            + ", this build ingests: " + DropFormats.DEFAULTS + ". storeLimitBytes = total size of "
            + "the catalog itself (config/explainstone/store), where the songs live; 0 = unlimited. "
            + "It only rejects new uploads when full -- it never deletes a song (deleting there "
            + "means unlisting it for every player). hashThreads = how many "
            + "tracks are hashed in parallel while importing; 0 = auto (2 on an integrated "
            + "server, 1 on a dedicated one). Raise it only if the audio folder sits on an SSD/NVMe; "
            + "on a spinning disk or a network share keep it at 1. Max 8.\",\n"
            + "  \"dropLimitBytes\": " + values.dropBytes + ",\n"
            + "  \"storeLimitBytes\": " + values.storeBytes + ",\n"
            + "  \"rejectLimitBytes\": " + values.rejectBytes + ",\n"
            + "  \"dropFormats\": [\"" + DropFormats.OGG + "\"],\n"
            + "  \"hashThreads\": " + values.hashThreads + "\n"
            + "}\n";
        File tmp = new File(file.getPath() + ".tmp");
        try {
            Files.write(tmp.toPath(), json.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            Log.warn("drop limit write failed file=" + file.getAbsolutePath(), e);
            tmp.delete();
        }
        return values;
    }

    private static final class Model {
        Long dropLimitBytes;
        /** 可选：曲库总上限；缺项 / 0 = 不限。 */
        Long storeLimitBytes;
        Long rejectLimitBytes;
        List<String> dropFormats;
        /** 可选：哈希线程数，0 / 缺项 = 自动。 */
        Integer hashThreads;
    }
}
