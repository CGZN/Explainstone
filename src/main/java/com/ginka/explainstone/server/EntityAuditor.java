package com.ginka.explainstone.server;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.ginka.explainstone.logic.EntityAudit;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;

/**
 * 实体审计：索引里登记着、`store/<id>.ogg` 却不在的那几条该怎么办。
 *
 * <p>**为什么要有**：`store/` 是普通目录，实测有人当垃圾清过。清掉之后条目还挂在列表里，
 * 客户端点一次白等一次超时，症状是"列表里有歌、点下去没声音"，而管理员往往很久之后才发现。
 *
 * <p>**多久跑一次**：每 {@code CatalogScanner.AUDIT_EVERY_SCANS} 次重扫（默认单人 5 秒、专用服 10 秒，
 * 随 {@code scanIntervalSeconds} 按比例变长），启动时另有一次。判"在不在"用的是一次目录遍历
 * （`list()` 拿名字集合），不是逐条 `isFile()`：
 * 5000 首时前者是一趟 `readdir`、后者是 5000 次 `stat`。
 *
 * <p>**缺了怎么办**（判据全在 {@link EntityAudit}，那边有单测）：
 * <ul>
 *   <li>原件还在 → 补一份；每轮最多 {@link #MAX_RESTORES_PER_AUDIT} 个——一次补就是一次
 *       整文件复制（最长 32MB），复制本身在 {@code CatalogStore} 的后台线程上跑，这里只受理、
 *       不阻塞 tick；名额防的是一轮把队列塞满、在机械盘上连续猛读；</li>
 *   <li>原件也不在 → **立刻下架**，且**不受上面那个名额限制**：下架只是改内存 + 落一次索引，
 *       没有复制。两件事共用一个名额，会让"`store/` 与投放口都被清空"的状态按 30 秒一首
 *       拖上几个小时——那正是这次要修的症状；</li>
 *   <li>判断不了（投放口目录没挂上）→ 只记 deferred，**绝不清列表**。</li>
 * </ul>
 *
 * <p>这里**不判"实体是不是 0 字节"**：写实体是先写 `.copy` 再原子改名，正常路径产生不了 0 字节；
 * 真被外部截断时，发送路径（`AudioStore.resolveById` → `CatalogStore.ensureEntity`）的
 * `length > 0` 检查会把它当缺失并顺手补一份（按 id 冷却 60 秒），不需要审计每轮为它 stat 一遍。
 *
 * <p><b>纪律</b>：本类只认两样东西——{@link IndexLedger} 的账接口，和 {@link Ops} 里的四个动作
 * （补一份 / 下架一首 / 合并落盘 / 原件还在吗）。**它不碰扫描、不碰哈希、不碰协议版本**，
 * 也不自己落盘：一次审计改掉多条，落盘由调用方合并做一次（{@link Ops#flush()}）。
 *
 * <p>这也是 2c-3 的判据：从 {@code CatalogStore} 拆出来之后，审计的结论只经由这几个动作回到
 * 账上——它不再回头摸 `CatalogStore` 的静态字段，也不参与"叫醒子系统"的顺序。
 *
 * <p><b>锁</b>：{@link #SUSPECT} 是并发集合（读线程登记不会与审计的快照 / 清空互丢）；
 * {@link #audit}、{@link #reset} 与 {@link #suspect} 的"取快照 + 清空"及索引读写统一在
 * {@code CatalogStore.class} 类锁内完成（audit 自己取锁，调用方无需已持有），
 * 与读线程的查询使用同一把锁；{@link Ops} 的四个动作也是在持有该锁时被调用的。
 */
final class EntityAuditor {

    /** 每轮最多补几份（下架不受限，见类注释）。 */
    private static final int MAX_RESTORES_PER_AUDIT = 1;

