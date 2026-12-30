package com.ginka.explainstone.net;


import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

import com.ginka.explainstone.logic.UploadReplyTable;

/**
 * 服务端 → 客户端：对上传的**唯一一句回话**（id 14）。
 *
 * <p>为什么要有这个方向：{@code UploadQuery} 之后客户端的每一个动作都取决于服务端的裁决
 * （收 / 已有 / 名字被占 / 超配额）。用聊天栏回话做不到"让客户端停止等待并把状态清干净"，
 * 用包才是一问一答。9/10/11 三个号按规划全是 C→S，所以另开 14。
 *
 * <p>{@link #code} 是机器判定的部分，{@link #text()} 与 {@link #firstNumber()}/{@link #secondNumber()} 只是给
 * 提示语填参数的自由文本与数字——**判定逻辑不许读 text**，否则两个端会被一句文案绑死。
 */
public class PacketUploadReply implements IMessage {

    /** 可以开始传片了。 */
    public static final byte ACCEPT = UploadReplyTable.ACCEPT;
    /** 收尾成功，列表里已经有这条。 */
    public static final byte DONE = UploadReplyTable.DONE;
    /** 服务端已经有同样内容、同样名字：不重复收。 */
    public static final byte DUPLICATE = UploadReplyTable.DUPLICATE;
    /** 服务端已有同样内容、但名字是 text：**不自动改名**（改名会让别人引用它的方块变缺失）。 */
    public static final byte DUPLICATE_OTHER_NAME = UploadReplyTable.DUPLICATE_OTHER_NAME;
    /** 名字已被另一份内容占用（text = 那个条目的 id 前 8 位）。 */
    public static final byte NAME_TAKEN = UploadReplyTable.NAME_TAKEN;
    /** 单文件超过上限（a = 上限字节）。 */
    public static final byte TOO_LARGE = UploadReplyTable.TOO_LARGE;
    /** 空文件。 */
    public static final byte EMPTY = UploadReplyTable.EMPTY;
    /** 个人总量超配额（a = 已用 + 本次，b = 上限）。 */
    public static final byte QUOTA_BYTES = UploadReplyTable.QUOTA_BYTES;
    /** 个人曲目数到顶（a = 已有数量，b = 上限）。 */
    public static final byte QUOTA_TRACKS = UploadReplyTable.QUOTA_TRACKS;
    /** 名字不合法（含路径分隔符、不是 .ogg）。 */
    public static final byte BAD_NAME = UploadReplyTable.BAD_NAME;
    /** 收齐了但摘要对不上（内容被改过 / 传输错位）。 */
    public static final byte HASH_MISMATCH = UploadReplyTable.HASH_MISMATCH;
    /** 客户端说收尾，但服务端收到的字节数不够（a = 已收，b = 应有）。 */
    public static final byte SHORT = UploadReplyTable.SHORT;
    /** 没有这个会话（超时、被新上传顶掉、服务端没收到 Query）。 */
    public static final byte NO_SESSION = UploadReplyTable.NO_SESSION;
    /** 服务端写盘失败。 */
    public static final byte IO_ERROR = UploadReplyTable.IO_ERROR;
    /** 其它中止（text = 原因，只进日志与提示）。 */
    public static final byte ABORTED = UploadReplyTable.ABORTED;
    /**
     * 名字像 `.ogg`、内容不是真正的 Ogg：收齐后按页结构判定认不出 Vorbis / Opus
     * （{@code OggCodec.detect} 返回 UNKNOWN，与投放口 / 认领同一口径）。
     *
     * <p>为什么要这一道：服务端不解码音频（专用服不一定有 JOrbis），但**读第一页页头是免费的**。
     * 少了它，把一个 `.mp3` 改成 `.ogg`（或在 `OggS` 后面塞垃圾）就能进列表，之后每个客户端都在
     * 解码时失败——而失败发生在别人机器上，且永远自愈不了（文件名与 sha1 都是"对的"）。
     */
    public static final byte NOT_OGG = UploadReplyTable.NOT_OGG;
    /**
     * 这份内容在**删除账本**里，客户端还没确认（text = 服务端记的名字）。
     *
     * <p>不是拒绝：客户端问过玩家之后，带着 {@code confirmed} 重发同一条 Query 就会被受理
     * （那时服务端会把它当作"重新登记"，抹掉账本那一条并记一条 {@code reregistered}）。
     *
     * <p>**老客户端**收到这个码会落到 {@code default} 分支，读成 {@code ABORTED} 并显示
     * "服务端中止了上传：&lt;名字&gt;"——语义偏了，但不会崩、也不会悄悄复活。
     */
    public static final byte NEED_CONFIRM = UploadReplyTable.NEED_CONFIRM;
    /**
     * 服务端的**曲库**满了（`settings.json` 的 `storeLimitBytes`）：a = 已用 + 本次，b = 上限。
     *
     * <p>与 {@link #QUOTA_BYTES}（"你自己的配额满了"）分开：两种处置完全不同——前者要找管理员，
     * 后者自己删几首就行。旧客户端收到不认识的 code 会落到通用"已中止"，不会崩。
     */
    public static final byte STORE_FULL = UploadReplyTable.STORE_FULL;

