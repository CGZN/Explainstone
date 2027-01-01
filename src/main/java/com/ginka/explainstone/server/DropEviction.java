package com.ginka.explainstone.server;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.ginka.explainstone.logic.DropCapacity;
import com.ginka.explainstone.logic.DropFormats;
import com.ginka.explainstone.media.CatalogScan;
import com.ginka.explainstone.util.Log;

/**
 * 投放口与拒收区的**淘汰 / 拒收**（PLAN §4.13 U67：从 {@link DropStore} 拆出的职责之一）。
 *
 * <p>边界与口径见 {@link DropStore} 类注释；这里只搬移实现，不复制状态（用量缓存、WARN 去重
 * 状态与测试钩子仍住在 {@link DropStore}）。所有方法入口由 {@link DropStore} 一行转发。
 */
final class DropEviction {

    private DropEviction() {
    }

    /**
     * 按自己的节拍检查拒收区上限（{@link DropStore#REJECT_AUDIT_EVERY_SCANS}）。由扫描节拍调用。
     *
     * <p>不直接每个扫描节拍查：那个目录里可能躺着几百份文件，`listFiles()` 不是免费的，而它**99% 的时间
     * 都不变**。真的变了（又拒收了一份）时，{@link #rejectInvalid} 那边会当场收口。
     */
    static void maybeEnforceRejectLimit() {
        int count;
        // 计数只占极短类锁，真正的目录枚举与删文件在锁外（G9-S12）
        synchronized (DropStore.class) {
            count = ++DropStore.rejectAuditCount;
        }
        if (count % DropStore.REJECT_AUDIT_EVERY_SCANS != 0) {
            return;
        }
        enforceRejectLimit();
    }