    /**
     * "客户端要过、但实体发不出去"的 id，等下一轮审计处理。
     *
     * <p>由 {@code AudioStore.resolveById} 记进来（见 {@link #suspect(TrackId)}）。
     * 存 hex 而不是 {@link TrackId}：这里只是"待复查名单"，不需要 id 的任何语义。
     */
    private static final Set<String> SUSPECT =
        Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /**
     * 最近一次审计的分项计数。
     *
     * <p>为什么不把 {@code EntityAudit.Plan} 直接带到调用方：审计是每 10 秒自动跑的，
     * 手动重扫只是"现在立刻再跑一次"；两个入口读同一组字段，
     * 日志里的 `catalog audit …` 与命令回话才不会出现两套口径。
     */
    private static int lastMissing;
    /** 本轮受理的补拷贝数（复制在后台线程，不保证此刻已经落成）。 */
    private static int lastRestored;
    /**
     * 本轮实际下架的条目数：含常规缺实体通道与可疑实体通道（两个通道都是真的摘了条目），
     * 供 rescan 回话与 `catalog audit` 日志共用口径（AUD-S2-6）。
     */
    private static int lastDropped;
    private static int lastDeferred;

    private EntityAuditor() {
    }

    /**
     * 审计要用的四个动作，由 {@code CatalogStore} 提供。
     *
     * <p>继承 {@link EntityAudit.Sources}：判"原件还在不在"本来就是这个类要问的问题之一，
     * 不另起一个同名的 oracle。
     */
    interface Ops extends EntityAudit.Sources {

        /**
         * 受理一份实体补拷贝（`music/` 的原件 → `store/<id>.ogg`，复制在后台线程）：
         * 已受理或实体已就绪回 {@code true}，没有原件 / 队列满回 {@code false}。
         */
        boolean restore(TrackId id, String name);

        /** 下架一首（改内存 + 记三本账）；成了回 {@code true}。 */
        boolean drop(TrackId id, String name);

        /** 这一轮改过东西：三本账合并落一次盘。 */
        void flush();
    }

    /**
     * 下载路径发现"实体发不出去、又没有原件"时登记一下，下一轮审计处理
     * （见 {@link #dropSuspected(Ops)}）。
     */
    static void suspect(TrackId id) {
        synchronized (CatalogStore.class) {
            if (id != null) {
                SUSPECT.add(id.hex());
            }
        }
    }

    static int lastMissing() {
        synchronized (CatalogStore.class) {
            return lastMissing;
        }
    }

    static int lastRestored() {
        synchronized (CatalogStore.class) {
            return lastRestored;
        }
    }

    static int lastDropped() {
        synchronized (CatalogStore.class) {
            return lastDropped;
        }
    }

    static int lastDeferred() {
        synchronized (CatalogStore.class) {
            return lastDeferred;
        }
    }

    /** 换存档 / 停服：待复查名单与计数一起归零。 */
    static void reset() {
        synchronized (CatalogStore.class) {
            SUSPECT.clear();
            lastMissing = 0;
            lastRestored = 0;
            lastDropped = 0;
            lastDeferred = 0;
        }
    }

