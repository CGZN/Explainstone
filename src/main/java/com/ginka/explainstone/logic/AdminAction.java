package com.ginka.explainstone.logic;

import java.util.ArrayList;
import java.util.List;

/**
 * 管理动作清单：**名字 + 门槛**，仅此两件事。
 *
 * <p>把动作做成枚举而不是散在命令的 {@code switch} 里，是为了让"谁能做什么"只有一份来源：
 * 客户端组包要校验、服务端裁决要校验、控制台命令要校验，三处都必须读同一张表。任何一处
 * 自己写 {@code if (op) …} 都会让"界面能点、服务端照做"变成两套口径。
 *
 * <p>本类是纯逻辑：不认 Minecraft、不认网络、不认日志。执行与回话在
 * {@code server.AdminService}，那里负责把 {@link #minLevel} 换成"这个人够不够"。
 */
public enum AdminAction {

    /** 查自己在这个服上的管理等级。任何玩家都可问，不需要任何权限。 */
    WHOAMI("whoami"),
    /** 查投放口占用（文件数 + 总字节）。只读，任何玩家可用。 */
    DROP_USAGE("usage"),
    /**
     * 清空投放口**与拒收区**：删 {@code music/} 下的原件 + {@code rejected/} 里的全部普通文件，
     * **都不碰 {@code store/}**——列表的真身在那里，删这些不会下架任何一首歌
     * （见 PLAN §4.8「现行动作」与 §4.13）。
     *
     * <p>拒收区放的是不合格的失败品（超单文件上限、格式不在 {@code dropFormats}），不影响播放，
     * 但会占着它自己的上限；管理员"腾地方"时两件事是同一个念头，所以合成一条命令。
     *
     * <p>只给管理员（等级 {@link #OP_LEVEL} 及以上）；普通玩家发这个动作会被直接拒掉，
     * 不存在"删自己提交的"这种降级形态——下架曲目只能由管理员决定（决策 AI）。
     */
    PURGE_DROP("purge"),
    /**
     * **下架一首歌**（{@code delete}）：删 {@code store/<sha1>.ogg} 与投放口原件，再摘索引条目。
     *
     * <p>与 {@link #PURGE_DROP} 的区别是"删的是列表里的条目，不是投放口的垃圾"——它是唯一能让
     * 一首歌从列表里消失的动作，所以只给管理员，且**不接受"删我自己的"**（决策 AI）。
     */
    DELETE_TRACK("delete"),
    /**
     * **立刻重扫投放口与实体目录**：等于是把下一次自动扫描（默认每 1–2 秒的扫描节拍）提前跑一次，外加一次
     * 实体审计（`store/` 里缺的从 `music/` 补一份、两处都没有的摘掉条目）。不删文件、不改协议，
     * 但可能复制一份实体（补 `store/`）——那是审计本来就有的行为。
     *
     * <p>门槛与下架同级：它会让"列表里出现什么"发生变化（登记新文件 / 摘掉死条目），
     * 属于改动服务端数据；而且扫描会读一遍目录，不该让普通玩家随便触发。
     */
    RESCAN("rescan"),
    /**
     * **认领 `store/` 里的实体**：只在**索引文件丢失**时可用。
     *
     * <p>索引没了、`store/` 里还留着实体时，服务端会进入"禁写"状态：内存里是空表，写出去就等于
     * 把真实内容盖掉。这条命令是那个状态下唯一的出路——管理员拍板"这些实体就是列表"，服务端据此
     * 重建索引（不合规的删掉、合规的认领，来源记为 `unknown`）。
     *
     * <p>正常状态下它什么都不做：列表本来就有条目，再认领一遍只会被判成"已经在列表里"。
     * 门槛与下架同级——它写的是索引本身。
     */
    ADOPT("adopt");

    /** 与 {@code canUseCommand(2, …)} 同口径的 OP 门槛。 */
    public static final int OP_LEVEL = 2;

    /** {@code delete} 的简写：命令补全与 {@link #byId} 都认它，只在这一处定义。 */
    public static final String ALIAS_DELETE = "del";

    private final String id;

    AdminAction(String id) {
        this.id = id;
    }

    /** 命令与日志里用的稳定标识；**不要翻译**。 */
    public String id() {
        return id;
    }

    /**
     * 执行它需要的最低等级；0 = 任何玩家。
     *
     * <p>门槛写在方法里而不是构造参数上：枚举常量的初始化早于静态字段，构造参数里引用
     * {@link #OP_LEVEL} 会被编译器判成前向引用。集中在这个 switch 里仍然只有一份来源。
     */
    public int minLevel() {
        switch (this) {
            case WHOAMI:
            case DROP_USAGE:
                return 0;
            case PURGE_DROP:
            case DELETE_TRACK:
            case RESCAN:
            case ADOPT:
            default:
                // 新增动作默认按 OP 处理：默认放行比默认拒绝更危险，漏写一处就是"人人可删"
                return OP_LEVEL;
        }
    }

    /**
     * 按标识找动作；认不出返回 {@code null}（调用方据此回"未知动作"，不要静默当成功）。
     *
     * <p>{@code del} 是 {@link #DELETE_TRACK} 的简写：玩家侧已经有 {@code /es del}（从方块列表里
     * 去掉一首），敲 {@code /es server del} 时脑子里想的往往也是"删一首"。与其让人对着
     * "没有这个管理动作"重敲一遍，不如认下这个写法——两条命令的语义相差很远，但都指向"去掉"。
     */
    public static AdminAction byId(String id) {
        if (id == null) {
            return null;
        }
        if (ALIAS_DELETE.equalsIgnoreCase(id)) {
            return DELETE_TRACK;
        }
        for (AdminAction action : values()) {
            if (action.id.equalsIgnoreCase(id)) {
                return action;
            }
        }
        return null;
    }

    /**
     * 命令补全用的名字：**每个动作的标识 + 已认下的简写**。
     *
     * <p>这张表存在的唯一理由：补全列表原来是手写在命令类里的，与枚举各维护一份——
     * 加一个动作时最容易忘的就是补全，表现是"命令能敲、Tab 补不出来"。
     * 现在只有一个来源，加动作不必再改命令类。
     */
    public static List<String> completions() {
        List<String> out = new ArrayList<String>();
        for (AdminAction action : values()) {
            out.add(action.id);
        }
        if (!out.contains(ALIAS_DELETE)) {
            out.add(ALIAS_DELETE);
        }
        return out;
    }
}
