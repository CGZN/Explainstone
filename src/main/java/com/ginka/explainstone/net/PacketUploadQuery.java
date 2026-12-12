package com.ginka.explainstone.net;

import com.ginka.explainstone.media.TrackId;

import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 客户端 → 服务端：**"我要传这份内容，收不收？"**（id 9，上传的第一步）。
 *
 * <p>为什么先问一句再传：一首 32MB 的歌传一遍要十几秒。服务端这边可能因为"已经有了"
 * "名字被占了""你配额满了"根本不会收——不问就传，等于让玩家白等半分钟再被告知失败。
 *
 * <p>三个字段全是客户端自报的：{@code id} 是客户端算出的 sha1，{@code name} 是它想用的名字，
 * {@code totalBytes} 是文件大小。**一个都不能直接信**：id 与大小在服务端复算（决策 U），
 * 名字要过 {@code TrackNames.sanitize}。这里只是"申请"，不是"事实"。
 */
public class PacketUploadQuery implements IMessage {

    private String id = "";
    private String name = "";
    private long totalBytes;
    /**
     * 客户端已经问过玩家"这首服务端删过，还传吗"，玩家说"传"。
     *
     * <p>必需字段：没有"老客户端没这一个字节"的兜底。
     */
    private boolean confirmed;
    /**
     * 这一次询问的**关联标识**：服务端把它原样放进 {@link PacketUploadReply} 回来，客户端据此判断
     * "这句回话是不是在说我现在这一首"。
     *
     * <p><b>为什么要有</b>：回执原先没有任何关联字段，客户端只判"通道里有没有任务"。
     * 于是 A 在等服务端受理时压过 10 秒被判超时、队列在同一 tick 接上 B 之后，A 的迟到回执会被
     * 当成 B 的：{@code DONE} 把 B 记成"传成功"（一片都没发），{@code NAME_TAKEN} / {@code TOO_LARGE}
     * 直接把 B 判死并显示 A 的理由。服务端会话是按玩家开的、超时 30 秒，迟到回执在结构上是常态。
     *
     * <p><b>取值从 1 起</b>，0 表示"还没分配"。它是**必需字段**：同代内两端都读得出；缺它或读不满
     * 就是畸形包，{@code fromBytes} 整份丢弃（不猜、不补默认值），由客户端超时后重问——
     * 补一个默认值反而会让迟到回执错配到下一首上。
     */
    private int token;
    /** 解析阶段判定为畸形的原因；null = 正常。 */
    private String malformed;

    public PacketUploadQuery() {
    }

    /** 老写法：未确认（服务端会按删除账本拦一次），也没有关联标识。 */
    public PacketUploadQuery(TrackId id, String name, long totalBytes) {
        this(id, name, totalBytes, false, 0);
    }

    public PacketUploadQuery(TrackId id, String name, long totalBytes, boolean confirmed) {
        this(id, name, totalBytes, confirmed, 0);
    }

    public PacketUploadQuery(TrackId id, String name, long totalBytes, boolean confirmed, int token) {
        this.id = id == null ? "" : id.hex();
        this.name = name == null ? "" : name;
        this.totalBytes = totalBytes;
        this.confirmed = confirmed;
        this.token = token;
    }

    /** 解析后的 id；形状不合法返回 null。 */
    public TrackId trackId() {
        return TrackId.parseOrNull(id);
    }

    public String rawId() {
        return id;
    }

    public String trackName() {
        return name;
    }

    public long totalBytes() {
        return totalBytes;
    }

    /** 玩家是否已确认"删过也要传"。 */
    public boolean confirmed() {
        return confirmed;
    }

    /** 这条询问的关联标识；0 = 发这条包的对端不认这个字段（老客户端）。 */
    public int token() {
        return token;
    }

    /** 畸形原因；{@code null} = 正常。畸形包由服务端入口丢掉并记一行 WARN。 */
    public String malformed() {
        return malformed;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // 全部字段都是必需的：读不全就整包拒收（在 Netty 线程上抛异常 = 让玩家断线）。
        // 整段放在一个 try 里：两个字符串是变长的，先读掉它们之后剩下多少字节算不准
        try {
            id = ByteBufUtils.readUTF8String(buffer);
            name = ByteBufUtils.readUTF8String(buffer);
            if (!buffer.isReadable(8)) {
                throw new IndexOutOfBoundsException("totalBytes 字段缺失");
            }
            totalBytes = buffer.readLong();
            // confirmed 与 token 都是必需字段：读不全就整包拒收——兜底只会把畸形包读成
            // "没确认、无关联"
            if (!buffer.isReadable(1)) {
                throw new IndexOutOfBoundsException("confirmed 字段缺失");
            }
            confirmed = buffer.readBoolean();
            if (!buffer.isReadable(4)) {
                throw new IndexOutOfBoundsException("token 字段缺失");
            }
            token = buffer.readInt();
        } catch (RuntimeException e) {
            malformed = "询问读不全（" + buffer.readableBytes() + " 字节余量）";
        }
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        ByteBufUtils.writeUTF8String(buffer, id);
        ByteBufUtils.writeUTF8String(buffer, name);
        buffer.writeLong(totalBytes);
        buffer.writeBoolean(confirmed);
        buffer.writeInt(token);
    }
}
