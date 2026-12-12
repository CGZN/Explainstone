package com.ginka.explainstone.net;

import io.netty.buffer.ByteBuf;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 服务端 → 客户端：**你是谁、你算不算管理员、这段时间的状态归谁管**（id 4）。
 *
 * <p>三样东西，一个不多：
 * <ul>
 *   <li>{@code protocolVersion}：服务端的协议版本，与 {@link PacketClientHello} 对得上才算同代；</li>
 *   <li>{@code opLevel}：0–4 的权限等级，{@code >= 2} 算 OP（与 {@code canUseCommand(2, …)} 同口径）；</li>
 *   <li>{@code sessionId}：恒为 {@link Protocol#SESSION_NONE}（状态跟着方块走）。字段留着是为了线格式
 *       不退化——删掉它就要升协议号，收益抵不上。</li>
 * </ul>
 *
 * <p><b>没有"服务端能力位"这第四个 int</b>：它的唯一作用本是让客户端判断"能不能发 id 28
 * （要删除账本）"。门槛是 {@code [5.0.0,6.0.0)}，每个能连上的对端都认识 27/28，
 * 这个协商没有存在的理由（决策 BZ）。
 *
 * <p>客户端<b>不做任何权限判断</b>：OP 位只用来决定界面里"管理员区"要不要画出来。真正拦人的
 * 永远是服务端——见 PLAN §4.8「操作入口」。
 */
public class PacketServerHello implements IMessage {

    private int protocolVersion;
    private int opLevel;
    private int sessionId;

    public PacketServerHello() {
    }

    public PacketServerHello(int protocolVersion, int opLevel, int sessionId) {
        this.protocolVersion = protocolVersion;
        this.opLevel = clampLevel(opLevel);
        this.sessionId = sessionId;
    }

    public int protocolVersion() {
        return protocolVersion;
    }

    public int opLevel() {
        return opLevel;
    }

    public int sessionId() {
        return sessionId;
    }

    /** OP 的判据与命令层一致：等级 2（{@code canUseCommand(2, …)}）及以上。 */
    public boolean isOp() {
        return opLevel >= 2;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // 三个 int 一个都不能少。读不全时留一份"什么都不知道"的值：客户端据此不画管理员区，
        // 也不会误发包（比在 Netty 线程上抛异常把玩家踢下线好）
        if (buffer.readableBytes() < 12) {
            protocolVersion = 0;
            opLevel = 0;
            sessionId = Protocol.SESSION_NONE;
            return;
        }
        protocolVersion = buffer.readInt();
        opLevel = clampLevel(buffer.readInt());
        sessionId = buffer.readInt();
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(protocolVersion);
        buffer.writeInt(opLevel);
        buffer.writeInt(sessionId);
    }

    /** 等级只有 0–4；坏包给的怪值一律夹回 0，避免"负数等级也算 OP"这类荒唐判定。 */
    private static int clampLevel(int level) {
        if (level < 0) {
            return 0;
        }
        return Math.min(level, 4);
    }
}
