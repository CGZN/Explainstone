package com.ginka.explainstone.net;

/**
 * 协议层的公共常量。**不引用任何 Minecraft 类型**，所以能被单测直接覆盖。
 *
 * <p>为什么要单独一个类：协议版本、会话 id、入口来源这三样东西散落在各个包里迟早会漂移
 * ——服务端按 1 判断、客户端按 2 判断这种错，症状是"能连上但什么都不对"。这里只放常量与
 * 纯函数，不放任何收发逻辑。
 *
 * <p><b>版本号怎么用</b>：只在握手包里出现（{@link PacketClientHello} / {@link PacketServerHello}）。
 * 由它判定的"差异"只打日志、不主动断开——真正跨代联机在更早一步就被 FML 的
 * {@code acceptableRemoteVersions}（当前 {@code [6.2.2,7.0.0)}）拒掉，根本到不了这里。
 * <p>但**同一个 FML 版本区间不等于同协议号**：线格式一变协议号就 +1，区间内不同小版本的字段未必都读得出。
 * 这里不做"能连上就一定能读"的假设——各包自己的 {@code malformed} 兜底（必需字段读不全就整份丢弃）+ 这一行日志
 * 才是那道防线。
 */
public final class Protocol {

    /**
     * 当前协议版本。
     *
     * <p>改动判据：**线格式变了**才 +1（删字段、改单位、改枚举含义、新增必需字段）。
     *
     * <p><b>4</b>：现行格式（FML 门槛 {@code [6.2.2,7.0.0)}）。没有"追加字段 + 读不到就取默认"
     * 的兜底：{@code PacketServerHello} 三个 int（没有能力位），
     * {@code PacketSpeakerState} 的 {@code serverTick / anchorTick / operator}、
     * {@code PacketUploadQuery} 的 {@code confirmed / token}、{@code PacketUploadReply} 的 {@code token}、
     * {@code PacketCatalogDigest} 的 {@code codec}、{@code PacketOpenSpeaker} 的 {@code source}
     * 都是必需字段。收掉兜底就是线格式变更，所以协议号必须动。
     */
    public static final int PROTOCOL_VERSION = 4;

    /** 没有全局会话：状态跟着方块走（当前唯一形态）。 */
    public static final int SESSION_NONE = 0;
    /** 入口来源：右键方块。 */
    public static final byte SOURCE_BLOCK = 0;

    private Protocol() {
    }

    /** 客户端与自己的协议版本是否一致。 */
    public static boolean isCompatible(int version) {
        return version == PROTOCOL_VERSION;
    }

    /**
     * 这个入口来源现在能不能用。
     *
     * <p>只有 {@link #SOURCE_BLOCK} 算实现过，其余（含历史上留给手持物品的 {@code 1}）**一律拒收**
     * ——留一条「能收但收下什么都不做」的路，等于留一个「伪造来源」的洞。
     * 真要加客户端入口，改这一个方法即可。
     */
    public static boolean isSourceImplemented(byte source) {
        return source == SOURCE_BLOCK;
    }

    /** 日志用的可读名字；未知值也给出确定字符串，别让日志里出现 "null"。 */
    public static String nameOfSource(byte source) {
        if (source == SOURCE_BLOCK) {
            return "BLOCK";
        }
        return "UNKNOWN(" + source + ")";
    }
}
