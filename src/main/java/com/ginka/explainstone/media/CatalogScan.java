package com.ginka.explainstone.media;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import com.ginka.explainstone.logic.TrackNames;

/**
 * 扫一次音频文件目录，产出一份**不可变快照**（条目 + 指纹）。只用 NIO 文件 API，不引用 Minecraft。
 *
 * <p><b>为什么单独成类</b>：热更新的出口是"补歌免重启"，而这条链里唯一能脱离游戏断言的就是这一步——
 * "往目录里加一首，指纹必须变；覆盖同名文件，指纹也必须变"。抽出来之后 {@code CatalogScanTest}
 * 可以用临时目录把四种变化（增/删/改名/同名覆盖）全测一遍，不用起客户端。
 *
 * <p><b>指纹算法见决策 AD</b>：对**按名字排序**的每条（名字 + 大小 + mtime 毫秒）做 64 位 FNV-1a。
 * 排序是必需的——目录遍历的顺序在 Windows 与 Linux 上不一致，不排序会让同一份目录
 * 算出两个指纹，版本号就会"莫名其妙 +1"。
 *
 * <p>指纹只用于"变没变"，<b>不是</b>对外的版本号：协议要用 `>` 比较、日志要能看出"第几次变更"，
 * 这两件事哈希值都做不到。对外的 {@code version} 由 {@code CatalogStore} 单调 +1。
 */
public final class CatalogScan {

    /**
     * 一条扫描结果。`mtimeMs` 只参与指纹、不发客户端；`durationMs` 只是扫描时的占位（恒为 0，
     * 时长以 `index.ndjson` 与 `OggDuration` 解析为准），**不参与指纹**——时长来自 `index.ndjson` 而不是目录本身。
     */
    public static final class Entry {
        public final String name;
        public final long sizeBytes;
        public final long mtimeMs;
        public final long durationMs;

        public Entry(String name, long sizeBytes, long mtimeMs, long durationMs) {
            this.name = name;
            this.sizeBytes = sizeBytes;
            this.mtimeMs = mtimeMs;
            this.durationMs = durationMs;
        }
    }

    /**
     * 一次扫描的结果：按名字排序的条目 + 指纹 + **被忽略的文件**。
     *
     * <p>为什么要把"被忽略的"带出来：往目录里丢一个 `.mp3`、或者名字带非法字符的文件，会被
     * 过滤掉——这类文件**指纹不变、目录里也没有任何可见变化**，
     * 表现与"服务端根本没扫到"完全一样。带出名字让服务端能打一行日志，把静默失败变成可自证的。
     */
    public static final class Snapshot {
        private final List<Entry> entries;
        private final List<String> skipped;
        public final long fingerprint;

        Snapshot(List<Entry> entries, List<String> skipped, long fingerprint) {
            this.entries = Collections.unmodifiableList(entries);
            this.skipped = Collections.unmodifiableList(skipped);
            this.fingerprint = fingerprint;
        }

        public List<Entry> entries() {
            return entries;
        }

        /** 目录里有、但没被收进来的文件名（带简短原因），已排序。 */
        public List<String> skipped() {
            return skipped;
        }

        public int size() {
            return entries.size();
        }

        public boolean isEmpty() {
            return entries.isEmpty();
        }
    }

    /**
     * 目录里一个普通文件在**一次**属性读取里拿到的三样东西：名字、大小、mtime。
     *
     * <p>扫描与投放口治理（拒收 / 超限淘汰）都要这三样。{@link #inspect} 一次列目录、
     * 每个文件只读一次 {@code BasicFileAttributes}，把结果交出来给两条规则共用，
     * 不让每条规则各自枚举目录、逐文件 stat。
     */
    public static final class FileInfo {
        public final String name;
        public final long sizeBytes;
        public final long mtimeMs;
        /** 文件标识（inode / NTFS file index 的字符串形式；文件系统不支持时为 null），用于识别同名替换。 */
        public final String fileKey;

        FileInfo(String name, long sizeBytes, long mtimeMs, String fileKey) {
            this.name = name;
            this.sizeBytes = sizeBytes;
            this.mtimeMs = mtimeMs;
            this.fileKey = fileKey;
        }
    }

    /**
     * 一次 {@link #inspect} 的结果：给对外快照（条目 / 忽略名单 / 指纹）**加上**目录里的全部普通文件。
     *
     * <p>{@code files} 含未被收录的普通文件（`.mp3`、空文件、超大文件）：投放口拒收与超限淘汰要用
     * 它们；子目录与非普通文件不在其中（只收普通文件）。
     */
    public static final class Listing {
        private final Snapshot snapshot;
        private final List<FileInfo> files;
        private final List<String> directories;
        private final boolean readable;