    /**
     * 跑一轮审计：先摘"确认两处都没有"的可疑份，再按名字集合判"补 / 摘 / 观望"。
     *
     * <p>整个内存与 {@link Ops} 调用段都在 {@code CatalogStore.class} 类锁内：
     * 读线程的索引查询、写路径的登记 / 摘除与这里互斥，不会读到清表中间态。
     *
     * @param ops        三个动作；{@code null} 一律不许
     * @param storeNames `store/` 当前的文件名集合；{@code null} = 读不出名单（记一行 WARN，不下结论）。
     *                   周期审计由后台扫描随投放口一起列好递进来，**不在 tick 线程再列一次目录**
     * @param sources    原件还在不在；周期审计用同一份扫描列出的名字集合判，不必逐条 `exists()`
     */
    static void audit(Ops ops, String[] storeNames, EntityAudit.Sources sources) {
        synchronized (CatalogStore.class) {
            // 计数每轮先清零：这是"这一次看到什么"，不是累计值（rescan 的回话直接读它）
            lastMissing = 0;
            lastRestored = 0;
            lastDropped = 0;
            lastDeferred = 0;
            // 先处理"客户端要过、但发不出去"的那几份（实体 0 字节且没有原件）：它们不会出现在
            // 下面的名字集合判据里（文件名在、所以"看起来在"），只能靠这条单独的通道摘掉
            int suspected = dropSuspected(ops, sources);
            // 目录不在 = 一个实体都没有（该补 / 该下架）；目录在但读不出名单 = 不下任何结论
            File store = StoreFiles.dir();
            if (storeNames == null) {
                Log.warn("catalog audit cannot list dir=" + store.getAbsolutePath()
                    + " (entries kept)");
                // 可疑通道已经摘掉条目：即使这一轮列不出 store/ 名单也照样要落盘，
                // 否则下架只留在内存里，重启后死条目复活（AUD-S2-3）
                lastDropped = suspected;
                if (suspected > 0) {
                    Log.info("catalog audit missing=0 restored=0 dropped=0 suspected=" + suspected
                        + " deferred=0 version=" + IndexLedger.version());
                    ops.flush();
                }
                return;
            }
            Set<String> storeNamesSet = new HashSet<String>(Math.max(16, storeNames.length * 2));
            Collections.addAll(storeNamesSet, storeNames);
            List<EntityAudit.Item> items = new ArrayList<EntityAudit.Item>(IndexLedger.CATALOG.size());
            for (TrackEntry entry : IndexLedger.CATALOG.entries()) {
                items.add(new EntityAudit.Item(entry.id(), entry.name()));
            }
            EntityAudit.Plan plan = EntityAudit.plan(items, storeNamesSet, MAX_RESTORES_PER_AUDIT, sources);
            lastMissing = plan.missing();
            lastDeferred = plan.deferred();
            int restored = 0;
            for (EntityAudit.Item item : plan.restore()) {
                if (ops.restore(item.id, item.name)) {
                    restored++;
                }
            }
            int dropped = 0;
            for (EntityAudit.Item item : plan.drop()) {
                if (ops.drop(item.id, item.name)) {
                    dropped++;
                }
            }
            lastRestored = restored;
            lastDropped = dropped + suspected;
            if (restored > 0 || dropped > 0 || suspected > 0 || plan.deferred() > 0) {
                Log.info("catalog audit missing=" + plan.missing() + " restored=" + restored
                    + " dropped=" + dropped + " suspected=" + suspected
                    + " deferred=" + plan.deferred() + " version=" + IndexLedger.version());
            }
            if (dropped > 0 || suspected > 0) {
                // 版本已经涨过：落盘，否则重启后又把死条目读回来。
                // 这里一次性提交：上面是逐条改内存的，一条一交会把一次审计变成 N 份快照
                ops.flush();
            }
        }
    }

    /**
     * 客户端要过、但实体发不出去（0 字节 / 超限），而且没有原件可补——这份内容只能摘掉，不能留着。
     *
     * <p>为什么不指望"补一份"：上传来的曲目在 {@code music/} 里没有原件，
     * {@code CatalogStore.ensureEntity} 无从下手；而索引留着它，玩家重传又会被判
     * "已经有这份内容"（{@code registerUploaded} 的 ALREADY_PRESENT），于是谁也修不了。
     * 摘掉之后名字释放，玩家再传一次就回来了——账本里会留一条"删过"，上传前正好问一句。
     *
     * <p>只处理"确认两处都没有"的：原件在（或判断不了）就交给 {@link EntityAudit} 的"补"那条路，
     * 那边有冷却与名额，不会把一条本来能自愈的歌删掉。
     *
     * @return 摘掉了几条
     */
    private static int dropSuspected(Ops ops, EntityAudit.Sources sources) {
        if (SUSPECT.isEmpty()) {
            return 0;
        }
        List<String> pending = new ArrayList<String>(SUSPECT);
        SUSPECT.clear();
        int dropped = 0;
        File store = StoreFiles.dir();
        for (String hex : pending) {
            TrackId id = TrackId.parseOrNull(hex);
            if (id == null) {
                continue;
            }
            String name = IndexLedger.CATALOG.nameOf(id);
            if (name == null) {
                continue;                       // 条目已经不在列表里了
            }
            File entity = new File(store, id.hex() + ".ogg");
            long length = entity.isFile() ? entity.length() : -1L;
            if (length > 0L) {
                continue;                       // 已经修好了（补上了 / 重传过了）
            }
            if (new File(store, entity.getName() + StoreFiles.COPY_SUFFIX).isFile()) {
                SUSPECT.add(hex);               // 正在落地：下一轮再看，别跟复制抢同一个 id
                continue;
            }
            Boolean source = sources.has(name);
            if (source == null || source.booleanValue()) {
                continue;                       // 原件在（或判断不了）：交给"补"，不摘
            }
            Log.warn("catalog drop broken entity id=" + id.shortHex()
                + " name=" + name + " bytes=" + Math.max(0L, length));
            if (ops.drop(id, name)) {
                dropped++;
            }
        }
        return dropped;
    }
}
