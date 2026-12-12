package com.ginka.explainstone.client;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;

import com.ginka.explainstone.logic.LocalFile;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggCodec;

/**
 * 本机 {@code music/}（以及并排的 {@code rejected/}）的**后台目录索引**。
 *
 * <p>为什么要有它：上传界面与自动上传都要回答"本机现在有哪些文件、各是什么编码"。若各自在主线程
 * 上做——上传界面每 0.5 秒 {@code listFiles} + 逐个读 8KB 页头，自动上传每 2 秒 {@code listFiles}
 * ——一页几十首就是几十次开文件，主线程一停就轮到音频缓冲饿死。
 *
 * <p>只有这里碰磁盘：一条常驻 daemon 线程按需重扫，结果是一份不可变快照
 * （{@link #entries()}）。界面与自动上传都只读快照——**读快照不落盘**，所以开界面不再有 I/O。
 *
 * <p>编码判定按「名字 + 体积 + 修改时间」缓存：同名文件被替换时这三项一定变，判定跟着更新；
 * 内容没变的文件不必每个扫描周期重开一次。
 *
 * <p><b>{@code rejected/} 也在这里扫</b>：那一格是被投放口挪出来的失败品（格式不对、超单文件上限）
 * 与下架后剩下的实体。它们**不在** {@link #entries()} 里——自动上传与「全部上传」只看投放口那份
 * 快照；上传页多画一段，是为了让"我拖进去的歌不见了"有个看得见的下落。
 */
public final class LocalMusicIndex {

    /** 两次重扫的最小间隔：界面 0.5 秒刷新一次，这里再收一道，避免连点重扫打出密集 I/O。 */
    private static final long MIN_INTERVAL_MS = 200L;

    private static volatile File dir;
    private static volatile List<LocalFile> entries = Collections.emptyList();
    /**
     * 拒收区（{@code config/explainstone/rejected/}）的快照，**按被拒时间从新到旧**。
     *
     * <p>为什么不按名字排：这一格里的名字是"玩家原来那个名字"或"内容哈希"，按名字排对他没有意义；
     * 而他多半是来找"刚才拖错的那份"，最近被拒的排在最上面最省事。
     */
    private static volatile List<LocalFile> rejected = Collections.emptyList();
    /** 拒收区目录；{@code null} = 没有（多人服上本机不会有这一格）。 */
    private static volatile File rejectDir;


