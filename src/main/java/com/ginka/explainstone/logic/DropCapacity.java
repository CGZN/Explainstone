package com.ginka.explainstone.logic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 投放口（{@code music/}）的容量规则：**谁该被挤掉**。
 *
 * <p>纯逻辑，不碰磁盘、不引用 Minecraft——判据可以拿临时数据断言，不用起服务端。
 * 真正的删文件在 {@code server.DropStore}，配置读写在 {@code server.ServerSettings}。
 *
 * <p><b>为什么"最老"不能看文件 mtime</b>（PLAN §4.13 U3 限制③）：资源管理器拷文件会保留源文件的
 * 修改时间，一首 2019 年的歌今天拷进来，mtime 还是 2019——按 mtime 排序会先挤掉"刚放进来但文件很老"
 * 的那首。所以只看 {@code index.ndjson} 的 {@code addedAt}（= 这份内容第一次进列表的时刻）。
 *
 * <p>{@code addedAt == 0} 的是升级前就存在的条目（那时没有这个字段）：它们确实比任何带时间的老，
 * 按"最老"排在最前面即可，**不要**回填成当前时间——回填等于把它们永久保护起来。
 *
 * <p><b>淘汰只影响投放口原件，绝不碰 {@code store/}</b>：列表的真身是 {@code index.ndjson} +
 * {@code store/<id>.ogg}，删原件只释放入口副本，不会下架任何一首歌（决策 AF / AI）。
 */
public final class DropCapacity {

    /** 默认总上限：1 GiB。够放下 32 首满额单曲，又不会让"先拷 20 GB 再说"占满盘。 */
    public static final long DEFAULT_BYTES = 1024L * 1024L * 1024L;

    /**
     * 下限：1 MiB。
     *
     * <p>**故意允许它小于单文件上限（32 MiB）**：这正是 U4 存在的场景——服主可以为了省盘把投放口
     * 配成 8 MiB，代价是"任何超过 8 MiB 的歌都放不进"，于是扫描与上传都要按这个小值拒收并说清原因。
     * 再往下（0 字节）就没有任何意义了，配置成 0 一律按"没设"，回默认值。
     */
    public static final long MIN_BYTES = 1024L * 1024L;

    /**
     * 拒收区（{@code rejected/}）的默认总上限：512 MiB。
     *
     * <p>为什么单独一个上限：拒收区收两类失败品（格式不对 + 超过单文件上限，见 {@code DropStore}），它**不影响播放**，
     * 但会一直涨——管理员每次拷错一版都往这里扔一份，一年下来就是几十 GB 的"我不知道该不该删"。
     * 512 MiB 足够放十来个失败品让人回头看，又不会把盘占满。
     */
    public static final long DEFAULT_REJECT_BYTES = 512L * 1024L * 1024L;

    /**
     * 拒收区的下限：16 MiB。
     *
     * <p>比投放口的下限（1 MiB）高一个量级：这里要能容纳多份失败品（格式不对的小文件与超过单文件
     * 上限的大家伙都算），与投放口的量级相匹配；上限比 16 MiB 还小的话，几份失败品进去就会被彼此
     * 挤掉——等于配了个"什么都留不下"，那还不如直接关掉拒收。再小（0 / 负数）一律按"没设"回默认值。
     */
    public static final long MIN_REJECT_BYTES = 16L * 1024L * 1024L;

    /** 一个候选文件：名字、体积、加入时间（毫秒，0 = 升级前的老条目）。 */
    public static final class Item {
        public final String name;
        public final long sizeBytes;
        public final long addedAtMs;

        public Item(String name, long sizeBytes, long addedAtMs) {
            this.name = name == null ? "" : name;
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.addedAtMs = Math.max(0L, addedAtMs);
        }
    }

    /** 最老优先；同一时刻按名字（不分大小写）定序，保证同一份输入永远算出同一个结果。 */
    private static final Comparator<Item> OLDEST_FIRST = new Comparator<Item>() {
        @Override
        public int compare(Item left, Item right) {
            if (left.addedAtMs != right.addedAtMs) {
                return left.addedAtMs < right.addedAtMs ? -1 : 1;
            }
            int insensitive = String.CASE_INSENSITIVE_ORDER.compare(left.name, right.name);
            return insensitive != 0 ? insensitive : left.name.compareTo(right.name);
        }
    };

