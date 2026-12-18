package com.ginka.explainstone.net;


import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 服务端 → 客户端：**刚才那个包我拒收了**（id 23）。
 *
 * <p><b>为什么需要它</b>：客户端送来的动作包里凡是"不合格"的，若静默降级，代价是——
 * 名单超长当空列表（等于清空玩家的勾选）、条数超限悄悄截断、某个名字非法就只丢那一条。
 * 玩家看到的是"点了没反应""勾了不播""列表自己变空了"，日志里也没有一句对得上的话。
 * 这条包把"服务端拒收"变成一次明确的回答：服务端**一个字段都没改**，客户端弹一条聊天提示、
 * 日志留一行 WARN。
 *
 * <p><b>与 14（`UploadReply`）分开</b>：那条是上传会话的一问一答（带会话状态），语义与动作无关；
 * 硬塞进去会让上传的状态机多出一种"可能永远不来"的回话。
 *
 * <p>{@link #code} 是机器判定的部分，{@link #detail} 只用来填提示语的参数（数字或原始名字），
 * **语言中立**——文案在 lang 里，别把中文写进协议。判定逻辑不许读 detail。
 *
 * <p>**不带坐标**：客户端把"最近一次发出的操作目标"记在 {@code logic/RejectGate}，界面只认
 * 目标与当前方块一致的拒收（不为此改线格式、不动协议号）。
 */
public class PacketRejected implements IMessage {

    /** 包本身不完整 / 读不出字段（字节数不够、字符串长度越界）。 */
    public static final byte MALFORMED = 0;
    /** 动作号不在已定义的集合里（含已退役的 4）。 */
    public static final byte UNKNOWN_ACTION = 1;
    /** 名单文本超过 {@code TrackListPayload.MAX_TEXT_LENGTH}；detail = "实得/上限"。 */
    public static final byte TRACKS_TOO_LONG = 2;
    /** 名单条数超过上限；detail = "实得/上限"。 */
    public static final byte TRACKS_TOO_MANY = 3;
    /** 名单里有不合法的曲目名；detail = 该名字（已截断、已替换控制字符）。 */
    public static final byte TRACK_NAME_INVALID = 4;
    /**
     * 「提交并播放」带了空列表；detail = 实得条数（通常是 0）。
     *
     * <p>空列表在 {@code SET_TRACKS} 里是**合法**的（那就是"清空列表"），但对「提交并播放」
     * 等于"清空并播放"，没人想要这个结果。界面上按钮是灰的，这里是不信客户端的第二道。
     */
    public static final byte EMPTY_TRACKS = 5;

    /**
     * 服务端目录暂不可用（索引文件不见了 / 读不出来），写列表的动作一律不受理。
     *
     * <p>detail = {@code index-missing} 或 {@code unreadable}（只给日志看，文案里不出现）。
     * 这一条的意义是**当场说清楚**：目录不可用时界面能做的事本来就只有"等管理员"，
     * 静静收下会得到一堆"已不在目录"的死行，而且是写进存档的。
     */
    public static final byte CATALOG_UNAVAILABLE = 6;

    private byte code;
    private String detail = "";

    public PacketRejected() {
    }

    public PacketRejected(byte code, String detail) {
        this.code = code;
        this.detail = detail == null ? "" : detail;
    }

    public byte code() {
        return code;
    }

    public String detail() {
        return detail;
    }

    /** code → lang 键。未知 code（新服务端 + 旧客户端）退回通用提示，不静默。 */
    public static String messageKey(byte code) {
        switch (code) {
            case UNKNOWN_ACTION:
                return "msg.explainstone.reject.unknown_action";
            case TRACKS_TOO_LONG:
                return "msg.explainstone.reject.too_long";
            case TRACKS_TOO_MANY:
                return "msg.explainstone.reject.too_many";
            case TRACK_NAME_INVALID:
                return "msg.explainstone.reject.bad_name";
            case EMPTY_TRACKS:
                return "msg.explainstone.reject.empty_tracks";
            case CATALOG_UNAVAILABLE:
                return "msg.explainstone.reject.catalog_unavailable";
            case MALFORMED:
            default:
                return "msg.explainstone.reject.malformed";
        }
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        if (!buffer.isReadable(2)) {
            code = MALFORMED;
            detail = "";
            return;
        }
        code = buffer.readByte();
        try {
            detail = ByteBufUtils.readUTF8String(buffer);
        } catch (RuntimeException e) {
            // 连提示语都读不出来：照样弹出"包有问题"，别让客户端一声不响
            code = MALFORMED;
            detail = "";
        }
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeByte(code);
        ByteBufUtils.writeUTF8String(buffer, detail == null ? "" : detail);
    }
}