    /**
     * 拒收区超上限时把**最久以前被拒的**挤掉。
     *
     * <p>与投放口淘汰用同一套 `plan`，但"老"的定义不同：拒收区的 `mtime` 被
     * {@link #rejectInvalid} 盖成了"被拒收的时刻"，所以按它排序 = 按拒收先后。
     * 留下的永远是最近拒的那几份——人回头要找的多半是刚拷错的那一版。
     *
     * <p>**只按"普通文件"筛选，不按扩展名**：格式不对的 mp3 / flac 也在这里，
     * 若还只认 `.ogg`，它们既不计入上限也不会被淘汰，`rejected/` 就会无限长。
     * 代价是管理员自己塞进这个目录的文件同样计入上限、同样会被从旧的删起——这个目录本身
     * 就是"隔离区"，不是给人存东西的。
     *
     * @return 删掉的文件数与释放的字节
     */
    static DropStore.Eviction enforceRejectLimit() {
        long limit = ServerSettings.rejectBytes();
        File[] files = DropStore.rejectDir().listFiles();
        if (files == null) {
            return DropStore.Eviction.NONE;
        }
        List<DropCapacity.Item> items = new ArrayList<DropCapacity.Item>();
        Map<String, File> byName = new HashMap<String, File>();
        long total = 0L;
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            long size = file.length();
            items.add(new DropCapacity.Item(file.getName(), size, file.lastModified()));
            byName.put(file.getName(), file);
            total += size;
        }
        List<String> doomed = DropCapacity.planReject(items, limit);
        if (doomed.isEmpty()) {
            if (total > limit) {
                Log.warn("reject over limit but nothing evictable files=" + items.size()
                    + " limit=" + limit);
            }
            return DropStore.Eviction.NONE;
        }
        int removed = 0;
        long freed = 0L;
        for (String name : doomed) {
            File file = byName.get(name);
            if (file == null) {
                continue;
            }
            long size = file.length();
            if (file.delete()) {
                removed++;
                freed += size;
                Log.warn("reject evict name=" + name + " bytes=" + size
                    + " limit=" + limit + " (oldest rejection first)");
            } else {
                // 删不掉（权限 / 被杀毒软件占着）：不假装成功，下一轮再试
                Log.warn("reject evict failed name=" + name + " bytes=" + size);
            }
        }
        if (removed > 0) {
            DropUsage.invalidateUsageCache();
        }
        return new DropStore.Eviction(removed, freed);
    }

    /**
     * 把**不合格**的文件挪进 `rejected/`：格式不在名单里的与超过单文件上限的（U4）。
     *
     * <p>**为什么不直接删**：这些文件不是"老"，是"不合格"——管理员可能只是拷错了码率或格式，
     * 挪走之后还能自己看一眼；直接删掉就没人知道刚才那份哪去了。挪走同样能腾出容量。
     *
     * <p>两类判据一次遍历：格式先判（不看体积），再看是不是超过单文件上限。**正在拷贝的不动**
     * （{@link DropStore#SETTLE_MS}）：否则会把半截文件挪走，留下一个写不进去的句柄。
     *
     * <p>`*.ogg.copy` 一律跳过：那是实体复制/上传的中间文件，不是投放内容；它通常只存在几十毫秒，
     * 按"格式"判会把它当成一个没有扩展名的怪文件挪走。
     *
     * @param singleFileLimit 本服单文件上限（{@link DropCapacity#singleFileLimit}）
     * @param formats         投放口认的格式（{@link ServerSettings#formats}，已归一化）
     * @return 挪走的文件数（0 = 没有不合格的）
     */
    static int rejectInvalid(long singleFileLimit, List<String> formats) {
        return rejectInvalid(CatalogScan.listFiles(CatalogStore.musicDir()), singleFileLimit, formats);
    }

    /**
     * 同 {@link #rejectInvalid(long, List)}，但直接吃调用方已经列好的目录属性。
     *
     * <p>周期扫描在后台线程一次列目录、每文件读一次属性，随后把同一份属性交给扫描与投放口治理；
     * 这里不再自己 `listFiles()` + 逐文件 stat。属性可能比真正挪移早几十毫秒：只对判成不合格的
     * 候选再确认一次 `isFile()`，正在写的文件仍按属性里的 mtime 判 settle。
     */
    static int rejectInvalid(List<CatalogScan.FileInfo> files, long singleFileLimit,
                             List<String> formats) {
        if (files == null) {
            return 0;
        }
        long now = System.currentTimeMillis();
        int moved = 0;
        for (CatalogScan.FileInfo info : files) {
            String name = info.name;
            if (name.toLowerCase(Locale.ROOT).endsWith(StoreFiles.COPY_SUFFIX)) {
                continue;
            }
            String reason;
            long size = info.sizeBytes;
            if (!DropFormats.accepts(name, formats)) {
                reason = "format";
            } else if (size > singleFileLimit) {
                reason = "oversize";
            } else {
                continue;
            }
            if (info.mtimeMs > 0L && now - info.mtimeMs < DropStore.SETTLE_MS) {
                // 正在拷：这一轮不动它，拷完再看（否则会把半截文件挪走，留下一个写不进去的句柄）
                continue;
            }
            File file = new File(CatalogStore.musicDir(), name);
            if (!matchesListed(info, file)) {
                // 列举之后已经被删 / 改名 / 替换成另一份文件：不能用旧属性判当前这份，跳过等下一轮
                continue;
            }
            // 字段名 ASCII、内容可读：这一行是管理员唯一能对上"我刚拷的那首去哪了"的线索
            File target = moveIntoReject(file, name, now, reason);
            if (target == null) {
                // 挪不走（被占用 / 目录建不出来）就留在原地：下次扫描再试，挪移函数里已经记了日志
                continue;
            }
            moved++;
            Log.warn("drop reject name=" + name + " bytes=" + size + " why=" + reason
                + (reason.equals("oversize") ? " limit=" + singleFileLimit : "")
                + " moved-to=" + target.getAbsolutePath());
        }
        // 挪完当场收口：不这么做的话，一堆 40MiB 的失败品要等到 5 分钟后的节拍才被压回去
        if (moved > 0) {
            DropUsage.invalidateUsageCache();
            enforceRejectLimit();
        }
        return moved;
    }

    /**
     * 超总量时把最老的挤掉（U3）。
     *
     * <p>顺序由 {@link DropCapacity#plan} 决定（加入时间，最老先走）。**只统计并只删 `.ogg`**：
     * `.ogg.copy` 是正在写的半成品，删它等于把一次复制搞坏，而它通常只存在几十毫秒，
     * 因此不进入本方法的候选表；{@link DropStore#usage()} 的总量统计仍包含它（供管理员看盘）。
     * 只有当 `.ogg` 候选本身超限却挤不掉时才会打"没有可淘汰的"WARN；仅 `.ogg.copy` 把总占用
     * 撑过上限时不会出现该日志（行为正确：不打断进行中的复制）。
     *
     * @return 删掉的文件数与释放的字节
     */
    static DropStore.Eviction enforceLimit() {
        return enforceLimit(CatalogScan.listFiles(CatalogStore.musicDir()), ServerSettings.bytes());
    }

    /**
     * 同 {@link #enforceLimit()}，但用调用方已经列好的目录属性——不重新枚举、不逐文件 stat。
     *
     * <p>调用方**不需要**持有 {@code CatalogStore} 类锁：登记时间由 `addedAtOfName` 自己在
     * 类锁内读取索引（与索引查询同一口径），本方法的过滤与删文件都在锁外完成（决策 DN）；
     * 两个调用点（{@code CatalogScanner.runDropGovernance} / {@code scanOnce}）也确实不持锁。
     * 删除只在真的超限时发生。
     */
    static DropStore.Eviction enforceLimit(List<CatalogScan.FileInfo> files, long limit) {
        if (files == null) {
            return DropStore.Eviction.NONE;
        }
        long now = System.currentTimeMillis();
        List<DropCapacity.Item> items = new ArrayList<DropCapacity.Item>();
        Map<String, CatalogScan.FileInfo> byName = new HashMap<String, CatalogScan.FileInfo>();
        for (CatalogScan.FileInfo info : files) {
            if (!DropStore.isOgg(info.name)) {
                continue;
            }
            if (info.mtimeMs > 0L && now - info.mtimeMs < DropStore.SETTLE_MS) {
                // 同上：正在拷贝的文件大小还在变，此刻淘汰它等于把一次拷贝搞坏
                continue;
            }
            long addedAt = CatalogStore.addedAtOfName(info.name);
            // -1 = 还没登记（刚拷进来、哈希还没轮到）：当它是最新的，不然"刚放进来就被挤掉"
            items.add(new DropCapacity.Item(info.name, info.sizeBytes,
                addedAt < 0L ? Long.MAX_VALUE : addedAt));
            byName.put(info.name, info);
        }
        List<String> doomed = DropCapacity.plan(items, limit);
        if (doomed.isEmpty()) {
            if (DropCapacity.overLimit(items, limit)) {
                // 状态不变时按 60 秒限频，别按扫描间隔刷 latest.log（与 warnStrayFiles 同思路）
                warnNoEvictable(items.size(), limit, now);
            }
            return DropStore.Eviction.NONE;
        }
        int removed = 0;
        long freed = 0L;
        for (String name : doomed) {
            CatalogScan.FileInfo info = byName.get(name);
            if (info == null) {
                continue;
            }
            File file = new File(CatalogStore.musicDir(), name);
            if (!matchesListed(info, file)) {
                // 列举之后文件被替换 / 修改 / 删除：旧快照的 size 与 mtime 已不代表当前这一份，不能删
                continue;
            }
            long size = info.sizeBytes;
            if (file.delete()) {
                removed++;
                freed += size;
                Log.warn("drop evict name=" + name + " bytes=" + size
                    + " limit=" + limit + " (oldest first; store/ untouched)");
            } else {
                // 删不掉（被播放器占着 / 权限）：不假装成功，下一轮还会再试
                Log.warn("drop evict failed name=" + name + " bytes=" + size);
            }
        }
        if (removed > 0) {
            DropUsage.invalidateUsageCache();
        }
        return new DropStore.Eviction(removed, freed);
    }

    /**
     * "投放口超限但一个都淘汰不了"那行 WARN 的去重与输出（G9-S12）。
     *
     * <p>{@link #enforceLimit(List, long)} 已不持 DropStore 类锁（删文件的 IO 移到锁外），
     * 去重状态单独用极短类锁保护，免得两个线程同时改 `lastNoEvictableKey`。
     */
    private static void warnNoEvictable(int files, long limit, long now) {
        synchronized (DropStore.class) {
            String key = files + ":" + limit;
            if (key.equals(DropStore.lastNoEvictableKey)
                && now - DropStore.lastNoEvictableAtMs < DropStore.NO_EVICTABLE_WARN_MS) {
                return;
            }
            DropStore.lastNoEvictableKey = key;
            DropStore.lastNoEvictableAtMs = now;
            Log.warn("drop over limit but nothing evictable files=" + files + " limit=" + limit);
        }
    }

    /**
     * 当前磁盘上的文件还是列举时那一份吗（G9-S6）：重读属性比对大小 / mtime / fileKey。
     * 任一项对不上就返回 false，调用方跳过动作等下一轮扫描。
     */
    private static boolean matchesListed(CatalogScan.FileInfo info, File file) {
        if (info == null || file == null) {
            return false;
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
            if (!attrs.isRegularFile()) {
                return false;
            }
            if (attrs.size() != info.sizeBytes) {
                return false;
            }
            if (attrs.lastModifiedTime().toMillis() != info.mtimeMs) {
                return false;
            }
            if (info.fileKey != null) {
                Object key = attrs.fileKey();
                if (key == null || !info.fileKey.equals(key.toString())) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 在 `rejected/` 里给这个名字找个落脚处；重名时加时间戳后缀，"被拒收的时刻"由调用方给。
     *
     * <p>判重不只看裸名，也看同毫秒加戳的名字：同一个毫秒里连续拒收两份同名失败品，
     * 旧实现两次算出同一个 `base-时刻.ext`，后挪的那份会把前一份覆盖掉（G9-I6）。
     * 冲突时依次追加 `-1`、`-2`……直到找到空位。
     */
    static File rejectTarget(String name, long nowMs) {
        File dir = DropStore.rejectDir();
        File target = new File(dir, name);
        if (!target.exists()) {
            return target;
        }
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        String stamped = base + "-" + nowMs;
        File candidate = new File(dir, stamped + ext);
        if (!candidate.exists()) {
            return candidate;
        }
        for (int i = 1; ; i++) {
            candidate = new File(dir, stamped + "-" + i + ext);
            if (!candidate.exists()) {
                return candidate;
            }
        }
    }

    /**
     * 把文件挪进 `rejected/`，重名不覆盖（G9-I6）。
     *
     * <p>旧做法是 `REPLACE_EXISTING` 直接覆盖同名文件：同一毫秒里连续拒收两份同名失败品，
     * 或者拒收期间有另一个线程也挪同名文件，前一份就无声无息消失了。现在按
     * {@link #rejectTarget(String, long)} 挑不冲突的名字，移动本身不带覆盖选项；若两个线程同时
     * 挑中同一个名字，后到的会捕到 {@link FileAlreadyExistsException}，循环里换下一个序号重试。
     *
     * @param source        要挪走的文件
     * @param name          原文件名（日志与目标名用）
     * @param rejectedAtMs  盖到目标上的"被拒收时刻"
     * @param reason        日志里的稳定词（ASCII）
     * @return 挪好之后的落脚处；失败（目录建不出来 / 文件被占用）返回 {@code null}，源文件留在原地
     */
    private static File moveIntoReject(File source, String name, long rejectedAtMs, String reason) {
        File parent = DropStore.rejectDir();
        if (!parent.isDirectory() && !parent.mkdirs()) {
            Log.warn("drop reject dir create failed: " + parent);
            return null;
        }
        try {
            while (true) {
                File target = rejectTarget(name, rejectedAtMs);
                try {
                    // 不带 REPLACE_EXISTING：目标已存在时抛 FileAlreadyExistsException，换名重试
                    Files.move(source.toPath(), target.toPath());
                    // 把 mtime 盖成"被拒收的时刻"：拒收区的淘汰按它从旧到新（见 planReject）。
                    // 原件自带的 mtime 是"这首歌多老"，对"哪份失败品该先删"没有意义
                    target.setLastModified(rejectedAtMs);
                    return target;
                } catch (FileAlreadyExistsException e) {
                    // 同毫秒撞名（另一个线程刚抢走这个名字）：循环里换下一个后缀重试
                    continue;
                }
            }
        } catch (IOException e) {
            // 挪不走（被占用 / 权限）就留在原地：下次扫描再试，但一定要说出来
            Log.error("drop reject move failed name=" + name + " why=" + reason, e);
            return null;
        }
    }

    /**
     * 把一个"不该留在原处"的文件挪进 `rejected/`。
     *
     * <p>给 {@link CatalogStore#sweepOrphans(String)} 复用：建目录、重名改名、把 mtime 盖成
     * "被拒收的时刻"（拒收区的淘汰按它从旧到新，见 {@link DropCapacity#planReject}）这三件事
     * 只写一遍，免得两个入口给出两种"拒收长什么样"。
     *
     * <p>**同盘内是 rename**：`store/` 与 `rejected/` 都挂在同一个 config 目录下，所以这一步几乎
     * 不花时间，也不复制字节（不会因为盘满而只挪过去半份）。
     *
     * @param source 要挪走的文件（必须存在且是普通文件）
     * @param reason 日志里的稳定词（ASCII，例如 `store-orphan`）
     * @return 真的挪过去了没有；失败时文件**留在原地**，下一次清扫再试
     */
    static boolean moveToReject(File source, String reason) {
        if (source == null || !source.isFile()) {
            return false;
        }
        String name = source.getName();
        long bytes = source.length();
        // 与原件的 mtime 无关：拒收区的淘汰问的是"哪份失败品最老"，不是"这首歌多老"
        File target = moveIntoReject(source, name, System.currentTimeMillis(), reason);
        if (target == null) {
            // 挪不走（被占用 / 权限）就留在原地：不能"假装搬走了"，否则下一次清扫又从头判一遍
            return false;
        }
        DropUsage.invalidateUsageCache();
        Log.warn("store reject name=" + name + " bytes=" + bytes + " why=" + reason
            + " moved-to=" + target.getAbsolutePath());
        return true;
    }
}