    private DropCapacity() {
    }

    /** 把配置里的值收进合法区间；小于下限就抬到下限（调用方负责就"被抬过"记一行）。 */
    public static long sanitizeLimit(long bytes) {
        if (bytes <= 0L) {
            return DEFAULT_BYTES;
        }
        return bytes < MIN_BYTES ? MIN_BYTES : bytes;
    }

    /**
     * 拒收区上限的同一个收口：**下限与默认值都与投放口不同**（{@link #MIN_REJECT_BYTES} /
     * {@link #DEFAULT_REJECT_BYTES}），所以不能共用 {@link #sanitizeLimit}。真实差异只有两处：
     * 0 < v < 1 MiB 时本方法抬到 16 MiB 而 {@link #sanitizeLimit} 抬到 1 MiB；
     * v <= 0 时本方法回默认 512 MiB 而 {@link #sanitizeLimit} 回 1 GiB；
     * 其余正值两边都原样返回（8 MiB、512 MiB 都不会被改写）。
     */
    public static long sanitizeRejectLimit(long bytes) {
        if (bytes <= 0L) {
            return DEFAULT_REJECT_BYTES;
        }
        return bytes < MIN_REJECT_BYTES ? MIN_REJECT_BYTES : bytes;
    }

    /**
     * **本服单文件上限** = min(32 MiB, 总上限)。
     *
     * <p>两个上限是同一件事的两面：总上限设得比 32 MiB 还小的时候，一个"协议上合法"的文件
     * 也放不进来——这时候扫描与上传都该按这个小值拒收，而不是先收下来再被总量淘汰。
     */
    public static long singleFileLimit(long limitBytes) {
        long limit = sanitizeLimit(limitBytes);
        return Math.min(TransferLimits.MAX_TRACK_BYTES, limit);
    }

    /**
     * 算出要挤掉哪些文件，让**剩下**的总量不超过上限。
     *
     * @return 要删的文件名，按淘汰顺序（最老在前）；没超限时返回空表
     */
    public static List<String> plan(List<Item> files, long limitBytes) {
        return planRaw(files, sanitizeLimit(limitBytes));
    }

    /**
     * 拒收区（{@code rejected/}）的淘汰计划：上限按 {@link #sanitizeRejectLimit} 收口。
     *
     * <p>排序沿用同一套"最老先走"，这里的"老"是**被拒收的时刻**：{@code DropStore} 把文件挪进去时
     * 会把 mtime 盖成那一刻（原件自带的 mtime 对一份失败品没有意义）。留最近被拒的才有用——
     * 人回头要找的多半是刚才拷错的那一版。
     */
    public static List<String> planReject(List<Item> files, long limitBytes) {
        return planRaw(files, sanitizeRejectLimit(limitBytes));
    }

    private static List<String> planRaw(List<Item> files, long limit) {
        List<Item> ordered = new ArrayList<Item>(files == null ? 0 : files.size());
        long total = 0L;
        if (files != null) {
            for (Item file : files) {
                if (file == null || file.name.isEmpty()) {
                    continue;
                }
                ordered.add(file);
                total += file.sizeBytes;
            }
        }
        if (total <= limit) {
            return Collections.emptyList();
        }
        Collections.sort(ordered, OLDEST_FIRST);
        List<String> evicted = new ArrayList<String>();
        for (Item file : ordered) {
            if (total <= limit) {
                break;
            }
            evicted.add(file.name);
            total -= file.sizeBytes;
        }
        return evicted;
    }

    /**
     * 当前总量是否超限（给日志/回话用，不参与淘汰判定）。
     *
     * <p>超了但 {@link #plan} 返回空表只有一种可能：所有文件都是 0 字节——那种文件本来也不该在列表里。
     */
    public static boolean overLimit(List<Item> files, long limitBytes) {
        long total = 0L;
        if (files != null) {
            for (Item file : files) {
                if (file != null) {
                    total += file.sizeBytes;
                }
            }
        }
        return total > sanitizeLimit(limitBytes);
    }
}
