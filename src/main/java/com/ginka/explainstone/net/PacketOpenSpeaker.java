package com.ginka.explainstone.net;

import com.ginka.explainstone.util.Log;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 服务端 → 客户端：**这块方块允许你操作**（入口包，id 15）。
 *
 * <p>为什么由服务端发起（PLAN 4.7）：能改的是服务端数据，打开动作必须先过服务端的
 * 距离与方块类型校验。客户端自己判定等于把"能不能改这块方块"的决定权交给客户端。
 *
 * <p>**界面是"简单界面"**（现为两页：主界面看服务端目录、切播放/音量/范围/模式并进上传页；
 * 上传页管本机 `music/` 与本地重扫；界面类在 client/gui/SpeakerScreen 与 UploadScreen）。
 * 完整界面（三模式、候选池、子页面）不做，界面改进（U13）未排期。
 *
 * <p>id 15；id 1 是旧界面的同名包，**已退役、未复用**。
 *
 * <p><b>{@code source} 是必需字段</b>：入口来源目前只有右键方块（{@code BLOCK}）；手持物品
 * （{@code ITEM}）已随 U10 撤出，收到一律拒收。读不到就整包拒收——兜底只会把畸形包读成 {@code BLOCK}。
 * 服务端侧统一走 {@link #sendEntry}，拒收规则只写在那一处。
 */
public class PacketOpenSpeaker implements IMessage {

    private long pos;
    /** 入口来源，见 {@link Protocol#SOURCE_BLOCK}。必需字段（未知值一律拒收）。 */
    private byte source = Protocol.SOURCE_BLOCK;
    /** 解析阶段判定为畸形的原因；null = 正常。 */
    private String malformed;

    public PacketOpenSpeaker() {
    }

    public PacketOpenSpeaker(BlockPos pos) {
        this(pos, Protocol.SOURCE_BLOCK);
    }

    public PacketOpenSpeaker(BlockPos pos, byte source) {
        this.pos = pos.toLong();
        this.source = source;
    }

    public BlockPos pos() {
        return BlockPos.fromLong(pos);
    }


    public String malformed() {
        return malformed;
    }

    /**
     * 服务端唯一允许发入口包的地方。**拒收规则只有这一份**（PLAN §4.8 的「操作入口」）。
     *
     * <p>为什么要在发送前拦：{@code source} 表达入口来源；手持物品（U10）已撤出计划，
     * 此时放一个 {@code ITEM} 的入口出去，客户端会开出一个"看起来能用、其实后端起不到作用"的界面
     * ——宁可不开，并留一行日志。
     *
     * @return 是否真的把包发了出去
     */
    public static boolean sendEntry(EntityPlayerMP player, BlockPos pos, byte source) {
        if (!Protocol.isSourceImplemented(source)) {
            Log.warn("入口拒收 player=" + player.getName()
                + " pos=" + pos + " source=" + Protocol.nameOfSource(source)
                + " reason=source-not-implemented");
            player.sendMessage(new TextComponentTranslation("msg.explainstone.entry_disabled"));
            return false;
        }
        ModNetwork.sendTo(player, new PacketOpenSpeaker(pos, source));
        return true;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // pos(8) + source(1)。少了 source 就是畸形包（没有「按 BLOCK 兜底」这一说）
        if (buffer.readableBytes() < 9) {
            malformed = "字段不足（" + buffer.readableBytes() + " 字节）";
            return;
        }
        pos = buffer.readLong();
        source = buffer.readByte();
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeLong(pos);
        buffer.writeByte(source);
    }
}
