package com.ginka.explainstone.speaker;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 播放模式。
 *
 * <p>简单界面的左栏有模式按钮，点一下在 {@link #ACTIVE} 这两项之间切
 * （顺序播放 ⇄ 单曲循环，`/es mode` 同样可设）。
 *
 * <p>只有这两个值。第三个值**不存在，也不用管**：任何认不出来的名字或越界的 ordinal
 * （老存档里残留的、或别人手改出来的）都走同一条回落路径——{@link #byId} / {@link #byOrdinal}
 * 返回 {@link #SEQUENCE}。这层"不认识的模式变默认值"是通用兜底，不为某个特定旧值写分支，
 * 也不给提示。
 *
 * <p>**不做"随机"**：每端各自 {@code Math.random()} 取下一首，
 * 多端必然各播各的，与"服务端权威、所有人听同一首"直接冲突。
 *
 * <p><b>存档用名字、网络用 ordinal，两套口径别再混为一谈</b>：NBT 里写 {@link #getId()} 的字符串
 * （旧存档按名字读，改名不会读错），但 {@code PacketSpeakerAction} / {@code PacketSpeakerState}
 * 传的是 {@code ordinal()} 的 byte。两端是同一个 jar、枚举顺序一致，所以可以这么传——
 * 代价是**调整枚举顺序等于改协议**，新增值只能往后追加（见 PLAN §3.4 字段表）。
 */
public enum PlayMode {

    /** 按列表顺序播，列表放完即停（曲末由服务端时间轴判定，见 PLAN 决策 N）。 */
    SEQUENCE("sequence"),
    /** 单曲循环。 */
    REPEAT_ONE("repeat_one");

    /** 界面上允许切换的模式，按切换顺序排列。 */
    public static final List<PlayMode> ACTIVE =
        Collections.unmodifiableList(Arrays.asList(SEQUENCE, REPEAT_ONE));

    private static final PlayMode[] VALUES = values();

    private final String id;

    PlayMode(String id) {
        this.id = id;
    }

    public String getId() {
        return id;
    }

    /** 界面文案走本地化，枚举里不放中文，免得客户端语言切换后仍是中文。 */
    public String getTranslationKey() {
        return "gui.explainstone.mode." + id;
    }

    /** 在 {@link #ACTIVE} 里取下一个；当前值不在 ACTIVE 时回落到第一个。 */
    public PlayMode nextActive() {
        int index = ACTIVE.indexOf(this);
        if (index < 0) {
            return ACTIVE.get(0);
        }
        return ACTIVE.get((index + 1) % ACTIVE.size());
    }

    /** 存档读数。认不出来就回落 {@link #SEQUENCE}。 */
    public static PlayMode byId(String id) {
        if (id != null) {
            for (PlayMode mode : VALUES) {
                if (mode.id.equals(id)) {
                    return mode;
                }
            }
        }
        return SEQUENCE;
    }

    /** 网络里用 byte 传 ordinal，服务端与客户端是同一个 jar，顺序一致；越界回落 {@link #SEQUENCE}。 */
    public static PlayMode byOrdinal(int ordinal) {
        return ordinal >= 0 && ordinal < VALUES.length ? VALUES[ordinal] : SEQUENCE;
    }
}
