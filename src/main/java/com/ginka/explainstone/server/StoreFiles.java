package com.ginka.explainstone.server;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.AdoptRules;
import com.ginka.explainstone.logic.EntityAudit;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;

/**
 * `store/` 这一层的**唯一入口**：路径、复制、规范化改名、孤儿清扫。
 *
 * <p>为什么从 {@code CatalogStore} 里拆出来：那个类原本同时管"索引是什么"（目录、账本、版本）和
 * "字节放在哪"（`store/` 的落点、复制、清理）。两件事的失败方式完全不同——索引错了是"列表不对"，
 * 文件错了是"列表对着、点开没声音"——混在一个类里，读代码的人分不清一段逻辑在防哪一种。
 *
 * <p>**边界**：这里只认文件与 id，不认识目录条目、不碰三本账、不推进版本。唯一需要目录信息的
 * 是孤儿清扫（"这条内容还有人要么"），而那个判断由调用方以 {@link Reference} 传进来。
 *
 * <p><b>不要绕过这里直接拼 `store/` 路径</b>：落点写错一次，症状是"上传成功但列表里那首无声"。
 */
public final class StoreFiles {

    /** 判"这条内容还有人要么"：由 {@code CatalogStore} 提供（索引不可信时它一律回答"有"）。 */
    public interface Reference {
        boolean contains(TrackId id);
    }

    /**
     * 清扫取消检查（G9-S3）：{@code CatalogStore} 的异步清扫传入"代次是否仍当前"，
     * 换世界 / 关停后旧任务在列目录前与每次移动前中止，不再把新世界实体判成孤儿。
     */
    public interface Cancel {
        boolean cancelled();
    }

    /**
     * 校验已有实体内容时算摘要的口子（生产为 {@link Hasher#sha1Of(File)}）；单测注入读失败用。
     */
    interface EntityDigest {
        TrackId of(File file) throws IOException;
    }

    private static final EntityDigest HASHER = new EntityDigest() {
        @Override
        public TrackId of(File file) throws IOException {
            return Hasher.sha1Of(file);
        }
    };

    private static volatile EntityDigest entityDigest = HASHER;

    static void setEntityDigestForTest(EntityDigest digest) {
        entityDigest = digest == null ? HASHER : digest;
    }

    /** 单测检查点：列目录前与每次移动前各调一次（生产为 null）。 */
    private static volatile Runnable sweepProbe;

    static void setSweepProbeForTest(Runnable probe) {
        sweepProbe = probe;
    }

    private static void runSweepProbe() {
        Runnable probe = sweepProbe;
        if (probe != null) {
            probe.run();
        }
    }

    private static boolean sweepCancelled(Cancel cancel) {
        return cancel != null && cancel.cancelled();
    }

    /** 一次孤儿清扫的三个数。 */
    public static final class Sweep {
        /** 挪进 `rejected/` 的文件数。 */
        public final int moved;
        /** 留在 `store/` 里的文件数（被引用、正在写、或索引不可信时的全部实体）。 */
        public final int kept;
        /** 想挪但挪不走的（被占用 / 权限）；下一轮还会再试。 */
        public final int failed;

        Sweep(int moved, int kept, int failed) {
            this.moved = moved;
            this.kept = kept;
            this.failed = failed;
        }
    }

    /**
     * 拷贝实体的中间文件后缀 `.ogg.copy`：挂在完整实体名后，实际文件是 `<id>.ogg.ogg.copy`。
     *
     * <p>不以 `.ogg` 结尾，所以目录扫描看不见它；崩溃残留由 {@link #sweep} 挪进 `rejected/`
     * （启动 / 玩家进出时跑）。
     */
    static final String COPY_SUFFIX = EntityAudit.COPY_SUFFIX;

    /**
     * 规范化改名的中间后缀：`<id>.ogg.rename`。
     *
     * <p>给 Windows 上"只改大小写"的改名准备的——那里目标"已存在"（其实就是同一个文件），
     * 直接换名会被当成覆盖而失败。{@link AdoptRules#isTemp} 把它算临时文件，
     * 残留不会被当成"该删的怪名字"。
     */
    static final String RENAME_SUFFIX = ".rename";

