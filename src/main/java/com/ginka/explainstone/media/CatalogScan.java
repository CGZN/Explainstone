package com.ginka.explainstone.media;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import com.ginka.explainstone.logic.TrackNames;

/**
 * 扫一次音频文件目录，产出一份**不可变快照**（条目 + 指纹）。纯 `java.io`，不引用 Minecraft。
 *
 * <p><b>为什么单独成类</b>：热更新的出口是"补歌免重启"，而这条链里唯一能脱离游戏断言的就是这一步——
 * "往目录里加一首，指纹必须变；覆盖同名文件，指纹也必须变"。抽出来之后 {@code CatalogScanTest}
 * 可以用临时目录把四种变化（增/删/改名/同名覆盖）全测一遍，不用起客户端。
 *
 * <p><b>指纹算法见决策 AD</b>：对**按名字排序**的每条（名字 + 大小 + mtime 毫秒）做 64 位 FNV-1a。
 * 排序是必需的——{@code listFiles()} 的顺序在 Windows 与 Linux 上不一致，不排序会让同一份目录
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
        List<Entry> entries = new ArrayList<Entry>();
        List<String> skipped = new ArrayList<String>();
        File[] files = dir != null && dir.isDirectory() ? dir.listFiles() : null;
        if (files != null) {
            for (File file : files) {
                if (file == null || !file.isFile()) {
                    continue;
                }
                String raw = file.getName();
                String safe = TrackNames.sanitize(raw);
                // 与 AudioStore.resolve 同一条判据：clean 过之后必须与原名完全一致，
                // 否则 ../ 这类名字会被"清洗成"另一个合法名字，等于绕过路径检查
                if (safe == null || !safe.equals(raw)) {
                    skipped.add(raw + "（" + rejectReason(raw) + "）");
                    continue;
                }
                long size = file.length();
                if (size <= 0L) {
                    skipped.add(raw + "（空文件）");
                    continue;
                }
                if (size > maxBytes) {
                    skipped.add(raw + "（超过单文件上限）");
                    continue;
                }
                entries.add(new Entry(safe, size, file.lastModified(), 0L));
            }
        }
        Collections.sort(entries, BY_NAME);
        Collections.sort(skipped, String.CASE_INSENSITIVE_ORDER);
        return new Snapshot(entries, skipped, fingerprintOf(entries));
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
