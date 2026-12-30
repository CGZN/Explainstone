package com.ginka.explainstone.server;

import java.io.File;

/**
 * 投放口与拒收区的占用统计（PLAN §4.13 U67：从 {@link DropStore} 拆出的职责之一）。
 *
 * <p>目录指纹、列目录与逐文件 stat 都是磁盘 IO，按决策 DN 不放在类锁里：类锁只包住
 * 缓存字段的读写（命中判断与写回各一小段），缓存字段本身仍住在 {@link DropStore}。
 */
final class DropUsage {

    private DropUsage() {
    }

    /**
     * 现算占用；目录不存在或不可读时返回 0/0（不抛异常）。
     *
     * <p>目录指纹、列目录与逐文件 stat 都是磁盘 IO，按决策 DN 不放在类锁里：类锁只包住
     * 缓存字段的读写（命中判断与写回各一小段）。
     */
    static DropStore.Usage usage() {
        File dir = CatalogStore.musicDir();
        String key = dirKey(dir);
        long now = System.currentTimeMillis();
        synchronized (DropStore.class) {
            if (key.equals(DropStore.usageCacheKey) && DropStore.usageCache != null
                && now - DropStore.usageCacheAtMs < DropStore.USAGE_CACHE_TTL_MS) {
                return DropStore.usageCache;
            }
        }
        long limit = ServerSettings.bytes();
        File[] files = dir.listFiles();
        int count = 0;
        long bytes = 0L;
        if (files != null) {
            for (File file : files) {
                if (file.isFile() && DropStore.isManaged(file.getName())) {
                    count++;
                    bytes += file.length();
                }
            }
        }
        DropStore.Usage usage = new DropStore.Usage(count, bytes, limit);
        synchronized (DropStore.class) {
            DropStore.usageCacheKey = key;
            DropStore.usageCacheAtMs = now;
            DropStore.usageCache = usage;
        }
        return usage;
    }

    /**
     * 拒收区占用（现算口径；同一份目录指纹内走缓存）。**所有普通文件都算**：这里不只收 `.ogg`，
     * 「格式不对」的 mp3 / flac / wav 也会被挪进来，只统计 `.ogg` 会让上限形同虚设。
     *
     * <p>目录不存在时返回 0/0（跟 {@link #usage()} 一样不抛异常）。
     */
    static DropStore.Usage rejectUsage() {
        File dir = DropStore.rejectDir();
        String key = dirKey(dir);
        long now = System.currentTimeMillis();
        synchronized (DropStore.class) {
            if (key.equals(DropStore.rejectUsageCacheKey) && DropStore.rejectUsageCache != null
                && now - DropStore.rejectUsageCacheAtMs < DropStore.USAGE_CACHE_TTL_MS) {
                return DropStore.rejectUsageCache;
            }
        }
        long limit = ServerSettings.rejectBytes();
        File[] files = dir.listFiles();
        int count = 0;
        long bytes = 0L;
        if (files != null) {
            for (File file : files) {
                if (file.isFile()) {
                    count++;
                    bytes += file.length();
                }
            }
        }
        DropStore.Usage usage = new DropStore.Usage(count, bytes, limit);
        synchronized (DropStore.class) {
            DropStore.rejectUsageCacheKey = key;
            DropStore.rejectUsageCacheAtMs = now;
            DropStore.rejectUsageCache = usage;
        }
        return usage;
    }

    /**
     * 目录指纹：路径 + 这一层目录的 mtime（增删改名会改它；文件大小变化不保证改）。
     *
     * <p>`/es server usage` 会被反复敲；每次都整目录 listFiles + 逐文件 stat 在几百首时是
     * 一场主线程 IO 风暴。按目录 mtime 缓存，管理员真正增删文件后目录指纹会变，下一次查询自然重算；
     * 我们自己挪文件 / 删文件的路径另调 {@link #invalidateUsageCache()} 立刻作废。
     */
    static String dirKey(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return "missing:" + (dir == null ? "" : dir.getAbsolutePath());
        }
        return dir.getAbsolutePath() + "|" + dir.lastModified();
    }

    /** 两处占用的缓存一起作废（本类动了目录内容之后调）。 */
    static void invalidateUsageCache() {
        synchronized (DropStore.class) {
            DropStore.usageCacheKey = null;
            DropStore.usageCache = null;
            DropStore.usageCacheAtMs = 0L;
            DropStore.rejectUsageCacheKey = null;
            DropStore.rejectUsageCache = null;
            DropStore.rejectUsageCacheAtMs = 0L;
        }
    }
}
