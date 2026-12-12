package com.ginka.explainstone.util;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import com.ginka.explainstone.Explainstone;

import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.network.handshake.NetworkDispatcher;

/**
 * 服务端发出去的聊天文案：给键名补上 {@code .sp} / {@code .mp}，让客户端取到这一侧的说法。
 *
 * <p><b>为什么服务端要管这个</b>：{@code TextComponentTranslation} 是客户端渲染时才查 lang，
 * 键名一旦发出就改不了。而"这条话该说服务端还是本机"对服务端自己是已知的——集成服务端
 * （单人存档，含「对局域网开放」）说本机，专用服说服务端——所以由服务端定后缀，
 * 判据与客户端 {@code GuiText.isSingleplayer()} 是同一件事。
 *
 * <p><b>为什么还要查键在不在</b>：两侧说法相同的文案在 lang 里只有兜底键，{@code .sp} 只在
 * 「单人确实要说另一句」时才写。于是同一个键在有的版本有后缀、有的没有，发出去却不存在的话，
 * 客户端会把 {@code msg.explainstone.admin.deleted.sp} 这样的键名原样打在聊天里。
 * 所以发之前先查一遍 mod 自带的 lang（两种语言的键集合由 {@code LangCoverageTest} 钉住一致），
 * 没有就发兜底键——那句话本来就在，只是不分单人 / 多人。
 *
 * <p><b>为什么要看客户端版本</b>：这些后缀键是 4.4.2 才有的。4.3.x 的客户端能连上 4.4.x 的服
 * （FML 门槛是 {@code [4.0.0,5.0.0)}），但它的 lang 里没有 {@code .sp} / {@code .mp}，
 * 收到带后缀的键会把键名原样打出来。所以先问 FML 记下的对端 mod 版本：够新才加后缀，
 * 问不出来（控制台、命令方块、握手还没完成）也一律发原键——老键一直在 lang 里当兜底。
 */
public final class MessageKey {

    /** 第一条带 {@code .sp} / {@code .mp} 的界面文案出现在 4.4.0；聊天这批是 4.4.2 补齐的。 */
    private static final int[] VARIANTS_SINCE = {4, 4, 2};

    /** {@link #keys()} 的缓存；{@code null} 表示还没读过。 */
    private static volatile Set<String> KEYS;

    private MessageKey() {
    }

    /** 这条消息发给 {@code sender} 时该用哪个键。非玩家（控制台、命令方块）恒为原键。 */
    public static String of(ICommandSender sender, String key) {
        if (!(sender instanceof EntityPlayerMP)) {
            return key;
        }
        if (!knowsVariants((EntityPlayerMP) sender)) {
            return key;
        }
        String suffixed = key + suffix();
        return hasKey(suffixed) ? suffixed : key;
    }

    /** 这条带后缀的文案在 lang 里到底有没有。查不到就发兜底键，绝不发一个可能不存在的键。 */
    static boolean hasKey(String key) {
        return keys().contains(key);
    }

    /**
     * mod 自带的 lang 里有哪些键。
     *
     * <p>只认 {@code en_us.lang}：两种语言的键集合必须完全一样，这条由 {@code LangCoverageTest} 钉着，
     * 所以拿一份就够。读不出来时返回空集——宁可少加后缀（说法退成通用那句），也不发裸键。
     */
    static Set<String> keys() {
        Set<String> cached = KEYS;
        if (cached == null) {
            cached = readKeys();
            KEYS = cached;
        }
        return cached;
    }

    private static Set<String> readKeys() {
        // 客户端线程与服务端线程都可能先到；不需要严格串行，最坏是各读一遍
        InputStream in = Explainstone.class.getResourceAsStream("/assets/explainstone/lang/en_us.lang");
        if (in == null) {
            return Collections.emptySet();
        }
        Set<String> out = new HashSet<String>();
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                        continue;
                    }
                    int eq = trimmed.indexOf('=');
                    if (eq > 0) {
                        out.add(trimmed.substring(0, eq).trim());
                    }
                }
            } finally {
                reader.close();
            }
        } catch (IOException e) {
            return Collections.emptySet();
        }
        return Collections.unmodifiableSet(out);
    }

    /** 这局该补哪个后缀：专用服算多人，集成服务端（单人存档）算单人。 */
    public static String suffix() {
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        boolean dedicated = server != null && server.isDedicatedServer();
        return dedicated ? ".mp" : ".sp";
    }

    static boolean knowsVariants(EntityPlayerMP player) {
        String version = modVersion(player);
        return version != null && atLeast(version, VARIANTS_SINCE);
    }

    /** FML 握手时记下的对端 mod 版本；拿不到就是 {@code null}，调用方按"不认识后缀"处理。 */
    static String modVersion(EntityPlayerMP player) {
        try {
            NetworkDispatcher dispatcher = NetworkDispatcher.get(player.connection.netManager);
            if (dispatcher == null) {
                return null;
            }
            Map<String, String> mods = dispatcher.getModList();
            return mods == null ? null : mods.get(Explainstone.MODID);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * {@code "4.4.2"} 是不是不小于 {@code {4,4,2}}。
     *
     * <p>只比前几段数字：版本串里可能带 {@code -beta} 之类的后缀，也可能只有两段。
     * 段数不够时缺的按 0 算（{@code "4.4"} 等于 {@code 4.4.0}）。
     */
    static boolean atLeast(String version, int[] wanted) {
        String[] parts = version.split("\\.");
        for (int i = 0; i < wanted.length; i++) {
            int got = i < parts.length ? leadingInt(parts[i]) : 0;
            if (got != wanted[i]) {
                return got > wanted[i];
            }
        }
        return true;
    }

    private static int leadingInt(String part) {
        int end = 0;
        while (end < part.length() && Character.isDigit(part.charAt(end))) {
            end++;
        }
        if (end == 0) {
            return 0;
        }
        try {
            return Integer.parseInt(part.substring(0, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