    private byte code;
    private String text = "";
    private long firstNumber;
    private long secondNumber;
    /**
     * 关联标识：**原样搬回**{@link PacketUploadQuery#token()}（询问阶段）或这次会话的标识（收片之后）。
     *
     * <p><b>0 表示"还没分配到"</b>（拒绝发生在会话建立之前时，服务端仍把询问里的 token 原样带回）。
     * 它是**必需字段**：缺了就是畸形包，{@code fromBytes} 整份丢弃。
     *
     * <p>为什么要一路带到**收片之后**：会话是按玩家开的、超时 30 秒，而客户端自己 10 秒就判超时
     * 并接上下一首——`DONE` / `SHORT` / `NAME_TAKEN` 这类迟到的回话必须能分清"说的是哪一次上传"。
     */
    private int token;
    /** 解析阶段判定为畸形的原因；null = 正常。 */
    private String malformed;

    public PacketUploadReply() {
    }

    public PacketUploadReply(byte code) {
        this.code = code;
    }

    public PacketUploadReply(byte code, String text) {
        this.code = code;
        this.text = text == null ? "" : text;
    }

    public PacketUploadReply(byte code, long firstNumber, long secondNumber) {
        this.code = code;
        this.firstNumber = firstNumber;
        this.secondNumber = secondNumber;
    }

    public PacketUploadReply(byte code, String text, long firstNumber, long secondNumber) {
        this.code = code;
        this.text = text == null ? "" : text;
        this.firstNumber = firstNumber;
        this.secondNumber = secondNumber;
    }

    public byte code() {
        return code;
    }

    public String text() {
        return text;
    }

    public long firstNumber() {
        return firstNumber;
    }

    public long secondNumber() {
        return secondNumber;
    }

    /** 关联标识（见字段注释）；0 = 服务端没有在追踪这次上传。 */
    public int token() {
        return token;
    }

    /** 畸形原因；{@code null} = 正常。畸形包由客户端入口丢掉并记一行 WARN。 */
    public String malformed() {
        return malformed;
    }

    /**
     * 发送前由服务端填上，把这个回执绑到某一次上传上。
     *
     * <p>留在 setter 而不是构造函数里：22 个回执各有自己的构造参数，把 token 塞进每个构造函数
     * 只会让"这句回话属于谁"更难一眼看出（调用点就在 {@code UploadStore.send} 一处）。
     */
    public PacketUploadReply token(int token) {
        this.token = token;
        return this;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // code(1) + text(4+n) + two longs(16) + token(4)。一个字节都不能少：
        // 兜底留着只会把畸形包读成"无关联"
        try {
            code = buffer.readByte();
            text = ByteBufUtils.readUTF8String(buffer);
            firstNumber = buffer.readLong();
            secondNumber = buffer.readLong();
            if (!buffer.isReadable(4)) {
                throw new IndexOutOfBoundsException("token 字段缺失");
            }
            token = buffer.readInt();
        } catch (RuntimeException e) {
            malformed = "回执读不全";
        }
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeByte(code);
        ByteBufUtils.writeUTF8String(buffer, text);
        buffer.writeLong(firstNumber);
        buffer.writeLong(secondNumber);
        buffer.writeInt(token);
    }
}