    /**
     * 复制互斥：后台哈希线程与主线程都可能走到这里（同一个 id 的实体只会有一份，但两条线会来抢）。
     *
     * <p>只锁复制这一步：后台复制 32MB 期间，主线程该跑的 tick 照跑。
     */
    private static final Object COPY_LOCK = new Object();

    /** 临时副本的序号：只避免并发撞名。 */
    private static final java.util.concurrent.atomic.AtomicLong INCOMING =
        new java.util.concurrent.atomic.AtomicLong();

    /**
     * 名册版本：凡 `store/` 里实体文件被新增 / 替换 / 改名 / 移走就 +1。
     * 周期扫描带上提交时的版本，应用时对不上就不拿旧名字集合做实体审计（否则会误下架刚收进来的歌）。
     */
    private static final java.util.concurrent.atomic.AtomicInteger ROSTER =
        new java.util.concurrent.atomic.AtomicInteger();

    private StoreFiles() {
    }

    /** 当前名册版本（后台扫描提交时记下，应用时比对）。 */
    static int rosterVersion() {
        return ROSTER.get();
    }

    /** 记一次 `store/` 名册变化（任何实体写入 / 改名 / 移走之后调用）。 */
    static void noteRosterChanged() {
        ROSTER.incrementAndGet();
    }

    /**
     * 内容寻址实体目录：`store/<sha1>.ogg`。**服务端内部存储，不要往里放东西**。
     *
     * <p>为什么叫 `store/` 而不叫 `audio/`：它和投放口 `music/` 并排放在 config/explainstone/ 下，
     * 名字比 `music/` 更像"音频文件夹"时，有人会直接把 `.ogg` 拷进来，于是"补歌不生效、
     * 版本不变、日志一个字都没有"——扫描只认 `music/`。**不认旧目录 `audio/`，也不搬它**：
     * 这里不考虑 0.x 的目录布局，放错地方的文件由目录那边指名报出来。
     */
    public static File dir() {
        return new File(new File(Explainstone.configDir, Explainstone.MODID), Explainstone.STORE_DIR);
    }

    /**
     * 把 source 复制成 target（原子改名落地，异常路径删临时文件）。
     *
     * <p>{@code ATOMIC_MOVE} 在同卷上是改名，不会出现"目标存在但内容不全"的窗口；文件系统不支持
     * （跨卷、部分网络盘）时退回 {@code REPLACE_EXISTING}。临时文件在异常路径上删掉。
     */
    public static void copy(File source, File target) throws IOException {
        copyInternal(source, target, null);
    }

    /**
     * 带取消检查的复制（决策 DN）：「代次变了就中止」——不在旧会话里把临时副本改名成实体。
     *
     * <p>每读一块、每次写前与改名落地前都问一次 {@code cancel}（后台线程无锁复核会话代次）；
     * 取消时关流、删临时副本并返回 {@code false}，不创建目标、不调用 {@link #noteRosterChanged()}。
     * 返回 {@code true} 表示目标已落成（此时名册版本已 +1）。
     */
    static boolean copyIfCurrent(File source, File target, Cancel cancel) throws IOException {
        return copyInternal(source, target, cancel);
    }