    private static final ExecutorService SCANNER =
        Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "explainstone-local-index");
                thread.setDaemon(true);
                return thread;
            }
        });
    private static final AtomicBoolean QUEUED = new AtomicBoolean(false);
    private static long lastRequestMs;

    /** 名字 → 上次判定的（体积 + 修改时间 + 编码）。只在扫描线程读写。 */
    private static final Map<String, CodecInfo> CODECS = new ConcurrentHashMap<String, CodecInfo>();

    private LocalMusicIndex() {
    }

    /** 客户端初始化时设一次（{@code ClientSetup#init}）。 */
    public static void setDir(File musicDir) {
        dir = musicDir;
        entries = Collections.emptyList();
        CODECS.clear();
        requestRefresh();
    }

    /**
     * 拒收区的位置：与 {@code music/} 并排（{@code ClientSetup#init} 里跟着一起设）。
     *
     * <p>**不建目录**：这一格只由服务端在真的挪文件时创建。多人服上本机没有它，这里就是一份空快照，
     * 上传页一行也不会多出来。
     */
    public static void setRejectDir(File directory) {
        rejectDir = directory;
        rejected = Collections.emptyList();
        requestRefresh();
    }

    /** 当前快照（不可变；可能比磁盘旧最多一个扫描周期）。 */
    public static List<LocalFile> entries() {
        return entries;
    }

    /** 拒收区的快照（不可变，按被拒时间从新到旧；可能为空）。 */
    public static List<LocalFile> rejected() {
        return rejected;
    }

    /** 最近一次扫描完成的时间（毫秒）；{@code 0} = 还没扫过。 */
    /** 排一次后台重扫（节流 + 合并：同一时刻最多一个任务在跑）。 */
    public static void requestRefresh() {
        long now = System.currentTimeMillis();
        if (now - lastRequestMs < MIN_INTERVAL_MS) {
            return;
        }
        lastRequestMs = now;
        if (!QUEUED.compareAndSet(false, true)) {
            return;
        }
        SCANNER.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    scanNow();
                } finally {
                    QUEUED.set(false);
                }
            }
        });
    }

    /** 只在扫描线程调用：整表替换，主线程看到的永远是一份完整的不可变列表。 */
    private static void scanNow() {
        scanMusic();
        scanReject();
    }

    /** 投放口：逐份判编码（一次 8KB 页头读），按名字排序。 */
    private static void scanMusic() {
        File directory = dir;
        if (directory == null || !directory.isDirectory()) {
            entries = Collections.emptyList();
            return;
        }
        File[] files = directory.listFiles();
        if (files == null) {
            entries = Collections.emptyList();
            return;
        }
        List<LocalFile> list = new ArrayList<LocalFile>(files.length);
        Set<String> seen = new HashSet<String>();
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            String name = file.getName();
            long size = file.length();
            long modified = file.lastModified();
            // 只认 .ogg：判编码要读文件头，没必要为 .mp3 这类（注定被判 BLOCKED）也读一遍
            Codec codec = name.toLowerCase(Locale.ROOT).endsWith(".ogg")
                ? codecOf(file, name, size, modified) : Codec.UNKNOWN;
            list.add(new LocalFile(file, name, size, modified, codec));
            seen.add(name);
        }
        // 名字排序：多首同时拷进来时按字典序处理，行为可预期（不是"随文件系统高兴"）
        Collections.sort(list, new Comparator<LocalFile>() {
            @Override
            public int compare(LocalFile left, LocalFile right) {
                return left.name().compareTo(right.name());
            }
        });
        // 已经不在目录里的名字别一直占着缓存（玩家删歌 / 改名会把条目留下来）
        CODECS.keySet().retainAll(seen);
        entries = Collections.unmodifiableList(list);
    }

    /**
     * 拒收区：**不读页头**（这一页只画名字与体积，不播也不传），按被拒时间从新到旧。
     *
     * <p>不判编码还有一个原因：{@code rejected/} 里的名字可能和投放口里某一首同名（原件被挪走、
     * 玩家又放了一份改好的），按名字缓存编码就会把这一格染上错的「· Opus」。所以这里一律
     * {@link Codec#UNKNOWN}。
     */
    private static void scanReject() {
        File directory = rejectDir;
        if (directory == null || !directory.isDirectory()) {
            rejected = Collections.emptyList();
            return;
        }
        File[] files = directory.listFiles();
        if (files == null) {
            rejected = Collections.emptyList();
            return;
        }
        List<LocalFile> list = new ArrayList<LocalFile>(files.length);
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            list.add(new LocalFile(file, file.getName(), file.length(), file.lastModified(),
                Codec.UNKNOWN));
        }
        Collections.sort(list, new Comparator<LocalFile>() {
            @Override
            public int compare(LocalFile left, LocalFile right) {
                // 新的在上；同一毫秒（一次挪进来好几个）按名字，免得顺序每次扫都不一样
                int byTime = Long.compare(right.modifiedMs(), left.modifiedMs());
                return byTime != 0 ? byTime : left.name().compareTo(right.name());
            }
        });
        rejected = Collections.unmodifiableList(list);
    }

    private static Codec codecOf(File file, String name, long size, long modified) {
        CodecInfo cached = CODECS.get(name);
        if (cached != null && cached.size == size && cached.modified == modified) {
            return cached.codec;
        }
        Codec detected = OggCodec.detect(file);
        CODECS.put(name, new CodecInfo(size, modified, detected));
        return detected;
    }

    /** 页头判定的一条缓存记录。 */
    private static final class CodecInfo {
        final long size;
        final long modified;
        final Codec codec;

        CodecInfo(long size, long modified, Codec codec) {
            this.size = size;
            this.modified = modified;
            this.codec = codec;
        }
    }
}