        Listing(Snapshot snapshot, List<FileInfo> files, List<String> directories,
                boolean readable) {
            this.snapshot = snapshot;
            this.files = files == null
                ? Collections.<FileInfo>emptyList() : Collections.unmodifiableList(files);
            this.directories = directories == null
                ? Collections.<String>emptyList() : Collections.unmodifiableList(directories);
            this.readable = readable;
        }

        public Snapshot snapshot() {
            return snapshot;
        }

        /** 目录里全部普通文件的属性（按名字排序）。目录不存在 / 读不出时为空表。 */
        public List<FileInfo> files() {
            return files;
        }

        /**
         * 目录里子目录的名字（按名字排序）。实体审计用它判"投放口里这个同名原件还在不在"：
         * 同名**目录**也算存在，不能因为不是普通文件就当成"两处都没有"而下架（G.8 A5）。
         */
        public List<String> directories() {
            return directories;
        }

        /**
         * 目录是否真的读得出来：{@code false} = 不存在或列举失败。
         *
         * <p>实体审计靠它区分"投放口里没有这个原件"（该下架）与"整个目录读不出来"（先不乱动）——
         * 与 `EntityAudit` 的三态判据同一条底线。
         */
        public boolean readable() {
            return readable;
        }
    }

    private static final Comparator<FileInfo> BY_FILE_NAME = new Comparator<FileInfo>() {
        @Override
        public int compare(FileInfo left, FileInfo right) {
            return left.name.compareTo(right.name);
        }
    };

    /** 名字排序：先不分大小写（与 `TrackLibrary` 的展示顺序一致），再按原名兜底保证全序。 */
    private static final Comparator<Entry> BY_NAME = new Comparator<Entry>() {
        @Override
        public int compare(Entry left, Entry right) {
            int insensitive = String.CASE_INSENSITIVE_ORDER.compare(left.name, right.name);
            return insensitive != 0 ? insensitive : left.name.compareTo(right.name);
        }
    };

    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    private CatalogScan() {
    }

    /**
     * 扫一个目录。
     *
     * @param dir      音频文件目录；不存在或不是目录时返回空快照（不抛异常——目录是玩家可能删掉的）
     * @param maxBytes 单文件上限，与传输层同量级；超了当"不存在"
     */
    public static Snapshot scan(File dir, long maxBytes) {
        return inspect(dir, maxBytes).snapshot();
    }

    /**
     * 一次列目录 + 每文件一次属性读取：同时产出扫描快照与全部普通文件属性。
     *
     * <p>用 `Files.readAttributes` 而不是 `File.isFile()/length()/lastModified()` 分开取：
     * Windows 上那三个方法各是一次系统调用，这里一次拿全。单个条目在列举与读属性之间消失
     * （管理员正在删/改名）就跳过它，下一轮再看。
     *
     * <p>目录不存在 / 不是目录 / 列举失败：返回空快照且 {@link Listing#readable()} 为 false
     * （旧 {@link #scan} 同样把这类目录当空，指纹是空目录那一份）。
     */
    public static Listing inspect(File dir, long maxBytes) {
        DirContents contents = listContents(dir, REAL_OPENER);
        if (contents == null) {
            List<Entry> emptyEntries = new ArrayList<Entry>();
            List<String> emptySkipped = new ArrayList<String>();
            return new Listing(new Snapshot(emptyEntries, emptySkipped, fingerprintOf(emptyEntries)),
                Collections.<FileInfo>emptyList(), Collections.<String>emptyList(), false);
        }
        List<FileInfo> files = contents.files;
        List<Entry> entries = new ArrayList<Entry>();
        List<String> skipped = new ArrayList<String>();
        for (FileInfo info : files) {
            String raw = info.name;
            String safe = TrackNames.sanitize(raw);
            // 与 AudioStore.resolve 同一条判据：clean 过之后必须与原名完全一致，
            // 否则 ../ 这类名字会被"清洗成"另一个合法名字，等于绕过路径检查
            if (safe == null || !safe.equals(raw)) {
                skipped.add(raw + "（" + rejectReason(raw) + "）");
                continue;
            }
            if (info.sizeBytes <= 0L) {
                skipped.add(raw + "（空文件）");
                continue;
            }
            if (info.sizeBytes > maxBytes) {
                skipped.add(raw + "（超过单文件上限）");
                continue;
            }
            entries.add(new Entry(safe, info.sizeBytes, info.mtimeMs, 0L));
        }
        Collections.sort(entries, BY_NAME);
        Collections.sort(skipped, String.CASE_INSENSITIVE_ORDER);
        return new Listing(new Snapshot(entries, skipped, fingerprintOf(entries)), files,
            contents.directories, true);
    }

