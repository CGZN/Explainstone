package com.ginka.explainstone.logic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import com.ginka.explainstone.media.TrackId;

/**
 * 实体审计的**判据**：索引里有这一条，`store/<sha1>.ogg` 还在不在；不在时该补、该下架，还是先不动。
 *
 * <p>纯逻辑，不碰磁盘、不引用 Minecraft。真正做这件事的 {@code server.CatalogStore} 需要真目录、
 * 真索引；而"缺了一份该怎么办"本身只有三个输入：条目表、`store/` 当前的名字集合、原件还在不在。
 * 抽出来之后，下面这几条最容易写错的分支都能拿临时数据断言：
 * <ol>
 *   <li>**正在落地的不算缺**：{@code CatalogStore.copy} 先写 {@code <id>.ogg.ogg.copy} 再原子改名，
 *       中间那一瞬间 `store/` 里只有 `.copy`。把它当成"缺了"就会一边复制一边下架它自己；</li>
 *   <li>**原件在就绝不下架**：这才是"store/ 被当垃圾清了"时能自愈的那条路；</li>
 *   <li>**原件不在就立刻下架，且不受"每轮补几个"的名额限制**：下架只是改内存 + 落一次索引，
 *       没有整文件复制。名额是给"补"的——一次补一份最长 32MiB 的复制，那条路必须限次。
 *       混在一起（早先的实现那样）会让"store/ 与投放口都被清空"的状态按 30 秒一首拖几个小时；</li>
 *   <li>**判断不了就不下结论**：投放口目录没挂上 / 磁盘读不出来时，`Sources.has` 返回
 *       {@code null}，对应条目只记 {@code deferred}。盘没挂上的时候把整个列表清空，比缺几首歌严重得多。</li>
 * </ol>
 *
 * <p>只认**名字集合**、不逐条 `isFile()`：一次 {@code list()} 换掉 N 次 `stat`，这是"有间隔扫描"
 * 能安心缩短间隔的前提（5000 首时前者是一次目录遍历，后者是 5000 次系统调用）。
 */
public final class EntityAudit {

    /** 实体文件名后缀（`store/<sha1>.ogg`）。 */
    public static final String ENTITY_SUFFIX = ".ogg";

    /**
     * 正在落地的实体的后缀：挂在**完整实体名**后面，所以实际文件是
     * `store/<sha1>.ogg` + `.ogg.copy` = `store/<sha1>.ogg.ogg.copy`。
     *
     * <p>不以 `.ogg` 结尾（是 `.copy` 结尾），所以目录扫描看不见它，也不会被当成"某首歌"登记。
     * **三个判定点都用"实体名 + 后缀"拼接**（本类 {@code hasEntity} 的入参、{@code EntityAuditor}、
     * `DropStore` 的残片识别），所以这个双后缀是自洽的；真要改名得三处一起改，否则会出现
     * "一边复制、一边被判成孤儿下架"。
     */
    public static final String COPY_SUFFIX = ".ogg.copy";

    /**
     * "原件还在不在"的回答，**三态**。
     *
     * <p>不能用 boolean：`false` 的含义是"确认不在 → 该下架"，而"投放口目录整个不在"必须表达成
     * "不知道"。两件事混成一个值，就是"盘没挂上，列表被清空"。
     */
    public interface Sources {
        /**
         * @return {@link Boolean#TRUE} 原件在（补一份就行）；{@link Boolean#FALSE} 确认不在（该下架）；
         *         {@code null} 判断不了（目录没挂 / 读不出）——此时**不许下架**
         */
        Boolean has(String name);
    }

    /** 一条待审的索引条目：只要 id 与名字，别的字段审计用不上。 */
    public static final class Item {
        public final TrackId id;
        public final String name;

        public Item(TrackId id, String name) {
            this.id = id;
            this.name = name;
        }

        /** 它在 `store/` 里应该叫什么。 */
        public String entityName() {
            return id.hex() + ENTITY_SUFFIX;
        }
    }

    /** 一次审计的结论：要补的、要下架的、以及"说不上来先放着"的条数。 */
    public static final class Plan {
        private final List<Item> restore;
        private final List<Item> drop;
        private final int missing;
        private final int deferred;

        Plan(List<Item> restore, List<Item> drop, int missing, int deferred) {
            this.restore = Collections.unmodifiableList(restore);
            this.drop = Collections.unmodifiableList(drop);
            this.missing = missing;
            this.deferred = deferred;
        }

        /** 本轮要试着补回来的（已经按名额裁过；**尝试不等于成功**，失败的下轮再来）。 */
        public List<Item> restore() {
            return restore;
        }

        /** 本轮要下架的（原件确认不在，不受名额限制）。 */
        public List<Item> drop() {
            return drop;
        }

        /** 实体缺失的条数（含补的、下架的、推迟的）。 */
        public int missing() {
            return missing;
        }

        /** 缺了、原件也在，但本轮名额用完的条数。 */
        public int deferred() {
            return deferred;
        }

        /** 这一轮有没有任何动作（用来决定要不要打日志）。 */
        public boolean changed() {
            return !restore.isEmpty() || !drop.isEmpty();
        }
    }

    private EntityAudit() {
    }

    /**
     * 算一轮审计。
     *
     * @param items      索引里的全部条目
     * @param storeNames `store/` 当前的文件名集合；**{@code null} = 读不出名单**，此时一条结论都不下
     *                   （与"目录是空的"不同：空的就该补/该下架，读不出不该动）
     * @param maxRestores 本轮最多尝试补几个（每次尝试都可能排一次整文件复制；复制跑在后台线程，
     *                    名额限的是"一轮最多补几份"，别一次把补拷贝队列塞满）
     * @param sources    原件还在不在
     */
    public static Plan plan(List<Item> items, Set<String> storeNames, int maxRestores,
                            Sources sources) {
        List<Item> restore = new ArrayList<Item>();
        List<Item> drop = new ArrayList<Item>();
        if (items == null || storeNames == null || sources == null) {
            // 名单读不出来：一条结论都不下（返回空表，不是"全部下架"）
            return new Plan(restore, drop, 0, 0);
        }
        int budget = Math.max(0, maxRestores);
        int missing = 0;
        int deferred = 0;
        for (Item item : items) {
            if (item == null || item.id == null || item.name == null) {
                continue;
            }
            String entity = item.entityName();
            if (storeNames.contains(entity)
                || storeNames.contains(entity + COPY_SUFFIX)) {
                // 在，或者正在落地（先写 .copy 再原子改名）：都不是"缺"
                continue;
            }
            missing++;
            Boolean present = sources.has(item.name);
            if (present == null) {
                // 判断不了（投放口没挂上）：推迟，**不下架**
                deferred++;
                continue;
            }
            if (!present.booleanValue()) {
                // 两处都没有 = 内容真的没了：下架。不受名额限制——这条路上没有复制
                drop.add(item);
                continue;
            }
            if (budget > 0) {
                budget--;
                restore.add(item);
            } else {
                deferred++;
            }
        }
        return new Plan(restore, drop, missing, deferred);
    }
}
