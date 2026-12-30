package com.ginka.explainstone.client;

import com.ginka.explainstone.net.PacketServerHello;
import com.ginka.explainstone.net.Protocol;
import com.ginka.explainstone.util.Log;

import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 客户端手上的"我在这个服里算什么"。
 *
 * <p>只有三样：协议版本、权限等级、会话 id。**不参与任何权限判断**——界面据此决定
 * "管理员区画不画"，真正的拦截在服务端。把这个类当成一块缓存，别让它长出业务逻辑，
 * 否则迟早有人拿它当"客户端认为自己是 OP 就可以"。
 *
 * <p>生命周期跟着连接走：{@link #reset()} 在离开世界时调用（见 {@code ClientSetup} 的 tick），
 * 不清掉的话换服之后会带着上一个服的身份——单人存档里自己是 OP，进了别人的服还显示是 OP。
 */
@SideOnly(Side.CLIENT)
public final class ClientSession {

    /** 一次连接的握手身份：四个字段同生命周期，一起写入、一起清空。 */
    private static final class State {
        int protocolVersion;
        int opLevel;
        int sessionId = Protocol.SESSION_NONE;
        /** 收到过 ServerHello 没有。没收到时界面按"什么都不知道"处理（不画管理员区）。 */
        boolean known;

        void reset() {
            known = false;
            protocolVersion = 0;
            opLevel = 0;
            sessionId = Protocol.SESSION_NONE;
        }
    }

    private static final State STATE = new State();

    private ClientSession() {
    }

    public static void accept(PacketServerHello message) {
        STATE.protocolVersion = message.protocolVersion();
        STATE.opLevel = message.opLevel();
        STATE.sessionId = message.sessionId();
        STATE.known = true;
        Log.info("服务端握手 protocol=" + STATE.protocolVersion
            + " op=" + STATE.opLevel + " session="
            + STATE.sessionId);
        // 不协商"服务端会不会 27/28"：门槛是 [6.2.2,7.0.0)，能连上的对端一定认识这两条包。
        // 所以握手一成就要一份删除账本
        DeletedMirror.request(true);
    }

    public static void reset() {
        STATE.reset();
    }

    /** 收到过握手包没有。 */
    public static boolean isKnown() {
        return STATE.known;
    }

    public static int protocolVersion() {
        return STATE.protocolVersion;
    }

    public static int opLevel() {
        return STATE.opLevel;
    }

    public static int sessionId() {
        return STATE.sessionId;
    }

    /** 服务端说这个玩家是管理员（{@code opLevel >= 2}）。**只有单测在读**：界面不按它画管理员区，
     *  `/es server` 每次都由服务端现查；留着只为排障时确认"服务端认为我是不是 OP"。 */
    public static boolean isOp() {
        return STATE.known && STATE.opLevel >= 2;
    }

}
