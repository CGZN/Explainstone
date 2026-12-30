package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.DropFormats;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * 服务端设置读写：`config/explainstone/settings.json`（投放口与拒收区容量、投放口格式、
 * 哈希线程数、重扫投放口的间隔）。
 *
 * <p><b>为什么单独一个文件</b>：`index.ndjson` 是数据、`history.ndjson` 是历史，改坏了都要心疼；
 * 这个文件只有容量上限、格式名单与几个节拍选项，改坏了最坏就是回默认值，不该和它们挤在一起。
 *
 * <p><b>旧文件名 `limit.json`</b>：6.2.3 起改名成 `settings.json`（内容从"只有上限"扩到也管扫描节拍）。
 * 首次读取时若发现只有旧文件 `limit.json`，原地重命名为 `settings.json`（内容原样保留，管理员写的
 * `_comment` 与旧字段都不动），之后按新文件读；重命名失败则退回直接读旧文件并记一行 WARN，不写默认值
 * 把旧配置顶掉。两份都在时以 `settings.json` 为准、旧文件原样留着并记一行提示——管理员改旧文件
 * 看不到效果时必须能从日志里找到原因。
 *
 * <p><b>文件不在就写一份默认值</b>：不写的话，管理员根本不知道有这些开关——"上限"、"格式名单"与
 * "扫描节拍"都是隐性行为，发现不了就等于没有。写出来的那份带 `_comment` 字段（Gson 读不认的字段
 * 会忽略），说明单位、取值范围与格式的写法。
 *
 * <p><b>老文件缺字段按默认值</b>：4.2.5 才有 `rejectLimitBytes`，4.2.8 才有 `dropFormats`，
 * 5.0.2 才有 `hashThreads`，6.2.3 才有 `scanIntervalSeconds`。已经存在的文件里只有旧字段时，缺的
 * 那几项按默认走，**不回头改写人家的文件**——那会把管理员手写的注释、格式一并冲掉，而且他改的
 * 值本来就还在。
 *
 * <p><b>格式条目只认本构建真的能收的</b>：写成 {@code ["ogg","mp3"]} 也不会让模组突然能播 mp3，
 * 只会让 mp3 文件留在投放口里变成一首谁也播不了的歌。所以本构建不支持的格式**忽略并记一行 WARN**
 * （判据见 {@link DropFormats#normalize}）。改名册之后**重启生效**。
 *
 * <p><b>读一次就缓存</b>：它在扫描节拍里被调用（默认每 1–2 秒），每 tick 读盘没有意义。改完配置
 * 重启生效——这句话同时写在文件注释里，免得有人改完看不到效果。
 *
 * <p>文件结构：
 * <pre>
 *   { "_comment": "...", "dropLimitBytes": 1073741824, "storeLimitBytes": 0,
 *     "rejectLimitBytes": 536870912, "dropFormats": ["ogg"], "hashThreads": 0,
 *     "scanIntervalSeconds": 0 }
 * </pre>
 */
public final class ServerSettings {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** 当前文件名；4.2.0–6.2.2 叫 `limit.json`（见类注释的迁移规则）。 */
    private static final String FILE_NAME = "settings.json";

    /** 旧文件名：只在"新文件不存在"时读一次并改名成新文件。 */
    private static final String LEGACY_FILE_NAME = "limit.json";

    /**
     * `scanIntervalSeconds` 的上限：300 秒（5 分钟）。
     *
     * <p>再大就接近"等于关掉热更新"了，而投放口本来就是给"拷进去就该出现在列表里"用的；
     * 超过上限按 300 算并记一行 WARN。
     */
    static final int MAX_SCAN_INTERVAL_SECONDS = 300;

    /** 一份配置的全部值（读一次盘同时拿到，免得同一份文件读多遍）。 */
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
        /** 重扫 `music/` 的间隔（秒）；<b>0 = 自动</b>（集成服务端 1 秒、专用服 2 秒）。 */
        final int scanIntervalSeconds;

        Values(long dropBytes, long storeBytes, long rejectBytes, List<String> formats,
               int hashThreads, int scanIntervalSeconds) {
            this.dropBytes = dropBytes;
            this.storeBytes = storeBytes;
            this.rejectBytes = rejectBytes;
            this.formats = formats == null || formats.isEmpty() ? DropFormats.DEFAULTS : formats;
            this.hashThreads = hashThreads;
            this.scanIntervalSeconds = scanIntervalSeconds;
        }
    }

    /** 设置加载线程名（不会在 tick 线程读盘，固定成一条 daemon 便于排查）。 */
    static final String THREAD_NAME = "explainstone-settings";

    private static final ExecutorService WORKER = Threads.single(THREAD_NAME);

    /** 调度口子：把执行器换成测试自己的手动队列，验证加载任务不乱跑。 */
    interface TaskQueue {
        void execute(ExecutorService fallback, Runnable task);
    }

    private static volatile TaskQueue taskQueue;

    static void setTaskQueueForTest(TaskQueue queue) {
        taskQueue = queue;
    }

    /** 加载完成但还没应用的设置（后台只放结果，共享值只由 {@link #applyLoaded()} 改）。 */
    private static final class Loaded {
        final long generation;
        final int epoch;
        final Values values;

        Loaded(long generation, int epoch, Values values) {
            this.generation = generation;
            this.epoch = epoch;
            this.values = values;
        }
    }

    /** 当前生效的值：加载完成前一直是默认值，读盘结果由主线程在 {@link #applyLoaded()} 应用。 */
    private static volatile Values current = defaults();

    /** 每次 {@link #reset()} 递增：旧任务回来时按代次丢弃，避免把上一个存档的设置写回来。 */
    private static final AtomicLong GENERATION = new AtomicLong();

    /** 后台已读完、等主线程应用的设置（跨代次结果由 {@link #applyLoaded()} 丢弃）。 */
    private static final ConcurrentLinkedQueue<Loaded> COMPLETED =
        new ConcurrentLinkedQueue<Loaded>();

    private ServerSettings() {
    }

    static File file() {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), FILE_NAME);
    }

    /** 旧版 `limit.json`：只在迁移与"两份都在"的日志里用到。 */
    static File legacyFile() {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), LEGACY_FILE_NAME);
    }

    /** 投放口总上限（字节），已过 {@link DropCapacity#sanitizeLimit}。 */
    static long bytes() {
        return current.dropBytes;
    }

    /** 曲库（`store/`）总上限（字节）；**0 = 不限**。 */
    static long storeBytes() {
        return current.storeBytes;
    }

    /** 拒收区总上限（字节），已过 {@link DropCapacity#sanitizeRejectLimit}。 */
    static long rejectBytes() {
        return current.rejectBytes;
    }

    /** 投放口认的格式（小写、不带点、至少一项）。 */
    static List<String> formats() {
        return current.formats;
    }

    /**
     * 哈希线程数；0 = 自动（由调用方按"集成服务端 / 专用服"决定）。
     *
     * <p>为什么放在这份文件里：不值得为它再开一个配置文件。它不是"容量"，但同样是
     * "服主按自己的机器该改的那一栏"——机械盘 / 网络盘上把它设成 1，NVMe 上可以到 4–8。
     * 超过 8 一律按 8 算：再多只会让磁盘排队，还会和游戏抢核。
     */
    static int hashThreads() {
        return current.hashThreads;
    }

    /**
     * 重扫投放口的间隔（秒）；**0 = 自动**（集成服务端 1 秒、专用服 2 秒）。
     *
     * <p>为什么放在这份文件里：重扫跑在服务端 tick 线程上，一轮是"拒收治理 + 限额 + 目录列举"
     * 多趟 IO 加逐文件 stat，耗时随 `music/` 里的文件数增长；几百首以内默认值无感，几千首或网络盘上
     * 就该由服主把间隔调大。它同样是"服主按自己的盘与曲库规模该改的那一栏"，和容量放一起。
     */
    static int scanIntervalSeconds() {
        return current.scanIntervalSeconds;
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

    /**
     * 扫描间隔（秒）：缺项 / 0 = 自动；负数按自动处理并告警（几乎一定是手滑）；
     * 超过 {@link #MAX_SCAN_INTERVAL_SECONDS} 按上限算并告警（否则管理员以为设了更大的值）。
     */
    private static int scanIntervalSeconds(Integer configured, File file) {
        if (configured == null) {
            return 0;
        }
        int value = configured.intValue();
        if (value < 0) {
            Log.warn("settings scanIntervalSeconds negative, using auto configured=" + value
                + " file=" + file.getAbsolutePath());
            return 0;
        }
        if (value > MAX_SCAN_INTERVAL_SECONDS) {
            Log.warn("settings scanIntervalSeconds too large, capped value=" + value
                + " max=" + MAX_SCAN_INTERVAL_SECONDS
                + " file=" + file.getAbsolutePath());
            return MAX_SCAN_INTERVAL_SECONDS;
        }
        return value;
    }

    /**
     * 服务端关停 / 换存档：立即回到默认值并作废在途加载（决策 DN：不读盘、不阻塞）。
     *
     * <p>先把代次推上去，后台旧任务回来时看到代次不符就不写默认文件、也不入结果队列；
     * {@link #current} 回到默认值，加载完成前所有调用方按默认值继续跑。
     */
    static void reset() {
        GENERATION.incrementAndGet();
        current = defaults();
        COMPLETED.clear();
    }

    /**
     * 启动时异步加载设置（{@code Explainstone#serverStarting} 调）：只入队，不在调用线程碰盘。
     *
     * <p>后台线程只做读文件 / 迁移 / 写默认，并把结果放进 {@link #COMPLETED}；真正生效由主线程
     * 每 tick 的 {@link #applyLoaded()} 完成——共享值 {@link #current} 不在后台写。
     */
    public static void loadAsync() {
        final long generation = GENERATION.get();
        final int epoch = ServerSessionEpoch.current();
        final File file = file();
        final File legacy = legacyFile();
        Runnable task = new Runnable() {
            @Override
            public void run() {
                if (!isStillValid(generation, epoch)) {
                    return;
                }
                Values loaded = load(file, legacy, generation, epoch);
                if (loaded == null || !isStillValid(generation, epoch)) {
                    return;
                }
                COMPLETED.add(new Loaded(generation, epoch, loaded));
            }
        };
        try {
            TaskQueue queue = taskQueue;
            if (queue != null) {
                queue.execute(WORKER, task);
            } else {
                WORKER.execute(task);
            }
        } catch (RuntimeException e) {
            Log.warn("settings load schedule failed", e);
        }
    }

    /**
     * 主线程每 tick 应用后台加载结果（{@code CatalogTicker} 调）：代次或会话代次已变的结果丢弃。
     * 常驻路径只是查一眼空队列，纯内存操作。
     */
    static void applyLoaded() {
        Loaded loaded;
        while ((loaded = COMPLETED.poll()) != null) {
            if (!isStillValid(loaded.generation, loaded.epoch)) {
                continue;
            }
            current = loaded.values;
        }
    }

    private static boolean isStillValid(long generation, int epoch) {
        return GENERATION.get() == generation && ServerSessionEpoch.isCurrent(epoch);
    }

    private static Values load(File file, File legacy, long generation, int epoch) {
        if (!isStillValid(generation, epoch)) {
            return null;
        }
        // 迁移：只有旧文件时先把它改成新名字（内容一个字节不动）。改成了就按新文件继续读；
        // 改失败（只读目录 / 被占用）则退回读旧文件并告警——不能转而写一份默认 settings.json，
        // 那会让管理员原来的上限全部失效。
        if (!file.isFile() && legacy.isFile()) {
            // 迁移是磁盘副作用：动手前再核一次代次，旧任务不许把上一个存档的配置改名
            if (!isStillValid(generation, epoch)) {
                return null;
            }
            if (migrateLegacy(legacy, file, generation, epoch)) {
                Log.info("settings migrated " + LEGACY_FILE_NAME + " -> " + FILE_NAME
                    + " file=" + file.getAbsolutePath());
            } else {
                if (!isStillValid(generation, epoch)) {
                    return null;
                }
                return loadLegacyFallback(legacy, file);
            }
        }
        if (!isStillValid(generation, epoch)) {
            return null;
        }
        if (!file.isFile()) {
            Values written = writeDefault(file, generation, epoch);
            if (written == null) {
                return null;
            }
            Log.info("settings defaults drop=" + written.dropBytes
                + " reject=" + written.rejectBytes
                + " formats=" + written.formats
                + " scanInterval=" + describeInterval(written.scanIntervalSeconds)
                + " source=default file=" + file.getAbsolutePath());
            return written;
        }
        if (legacy.isFile()) {
            Log.info("settings: both " + FILE_NAME + " and " + LEGACY_FILE_NAME
                + " exist, using " + FILE_NAME + " (legacy file ignored) file="
                + file.getAbsolutePath());
        }
        Model model = readConfigured(file);
        if (model == null) {
            Log.warn("settings unusable, using defaults drop=" + DropCapacity.DEFAULT_BYTES
                + " reject=" + DropCapacity.DEFAULT_REJECT_BYTES
                + " formats=" + DropFormats.DEFAULTS
                + " file=" + file.getAbsolutePath());
            return defaults();
        }
        Values values = new Values(dropLimit(model.dropLimitBytes, file),
            storeLimit(model.storeLimitBytes, file),
            rejectLimit(model.rejectLimitBytes, file),
            formats(model.dropFormats, file),
            hashThreads(model.hashThreads),
            scanIntervalSeconds(model.scanIntervalSeconds, file));
        Log.info("settings drop=" + values.dropBytes + " source=file"
            + " store=" + (values.storeBytes == 0L ? "unlimited" : values.storeBytes)
            + " reject=" + values.rejectBytes
            + " formats=" + values.formats
            + " hashThreads=" + (values.hashThreads == 0 ? "auto" : values.hashThreads)
            + " scanInterval=" + describeInterval(values.scanIntervalSeconds)
            + " file=" + file.getAbsolutePath());
        return values;
    }

    /** 旧文件重命名失败：直接读它（行为与升级前一致），并让调用方知道新文件没写成。 */
    private static Values loadLegacyFallback(File legacy, File target) {
        Log.warn("settings migration failed, reading legacy " + LEGACY_FILE_NAME
            + " (will retry next start) source=" + legacy.getAbsolutePath()
            + " target=" + target.getAbsolutePath());
        Model model = readConfigured(legacy);
        if (model == null) {
            Log.warn("legacy settings unusable, using defaults file=" + legacy.getAbsolutePath());
            return defaults();
        }
        return new Values(dropLimit(model.dropLimitBytes, legacy),
            storeLimit(model.storeLimitBytes, legacy),
            rejectLimit(model.rejectLimitBytes, legacy),
            formats(model.dropFormats, legacy),
            hashThreads(model.hashThreads),
            scanIntervalSeconds(model.scanIntervalSeconds, legacy));
    }

    /** 把旧文件原地改名成新文件；目标已存在、代次已变或改名失败返回 false（不覆盖已有的新文件）。 */
    private static boolean migrateLegacy(File legacy, File target, long generation, int epoch) {
        if (target.isFile() || !isStillValid(generation, epoch)) {
            return false;
        }
        try {
            Files.move(legacy.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException atomicFailed) {
            if (!isStillValid(generation, epoch)) {
                return false;
            }
            try {
                Files.move(legacy.toPath(), target.toPath());
                return true;
            } catch (IOException e) {
                Log.warn("settings rename failed legacy=" + legacy.getAbsolutePath()
                    + " target=" + target.getAbsolutePath(), e);
                return false;
            }
        }
    }

    private static Values defaults() {
        return new Values(DropCapacity.DEFAULT_BYTES, 0L, DropCapacity.DEFAULT_REJECT_BYTES,
            DropFormats.DEFAULTS, 0, 0);
    }

    private static String describeInterval(int seconds) {
        return seconds == 0 ? "auto" : seconds + "s";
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
            // 4.2.5 之前写下的配置文件里没有这个字段：按默认走，不回头改人家的文件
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
            Log.warn("settings read failed", e);
            return null;
        } catch (RuntimeException e) {
            Log.warn("settings corrupt", e);
            return null;
        }
    }

    /**
     * 写一份默认配置。
     *
     * <p>写失败只记一行——配置读不到时会回默认值，容量治理照常工作，不该因此让服务端起不来。
     */
    private static Values writeDefault(File file, long generation, int epoch) {
        Values values = defaults();
        if (!isStillValid(generation, epoch)) {
            return null;
        }
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            Log.warn("settings dir create failed: " + parent);
            return values;
        }
        String json = "{\n"
            + "  \"_comment\": \"dropLimitBytes = total size of the drop folder "
            + "(config/explainstone/music) in bytes; rejectLimitBytes = total size of the "
            + "quarantine folder (config/explainstone/rejected); dropFormats = file extensions "
            + "the drop folder accepts (lower-case, no dot). Files with any other extension are "
            + "moved to rejected/ on the next scan. Values below the minimum are raised to it. "
            + "music min: " + DropCapacity.MIN_BYTES
            + ", rejected min: " + DropCapacity.MIN_REJECT_BYTES
            + ", this build ingests: " + DropFormats.DEFAULTS + ". storeLimitBytes = total size of "
            + "the catalog itself (config/explainstone/store), where the songs live; 0 = unlimited. "
            + "It only rejects new uploads when full -- it never deletes a song (deleting there "
            + "means unlisting it for every player). hashThreads = how many "
            + "tracks are hashed in parallel while importing; 0 = auto (2 on an integrated "
            + "server, 1 on a dedicated one). Raise it only if the audio folder sits on an SSD/NVMe; "
            + "on a spinning disk or a network share keep it at 1. Max 8. "
            + "scanIntervalSeconds = how often the server rescans the drop folder (music/) "
            + "for changes; 0 = auto (1 s on an integrated server, 2 s on a dedicated one), "
            + "otherwise 1-" + MAX_SCAN_INTERVAL_SECONDS + ". The scan runs on the server tick thread "
            + "and stats every file, so raise it if music/ holds thousands of songs or sits on a "
            + "slow/network disk. All settings are read once; restart to apply.\",\n"
            + "  \"dropLimitBytes\": " + values.dropBytes + ",\n"
            + "  \"storeLimitBytes\": " + values.storeBytes + ",\n"
            + "  \"rejectLimitBytes\": " + values.rejectBytes + ",\n"
            + "  \"dropFormats\": [\"" + DropFormats.OGG + "\"],\n"
            + "  \"hashThreads\": " + values.hashThreads + ",\n"
            + "  \"scanIntervalSeconds\": " + values.scanIntervalSeconds + "\n"
            + "}\n";
        File tmp = new File(file.getPath() + ".tmp");
        if (!isStillValid(generation, epoch)) {
            return null;
        }
        try {
            Files.write(tmp.toPath(), json.getBytes(StandardCharsets.UTF_8));
            if (!isStillValid(generation, epoch)) {
                tmp.delete();
                return null;
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            Log.warn("settings write failed file=" + file.getAbsolutePath(), e);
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
        /** 可选：重扫 `music/` 的间隔（秒），0 / 缺项 = 自动。 */
        Integer scanIntervalSeconds;
    }
}
