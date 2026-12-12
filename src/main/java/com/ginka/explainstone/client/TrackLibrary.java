package com.ginka.explainstone.client;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;

import com.ginka.explainstone.logic.LibraryFiles;
import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;

/**
 * 客户端可见的曲目列表，以及"这一首在本机哪儿"。
 *
 * <p>只做"扫目录给列表"与"按 id 找文件"这两件事，**没有槽位上限**（不做 64 首截断）。
 *
 * <p><b>列表与文件是两件事</b>：{@link #tracks()} 扫投放口 {@code music/}（"有什么名字"），
 * {@link #fileOf} 找曲库（"有没有这份内容"），后者**只认内容 id**。投放口里的原件不是播放源：
 * 它是名字，不是身份。
 *
 * <p><b>磁盘操作全部在客户端主线程之外</b>：目录扫描（{@code listFiles} + 每项 {@code isFile}）
 * 与"这一首本机有没有"（每行两次 {@code isFile/length}）都排进后台单线程。主线程只读内存里的
 * 快照，拿不到就先显示"检查中"，下一帧自然补上。
 *
 * <p>为什么要这样分：打开界面时主线程要在一帧里为一屏的行做几十次 {@code stat}，机械盘 / 杀软
 * 扫描下这一帧能到几十甚至几百毫秒——音频缓冲只有几百毫秒，主线程一停就听得出"卡一下再恢复"。
 * 界面卡几毫秒没人察觉，声音断一下人人听得见，所以宁可界面晚一帧出字。
 */
public final class TrackLibrary {

    /** 目录检查的最小间隔，避免每帧开一次目录。 */
    private static final long CHECK_INTERVAL_MS = 2000L;
    /** "本机有没有这一首"的结果保留多久；过期后先沿用旧值，同时排一次后台复查。 */
    private static final long PLAYABLE_TTL_MS = 1000L;

    private static volatile File musicDir;
    /** 从别的服取回来的曲库（{@code cache/<sha1>.ogg}）；没设置时这一档为空。 */
    private static volatile File cacheDir;
    /** 内容实体库（{@code store/<sha1>.ogg}）：单人里就是服务端那份（只读），多人下命中省一次下载。 */
    private static volatile File storeDir;
    /** 当前曲目名单（不可变快照，只由后台扫描线程替换）。 */
    private static volatile List<String> tracks = Collections.emptyList();
    private static volatile long lastCheckMs;
    private static volatile long lastModified = Long.MIN_VALUE;
    /**
     * 解析代次：目录重扫、换目录、缓存目录变化时 +1。
     *
     * <p>它只给"曲目名 → 本设备文件"的记忆表用（见 {@code SpeakerPlayback#trackFile}）：
     * 那条路径每 5 tick 对每块在播方块都要问一次"文件还在不在"，每次都做 stat 的话，
     * 几十块方块就是每秒上百次 stat 压在客户端主线程上。代次一变，记忆整表作废、重新问一次。
     */
    private static volatile long resolution;

    /** 目录扫描线程：{@code listFiles()} 在机械盘 / 网络盘上同样会卡，不能放主线程。 */
    private static final ExecutorService SCANNER = Executors.newSingleThreadExecutor(daemon("explainstone-scan"));
    /** 文件存在性检查线程：与扫描分开，免得一次大目录扫描把行状态拖住。 */
    private static final ExecutorService STATTER = Executors.newSingleThreadExecutor(daemon("explainstone-stat"));
    private static final AtomicBoolean SCAN_QUEUED = new AtomicBoolean(false);

    /** 名字 → "能不能播"（含检查时刻）；只由后台线程写，主线程读。 */
    private static final Map<String, Playable> PLAYABLE = new ConcurrentHashMap<String, Playable>();
    /** 已经在排队、还没算完的名字，避免同一帧重复提交。 */
    private static final Set<String> PENDING = Collections.newSetFromMap(
        new ConcurrentHashMap<String, Boolean>());

    private TrackLibrary() {
    }