    /** 打开目录流的口子：生产用 {@link Files#newDirectoryStream(Path)}，单测替换成会在迭代中途失败的流。 */
    interface DirOpener {
        DirectoryStream<Path> open(Path dir) throws IOException;
    }

    private static final DirOpener REAL_OPENER = new DirOpener() {
        @Override
        public DirectoryStream<Path> open(Path dir) throws IOException {
            return Files.newDirectoryStream(dir);
        }
    };

    /**
     * 列出目录里的普通文件属性（按名字排序）。**不 stat 子目录、也不递归**。
     *
     * @return {@code null} = 目录不存在 / 不是目录 / 列举失败（调用方要分开"空目录"与"读不出"）
     */
    public static List<FileInfo> listFiles(File dir) {
        return listFiles(dir, REAL_OPENER);
    }

    static List<FileInfo> listFiles(File dir, DirOpener opener) {
        DirContents contents = listContents(dir, opener);
        return contents == null ? null : contents.files;
    }

    /** 一次列举的结果：普通文件属性 + 子目录名字。 */
    private static final class DirContents {
        final List<FileInfo> files;
        final List<String> directories;

        DirContents(List<FileInfo> files, List<String> directories) {
            this.files = files;
            this.directories = directories;
        }
    }

    private static DirContents listContents(File dir, DirOpener opener) {
        if (dir == null || !dir.isDirectory()) {
            return null;
        }
        List<FileInfo> files = new ArrayList<FileInfo>();
        List<String> directories = new ArrayList<String>();
        DirectoryStream<Path> stream = null;
        try {
            stream = opener.open(dir.toPath());
            for (Path path : stream) {
                try {
                    // 一次拿全 isRegularFile/isDirectory/size/mtime；只跟着符号链接走（与 File.isFile 同口径）
                    BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
                    Path fileName = path.getFileName();
                    String name = fileName == null ? path.toString() : fileName.toString();
                    if (attrs.isRegularFile()) {
                        Object fileKey = attrs.fileKey();
                        files.add(new FileInfo(name, attrs.size(),
                            attrs.lastModifiedTime().toMillis(),
                            fileKey == null ? null : fileKey.toString()));
                    } else if (attrs.isDirectory()) {
                        directories.add(name);
                    }
                } catch (IOException ignored) {
                    // 列举与读属性之间被删 / 被改名：这一条跳过，下一轮再看
                }
            }
        } catch (IOException e) {
            return null;
        } catch (DirectoryIteratorException e) {
            // NIO 的目录流迭代中途失败（目录被删 / 句柄失效）抛的是非受检包装异常：
            // 与"目录打不开"同口径，交回 null 让调用方走 readable=false 的保守分支
            return null;
        } finally {
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException ignored) {
                    // 只读句柄关闭失败没有补救动作
                }
            }
        }
        Collections.sort(files, BY_FILE_NAME);
        Collections.sort(directories, String.CASE_INSENSITIVE_ORDER);
        return new DirContents(files, directories);
    }

    /** 给"为什么这个文件没被收"一句人话。只用于日志，不参与任何判断。 */
    private static String rejectReason(String name) {
        if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".ogg")) {
            return "不是 .ogg";
        }
        if (TrackNames.isReservedDeviceName(name)) {
            return "Windows 保留设备名";
        }
        return "名字不合法";
    }

    /** 空目录也有指纹（FNV 初值），且与"从来没有扫描过"由调用方的 `scanned` 标记区分。 */
    private static long fingerprintOf(List<Entry> entries) {
        long hash = FNV_OFFSET;
        for (Entry entry : entries) {
            hash = mixString(hash, entry.name);
            hash = mixLong(hash, entry.sizeBytes);
            hash = mixLong(hash, entry.mtimeMs);
        }
        return hash;
    }

    private static long mixString(long hash, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        hash = mixLong(hash, bytes.length);
        for (byte b : bytes) {
            hash ^= (b & 0xFF);
            hash *= FNV_PRIME;
        }
        return hash;
    }

    private static long mixLong(long hash, long value) {
        for (int shift = 0; shift < 64; shift += 8) {
            hash ^= ((value >>> shift) & 0xFFL);
            hash *= FNV_PRIME;
        }
        return hash;
    }
}