    private static boolean copyInternal(File source, File target, Cancel cancel) throws IOException {
        synchronized (COPY_LOCK) {
            if (sweepCancelled(cancel)) {
                return false;
            }
            File tmp = new File(target.getParentFile(), target.getName() + COPY_SUFFIX);
            try {
                boolean cancelled = false;
                InputStream in = new FileInputStream(source);
                try {
                    OutputStream out = new FileOutputStream(tmp);
                    try {
                        byte[] buffer = new byte[64 * 1024];
                        int read;
                        while ((read = in.read(buffer)) > 0) {
                            if (sweepCancelled(cancel)) {
                                cancelled = true;
                                break;
                            }
                            out.write(buffer, 0, read);
                        }
                    } finally {
                        out.close();
                    }
                } finally {
                    in.close();
                }
                if (cancelled || sweepCancelled(cancel)) {
                    tmp.delete();
                    return false;
                }
                try {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                if (sweepCancelled(cancel)) {
                    // 改名刚落成时换了会话：不再推进名册版本（旧实体留给孤儿清扫处理）
                    return false;
                }
                noteRosterChanged();
                return true;
            } catch (IOException e) {
                tmp.delete();
                throw e;
            }
        }
    }

    /**
     * 单遍"边算边拷"的落地目标：`store/.incoming-<序号>.ogg.copy`。
     *
     * <p>为什么不在投放口旁边开一个临时目录：目标盘与最终落点必须同一个卷，否则最后的改名会
     * 退化成"复制一遍"（跨卷不能原子改名），单遍读就白省了。后缀用 `.copy` 是配合
     * {@code DropStore} 的两条规则——它算"受管的半成品"，正在写时清扫不碰，崩溃留下的残骸
     * 下一轮被挪进 `rejected/`。
     *
     * <p>序号只用来避免并发撞名，不承载语义。
     */
    public static File incoming() throws IOException {
        File store = dir();
        // 目标目录可能还不存在（全新安装、或 store/ 被清过）：写临时文件之前就得建好，
        // 否则 FileOutputStream 直接失败，而失败日志只会说"哈希失败"，看不出是缺目录
        // 末尾再判一次 isDirectory：两路哈希会同时走到这里，先到的那一路把目录建好，
        // 后到的那一路的 mkdirs() 返回 false——那不是失败
        if (!store.isDirectory() && !store.mkdirs() && !store.isDirectory()) {
            throw new IOException("cannot create store dir: " + store);
        }
        long seq = INCOMING.incrementAndGet();
        return new File(store, ".incoming-" + seq + ".ogg.copy");
    }

    /**
     * 把 {@link #incoming()} 写好的副本落成正式名 `store/<id>.ogg`。
     *
     * <p>三件事：目录不在就建；目标已经有一份内容就校验它的 SHA-1 是否等于 `id`（内容寻址）——
     * 一致才只丢临时文件（同曲多块 / 内容已在库里），非空但不一致（损坏半成品 / 截断）用临时文件
     * 原子替换；目标不存在或 0 字节则直接原子改名。
     *
     * <p>校验读不了现有目标时保守处理：**不删现有目标**，异常交给调用方；临时文件也不在此处删，
     * 由调用方（`HashPipeline` 的 finally）清理。
     *
     * @param tmp {@link #incoming()} 给出的临时文件
     * @throws IOException 校验读盘、建目录或改名失败（校验读目标失败时临时文件保留）
     */
    public static boolean settle(TrackId id, File tmp) throws IOException {
        File store = dir();
        File target = new File(store, id.hex() + ".ogg");
        if (target.isFile() && target.length() > 0L) {
            return settleExisting(id, target, tmp);
        }
        if (!store.isDirectory() && !store.mkdirs()) {
            tmp.delete();
            throw new IOException("cannot create store dir: " + store);
        }
        if (target.isFile() && target.length() == 0L) {
            // 0 字节 = 上次崩在半路留下的残骸。`register` 只判 `isFile()`，
            // 留着它就会把这首记成"实体已就位"，然后每次点都静默失败（D.30 的同一个坑）
            if (!target.delete()) {
                Log.warn("catalog store remove empty entity failed file=" + target.getAbsolutePath());
            }
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
            noteRosterChanged();
            return true;
        } catch (AtomicMoveNotSupportedException e) {
            // 跨卷 / 部分网络盘：退回普通改名（此时已经不是原子语义，但目标不存在，够用）
        } catch (IOException e) {
            // 并发下另一个线程刚好先落了同一份内容：目标已就位，同样先校验内容再决定是否替换
            if (!target.isFile() || target.length() <= 0L) {
                tmp.delete();
                throw e;
            }
            return settleExisting(id, target, tmp);
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            noteRosterChanged();
            return true;
        } catch (IOException e) {
            // 这条退路连"目标已就位"的兜底都没有：失败就是失败，但临时文件不能留下——
            // 它不以 `.ogg` 结尾，扫描看不见，只会白占一份几十兆的空间
            tmp.delete();
            throw e;
        }
    }

    /**
     * 目标已有非空内容：校验其 SHA-1 是否等于 id（内容寻址）。一致保留目标只删临时文件，
     * 返回 {@code false}（实体本来就在、不归本次写入）；不一致（损坏半成品 / 截断）用
     * 临时文件原子替换并推进名册版本，返回 {@code true}。
     */
    private static boolean settleExisting(TrackId id, File target, File tmp) throws IOException {
        if (id.equals(entityDigest.of(target))) {
            tmp.delete();
            return false;
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException fallbackFailed) {
                tmp.delete();
                throw fallbackFailed;
            }
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
        noteRosterChanged();
        Log.warn("catalog store replace mismatched entity id=" + id.shortHex()
            + " file=" + target.getName());
        return true;
    }

    /**
     * 把一份实体的文件名规范成 `<小写 id>.ogg`；做不到返回 {@code null}。
     *
     * <p>为什么非得改：{@link AdoptRules#idOf} 大小写不敏感（Windows 的文件名可能被改成大写），
     * 而 {@link AudioStore#resolveById} 一律按 `store/<小写 hex>.ogg` 找。在大小写敏感的卷上，
     * `ABC….OGG` 认领进列表之后**每次下载都找不到实体**——列表里有、点开就失败。
     *
     * <p>改名失败**不删文件**：合规的字节比规范的名字值钱，留着下次启动再试。中间名
     * （{@link #RENAME_SUFFIX}）是给 Windows 上"只改大小写"的改名准备的。
     */
    public static File canonical(File store, File file, TrackId id) {
        String wanted = id.hex() + ".ogg";
        if (file.getName().equals(wanted)) {
            return file;
        }
        File target = new File(store, wanted);
        if (target.isFile() && !sameFile(file, target)) {
            // 同一份内容已经有规范名了（大小写敏感的卷上 `abc.ogg` 与 `ABC.OGG` 是两个文件）。
            // 两份都留着、这一份不认领：删哪个都可能删错，而且它们可能真的是两份不同的内容
            Log.warn("catalog adopt skip duplicate entity file=" + file.getName()
                + " canonical=" + wanted);
            return null;
        }
        if (file.renameTo(target)) {
            noteRosterChanged();
            Log.info("catalog adopt renamed file=" + file.getName() + " -> " + wanted);
            return target;
        }
        File mid = new File(store, wanted + RENAME_SUFFIX);
        if (mid.isFile() && !mid.delete()) {
            Log.warn("catalog adopt rename blocked file=" + file.getName()
                + " by=" + mid.getName());
            return null;
        }
        if (!file.renameTo(mid) || !mid.renameTo(target)) {
            // 中转也失败：**把文件改回原名**，不认领（改名失败不是删文件）
            if (mid.isFile() && !mid.renameTo(file)) {
                Log.error("catalog adopt rename rollback failed file=" + mid.getName()
                    + " -> " + file.getName());
            }
            Log.warn("catalog adopt rename failed file=" + file.getName()
                + " -> " + wanted);
            return null;
        }
        noteRosterChanged();
        Log.info("catalog adopt renamed file=" + file.getName() + " -> " + wanted);
        return target;
    }

    /** 两个 {@code File} 指向同一个文件吗（光比路径会漏掉大小写不敏感的卷）。 */
    private static boolean sameFile(File a, File b) {
        try {
            return Files.isSameFile(a.toPath(), b.toPath());
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * `store/` 里现存的实体个数（名字形如 `<sha1>.ogg`）。
     *
     * <p>只做一趟 `list()` + 名字形状判断，**不 stat**：5 秒一次的重试路径上不能有"每个文件一次
     * 系统调用"，几千首时那就是几千次 stat（与实体审计同一条理由）。
     */
    public static int countEntities() {
        File store = dir();
        String[] names = store.isDirectory() ? store.list() : null;
        if (names == null) {
            return 0;
        }
        int count = 0;
        for (String name : names) {
            if (AdoptRules.idOf(name) != null) {
                count++;
            }
        }
        return count;
    }

    /**
     * 把 `store/` 里**没有人引用**的文件挪进 `rejected/`。
     *
     * <p>为什么要清：`store/` 是内部存储，但它是普通目录——上传中断、复制中断、改过名字、
     * 索引被手工编辑过，都会在这里留下"没人认领"的字节。它们既不会被列表发出去、也不会被扫描看到，
     * 只是静静占盘，而下次 `adopt` 还要拿它们逐个判合规。
     *
     * <p><b>什么算孤儿</b>：半成品（`.ogg.copy` / `.ogg.part` / `.ogg.rename`）；索引可信时
     * 还包括名字像实体（`<sha1>.ogg`）但没人引用的文件，以及 `store/` 里其他任何普通文件
     * （例如管理员误放的 `backup.mp3`、改名残留）——都会被挪进 `rejected/`。
     * **子目录与特殊文件不动**（非普通文件），那些不替管理员决定。
     *
     * <p><b>索引不可信时只清半成品</b>：那时"表里没有"不等于"没人要"，判实体等于把整个
     * `store/` 搬进拒收区。这条由调用方用 {@code judgeEntities} 表达。
     *
     * <p>挪进 `rejected/` 而不是删：这些字节可能是唯一一份真身，管理员还能自己看一眼；
     * 拒收区本来就有上限与清空入口。
     *
     * @param trigger      日志里的来源（`startup` / `login` / `logout`）
     * @param judgeEntities 能不能下"没人引用"的结论（索引可信且索引文件在时为 true）
     * @param reference    判"这条内容还有人要么"
     */
    public static Sweep sweep(String trigger, boolean judgeEntities, Reference reference) {
        return sweep(trigger, judgeEntities, reference, null);
    }

    /**
     * 同 {@link #sweep(String, boolean, Reference)}，但带取消检查（异步清扫用，G9-S3）。
     *
     * <p>取消检查在列目录前、每个文件分类前与真正移动前各复核一次：换世界后旧任务不会再
     * 用旧引用快照把新世界实体挪走；已挪走的部分照常记名册变化，但不再触发拒收区收口。
     */
    public static Sweep sweep(String trigger, boolean judgeEntities, Reference reference,
                              Cancel cancel) {
        if (sweepCancelled(cancel)) {
            return new Sweep(0, 0, 0);
        }
        runSweepProbe();
        if (sweepCancelled(cancel)) {
            return new Sweep(0, 0, 0);
        }
        File store = dir();
        // **只列名字，不逐文件 stat**：`store/` 里绝大多数是索引引用着的实体，只看名字就留下了；
        // 旧实现先对每个文件调 isFile()（Windows 上一次 stat），几千首时每次登录 / 下线都白跑几千次。
        // 只有名字确实像孤儿 / 半成品的才去碰盘（isFile + isSettling）。
        String[] names = store.isDirectory() ? store.list() : null;
        if (names == null) {
            return new Sweep(0, 0, 0);
        }
        int moved = 0;
        int kept = 0;
        int failed = 0;
        boolean aborted = false;
        for (String name : names) {
            if (sweepCancelled(cancel)) {
                aborted = true;
                break;
            }
            TrackId id = AdoptRules.idOf(name);
            if (id != null && (!judgeEntities || reference.contains(id))) {
                // 索引引用的实体，或索引不可信状态下的一切实体
                kept++;
                continue;
            }
            File file = new File(store, name);
            if (!file.isFile()) {
                // 子目录 / 特殊文件：留着让人自己看，不替管理员决定
                kept++;
                continue;
            }
            if (DropStore.isSettling(file)) {
                // 正在被写（`.copy` 的复制 / `.part` 的上传）：这一轮不碰，下一轮再看
                kept++;
                continue;
            }
            runSweepProbe();
            if (sweepCancelled(cancel)) {
                aborted = true;
                break;
            }
            if (DropStore.moveToReject(file, "store-orphan")) {
                moved++;
            } else {
                failed++;
            }
        }
        if (moved > 0) {
            noteRosterChanged();
            if (!aborted) {
                // 一次可能挪进几十 MB，当场收口，别等 5 分钟那一拍
                DropStore.enforceRejectLimit();
            }
        }
        if (moved > 0 || failed > 0 || aborted) {
            // 字段名 ASCII：中文控制台 grep 不到（附录 C.34）
            Log.info("catalog sweep trigger=" + trigger + " moved=" + moved + " kept=" + kept
                + " failed=" + failed + " aborted=" + aborted + " entities=" + judgeEntities
                + " store=" + store.getAbsolutePath());
        } else {
            Log.debug("catalog sweep trigger=" + trigger + " moved=0 kept=" + kept);
        }
        return new Sweep(moved, kept, failed);
    }
}
