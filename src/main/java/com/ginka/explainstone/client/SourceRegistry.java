package com.ginka.explainstone.client;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.util.math.BlockPos;

/**
 * 组的登记表：这一 tick 该有哪些源、哪些要换歌、哪些该丢。
 *
 * <p><b>它是纯逻辑</b>：不碰世界、不碰音频、不发包、不读静态状态。输入是"本 tick 在播的方块"
 * 与"上一 tick 已经有组的方块"，输出是三个动作。{@code SpeakerPlayback} 只按这三个列表去
 * 建 / 换 / 丢 {@code Group}——所以"什么时候算换歌"这件事第一次有了可以单测的落点。
 *
 * <p><b>一条铁律：一块一个组，不按曲目合并。</b>同一首在两块方块上就是两个组，各自建流、
 * 各自对账；合并会让任一方的纠偏把另一方一起拽走，表现是进度反复跳变（见
 * {@code SpeakerPlayback} 的类注释）。
 *
 * <p>三条不变量（改这里之前先看单测）：
 * <ol>
 *   <li>**曲目没变就不重建**：重建会丢掉已经播到的位置，听起来是"每隔几 tick 从头来一下"；</li>
 *   <li>**名字查不到（{@code track == null}）不等于歌没了**：保留旧组，既不换也不丢——名单正在
 *       重拉、方块实体那份被重置时都会这样，丢了就是一段可听的空档；</li>
 *   <li>**同一块只认第一条**：调用方理论上不会重复，重复了也只会建一个组。</li>
 * </ol>
 *
 * <p>调用点：{@code SpeakerPlayback.tickGroups}（每 tick 一次），拿返回的三个列表去建 / 换 / 丢
 * {@code Group}。它自己不认识音频也不认识世界，所以规则可以单测。
 */
public final class SourceRegistry {

    /** 一只"本 tick 在播"的方块：位置 + 它现在该播的曲目。 */
    public static final class Live {
        public final BlockPos pos;
        /** 曲目名；{@code null} = 名字一时查不到（语义见类注释的不变量 2）。 */
        public final String track;

        public Live(BlockPos pos, String track) {
            this.pos = pos;
            this.track = track;
        }
    }

    /** 三个动作。**同一块最多出现在一个列表里**。 */
    public static final class Plan {
        /** 本来没有组，要新建（含"同一首在另一块方块上"）。按输入顺序。 */
        public final List<Live> create = new ArrayList<Live>();
        /** 有组、但曲目变了：先丢旧的、再按这一条建。 */
        public final List<Live> replace = new ArrayList<Live>();
        /** 有组、这一 tick 却不在 live 里（暂停 / 走出范围 / 方块没了 / 挂起）：丢掉。 */
        public final List<BlockPos> drop = new ArrayList<BlockPos>();

        public boolean isEmpty() {
            return create.isEmpty() && replace.isEmpty() && drop.isEmpty();
        }
    }

    private SourceRegistry() {
    }

    /**
     * 算这一 tick 的三个动作。
     *
     * @param live     本 tick 在播的方块（调用方已过滤掉"加载不了 / 不是讲解石 / 没在播 / 挂起"）
     * @param existing 上一 tick 有组的方块 → 那个组正在播的曲目（保持插入顺序的 Map 更直观）
     */
    public static Plan reconcile(List<Live> live, Map<BlockPos, String> existing) {
        Plan plan = new Plan();
        Set<BlockPos> seen = new HashSet<BlockPos>();
        for (Live item : live) {
            if (item == null || item.pos == null) {
                continue;
            }
            if (!seen.add(item.pos)) {
                continue; // 同一块重复出现：只认第一条
            }
            if (item.track == null) {
                // 名字查不到 **不是** "这首歌没了"：保留旧组即可，既不作 create 也不进 drop
                continue;
            }
            String old = existing.get(item.pos);
            if (old == null) {
                plan.create.add(item);
            } else if (!old.equals(item.track)) {
                plan.replace.add(item);
            }
        }
        for (BlockPos pos : existing.keySet()) {
            if (!seen.contains(pos)) {
                plan.drop.add(pos);
            }
        }
        return plan;
    }
}
