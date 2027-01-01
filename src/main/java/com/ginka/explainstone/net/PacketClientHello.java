package com.ginka.explainstone.net;

import com.ginka.explainstone.media.Capability;
import com.ginka.explainstone.media.CatalogFilter;
import com.ginka.explainstone.server.CatalogStore;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.MessageKey;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 客户端 → 服务端：**我进来了，这是我的协议版本**（id 3）。
 *
 * <p>为什么需要它：单向的 {@code ServerHello}（登录时服务端主动发）拿不到"对面是谁"，
 * 服务端就没法判断该不该提醒"你俩版本不一样"。两端各报一次，握手才是双向的。
 *
 * <p><b>跨代联机在登录阶段就被 FML 拒掉</b>（{@code acceptableRemoteVersions = [6.2.2,7.0.0)}）：
 * 读不懂新目录包的客户端硬放进来只会得到"列表空了"这种查不出原因的状态。同一代内协议号仍然只在
 * 线格式变化时才 +1，握手这里只负责报差异，不做拦截。
 *
 * <p><b>字段都是必需的</b>：没有"读不到就当默认"的兜底——留着只会掩盖畸形包。
 * 读不全 → 整包丢掉 + 一行 WARN，见 {@link #malformed()}。
 */
public class PacketClientHello implements IMessage {

    private int protocolVersion;
    private String modVersion;
    /** 能力位（见 {@link Capability}）；必需字段。 */
    private int capabilities = Capability.NONE;
    /** 解析阶段判定为畸形的原因；null = 正常。畸形包由入口丢掉。 */
    private String malformed;

    public PacketClientHello() {
    }

    public PacketClientHello(int protocolVersion, String modVersion) {
        this(protocolVersion, modVersion, Capability.CURRENT_CLIENT);
    }

    public PacketClientHello(int protocolVersion, String modVersion, int capabilities) {
        this.protocolVersion = protocolVersion;
        this.modVersion = modVersion == null ? "" : modVersion;
        this.capabilities = capabilities;
    }

    public int protocolVersion() {
        return protocolVersion;
    }

    public String modVersion() {
        return modVersion;
    }

    public int capabilities() {
        return capabilities;
    }

    public String malformed() {
        return malformed;
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // 协议号(4) + 版本串(varint 长度 1–5 字节 + 正文) + 能力位(4)，空串时最小 9 字节。
        // 后两段都是必需的：读不满就别往 Netty 线程上抛
        if (buffer.readableBytes() < 9) {
            malformed = "字段不足（" + buffer.readableBytes() + " 字节）";
            return;
        }
        protocolVersion = buffer.readInt();
        try {
            modVersion = cleanVersion(ByteBufUtils.readUTF8String(buffer));
        } catch (RuntimeException e) {
            malformed = "版本串读不出来";
            return;
        }
        if (!buffer.isReadable(4)) {
            malformed = "能力位缺失";
            return;
        }
        capabilities = buffer.readInt();
    }

    /**
     * 版本串只该是 {@code 5.2.5} 这种东西：截到 64 字符、丢掉控制字符与 {@code §}（0xA7）。
     *
     * <p>它会被原样写进日志与"版本不一致"的聊天提示：换行能伪造日志行，{@code §} 能染色聊天。
     * 门槛挡的是 mod 版本，挡不住有人在版本串里塞东西（AUD-N-3：0xA7 与 {@code TrackNames.displaySafe}
     * 同一口径一并过滤）。
     */
    private static String cleanVersion(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder cleaned = new StringBuilder(Math.min(raw.length(), 64));
        for (int i = 0; i < raw.length() && cleaned.length() < 64; i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != 0x7F && c != 0xA7) {
                cleaned.append(c);
            }
        }
        return cleaned.toString();
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeInt(protocolVersion);
        ByteBufUtils.writeUTF8String(buffer, modVersion == null ? "" : modVersion);
        buffer.writeInt(capabilities);
    }

    /**
     * 入口（{@code server.ServerPackets} 已切到服务端主线程后调用）。
     *
     * <p>只做三件事：记一行"谁、什么协议、会什么"；看不出 Opus 时记一行"藏了几首"；
     * 协议号不一致时提醒玩家。**不拦截**——玩家通常只更新了一侧，断开他会以为是网络问题。
     */
    public static void apply(EntityPlayerMP player, PacketClientHello message) {
        if (message.malformed() != null) {
            // 读不全就拒收：这条包本该带齐版本与能力位，缺了说明对面不是同一代或包被截断
            Log.warn("client hello 畸形 player=" + player.getName() + " why=" + message.malformed());
            return;
        }
        int capabilities = message.capabilities();
        Log.debug("client hello player=" + player.getName()
            + " protocol=" + message.protocolVersion()
            + " caps=" + Capability.describe(capabilities));
        // 不在这里发"你看不到 N 首"的聊天提示：FML 的版本门槛（`acceptableRemoteVersions`）
        // 已经把读不懂新包的客户端挡在登录之前。留一条日志就够了。
        if (!Capability.hasOpus(capabilities)) {
            CatalogStore.requestEnsureScannedAsync();
            int hidden = CatalogFilter.opusCount(CatalogStore.entries());
            Log.debug("client without opus cap player=" + player.getName()
                + " caps=" + Capability.describe(capabilities) + " hidden=" + hidden);
        }
        if (Protocol.isCompatible(message.protocolVersion())) {
            return;
        }
        // 版本不一致：只说明，不拦截
        Log.warn("协议版本不一致 player=" + player.getName()
            + " client=" + message.protocolVersion() + " server=" + Protocol.PROTOCOL_VERSION
            + " clientMod=" + message.modVersion());
        player.sendMessage(new TextComponentTranslation(
            MessageKey.of(player, "msg.explainstone.version_mismatch"),
            String.valueOf(message.protocolVersion()),
            String.valueOf(Protocol.PROTOCOL_VERSION),
            message.modVersion()));
    }
}