    private static ThreadFactory daemon(final String name) {
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, name);
                thread.setDaemon(true);
                return thread;
            }
        };
    }

    public static void setMusicDir(File dir) {
        musicDir = dir;
        lastModified = Long.MIN_VALUE;
        resolution++;
        PLAYABLE.clear();
        rescan();
    }

    public static void setCacheDir(File dir) {
        cacheDir = dir;
        // 缓存目录换了，"哪一首在缓存里"的答案全变了
        resolution++;
    }

    /**
     * 设置内容实体库目录（{@code store/}）。
     *
     * <p>只在客户端初始化时调一次。**不要求目录存在**：多人下本机没有 {@code store/} 是正常的
     * （它属于单人存档的服务端），那边靠 {@code cache/}。
     */
    public static void setStoreDir(File dir) {
        storeDir = dir;
        resolution++;
    }

    /** 解析代次：变了就说明"曲目名 → 文件"的答案可能不再是上次那个（见字段注释）。 */
    public static long resolution() {
        return resolution;
    }

    /** 下载缓存目录；没初始化时返回 null（调用方据此跳过缓存）。 */
    public static File cacheDir() {
        return cacheDir;
    }

    /**
     * 某个 id 的缓存文件路径（不一定存在）。缓存是**内容寻址**的：同一份内容换个名字也算一份。
     */
    public static File cachedFileOf(TrackId id) {
        return LibraryFiles.child(cacheDir, id);
    }

    /** 这个 id 的内容在本设备上已经有了（缓存里有一份非空文件）。 */
    public static boolean hasCached(TrackId id) {
        File cached = cachedFileOf(id);
        return cached != null && cached.isFile() && cached.length() > 0L;
    }

    /**
     * 这首**本设备现在能不能出声**（同步版：会立刻做两次 {@code stat}）。
     *
     * <p>**不要从界面每帧调它**——一帧十几行就是几十次 {@code stat}，足以把主线程按出可听的停顿。
     * 界面用 {@link #playableStatus(String)}，
     * 它只读内存、拿不到就排后台。这里留给"已经在后台线程里"的调用方与需要立即答案的路径。
     */
    public static boolean hasPlayable(String name) {
        File file = fileOf(name);
        return file != null && file.isFile() && file.length() > 0L;
    }

    /**
     * 界面用的"能不能播"：**只读内存，永不落盘**。
     *
     * <p>返回值三态：{@code null} = 还没查过（界面显示"检查中"，同一帧已经排了后台检查）；
     * 其余是上次查到的答案（可能已经过期，过期时顺手排一次复查，界面先拿旧值，不闪）。
     *
     * <p>为什么允许"旧值"：文件刚下完最多晚一秒变字，比"每秒一次 stat 卡主线程"划算得多；
     * 而返回 null 会让界面闪一下"检查中"，只在第一次打开时出现。
     */
    public static Boolean playableStatus(String name) {
        if (name == null) {
            return Boolean.FALSE;
        }
        Playable entry = PLAYABLE.get(name);
        long now = System.currentTimeMillis();
        if (entry == null) {
            requestPlayable(name);
            return null;
        }
        if (now - entry.checkedAtMs >= PLAYABLE_TTL_MS) {
            requestPlayable(name);
        }
        return Boolean.valueOf(entry.playable);
    }

    /** 排一次后台检查（已在排队或刚查过的名字会被跳过）。 */
    public static void requestPlayable(String name) {
        if (name == null || !PENDING.add(name)) {
            return;
        }
        STATTER.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    boolean ok = hasPlayable(name);
                    PLAYABLE.put(name, new Playable(ok, System.currentTimeMillis()));
                } finally {
                    PENDING.remove(name);
                }
            }
        });
    }

    /** 当前可用曲目（不可变快照）。目录有变化时会在后台重扫，主线程不等它。 */
    public static List<String> tracks() {
        maybeRescan();
        return tracks;
    }

    /**
     * 曲目名 → 本设备曲库里的文件；没有就返回 null（调用方据此决定"要不要去要一份"）。
     *
     * <p>**只按内容 id 找**：取文件规则与理由都在 {@link LibraryFiles}，这里只多一步"名字 → id"。
     * 名单还没到（{@link ClientCatalog} 里没有这个名字）时一律返回 null——不知道是哪个内容，
     * 就不该猜一个文件出来播；单人开局几十 tick 内就到。
     *
     * <p>允许后台线程调用（"能不能播"的检查就走这里）：目录字段与 {@link ClientCatalog} 的索引
     * 都是 volatile 发布，读到的要么是旧快照、要么是新快照，不会读到半个表。
     */
    public static File fileOf(String name) {
        TrackEntry entry = ClientCatalog.entry(name);
        if (entry == null) {
            return null;
        }
        return LibraryFiles.resolve(cacheDir, storeDir, entry.id());
    }

    /** 最多每 {@link #CHECK_INTERVAL_MS} 让后台查一次目录 mtime；主线程只读一个时间戳。 */
    private static void maybeRescan() {
        if (musicDir == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastCheckMs < CHECK_INTERVAL_MS) {
            return;
        }
        lastCheckMs = now;
        if (!SCAN_QUEUED.compareAndSet(false, true)) {
            return;
        }
        SCANNER.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    checkAndScan();
                } finally {
                    SCAN_QUEUED.set(false);
                }
            }
        });
    }

    /** 后台线程：目录 mtime 变了就重扫。 */
    private static void checkAndScan() {
        File dir = musicDir;
        long modified = dir != null && dir.isDirectory() ? dir.lastModified() : 0L;
        if (modified != lastModified) {
            lastModified = modified;
            scanNow();
        }
    }

    /** 立刻重扫（也走后台；界面开「添加音乐」之后调它不会卡帧）。 */
    public static void rescan() {
        if (!SCAN_QUEUED.compareAndSet(false, true)) {
            return;
        }
        SCANNER.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    File dir = musicDir;
                    lastModified = dir != null && dir.isDirectory() ? dir.lastModified() : 0L;
                    scanNow();
                } finally {
                    SCAN_QUEUED.set(false);
                }
            }
        });
    }

    /** 只在后台线程调用：整表替换，主线程看到的永远是一份完整的不可变列表。 */
    private static void scanNow() {
        File dir = musicDir;
        if (dir == null || !dir.isDirectory()) {
            tracks = Collections.emptyList();
            PLAYABLE.clear();
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            tracks = Collections.emptyList();
            PLAYABLE.clear();
            return;
        }
        List<String> names = new ArrayList<String>();
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            String safe = TrackNames.sanitize(file.getName());
            if (safe != null) {
                names.add(safe);
            }
        }
        Collections.sort(names, String.CASE_INSENSITIVE_ORDER);
        tracks = Collections.unmodifiableList(names);
        // 目录变了：旧的行状态可能把"刚下好的歌"记成未下载，整表作废让界面重新查；
        // 解析代次一起涨，让引擎那份"名字 → 文件"的记忆也重算
        resolution++;
        PLAYABLE.clear();
    }

    /** 后台复查一份名单（上传页那种"一次要看很多行"的场景用）。 */
    public static void requestPlayable(Collection<String> names) {
        if (names == null) {
            return;
        }
        for (String name : names) {
            requestPlayable(name);
        }
    }

    /** 一次"能不能播"的结果。 */
    private static final class Playable {
        final boolean playable;
        final long checkedAtMs;

        Playable(boolean playable, long checkedAtMs) {
            this.playable = playable;
            this.checkedAtMs = checkedAtMs;
        }
    }
}
