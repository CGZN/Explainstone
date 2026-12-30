package com.ginka.explainstone.logic;

import java.util.Locale;

/**
 * 本地音频索引的**服务器作用域键**（决策 DO / AU）：索引按服务器分账时，用哪个字符串做账本键。
 *
 * <p>键只由「是不是本地游戏」与「远端地址 + 端口」决定：**不用** {@code sessionId}（每次登录都会变）、
 * 不用 {@code serverName}（展示名可以重名或改名）、也不用玩家 UUID（删除账本与曲目目录都是服务器级的）。
 * 同一台服务器换了写法的地址（大小写、尾点、IPv6 方括号）必须归到同一份账本；不同端口是不同服务器。
 *
 * <p>拿不到可用地址时返回 {@code null}，由调用方禁用自动上传与关系写入——**宁可不记，也不能猜一个键把
 * 两台服务器的结论混在一起**。
 *
 * <p>纯函数，不引用任何 Minecraft 类型；客户端从 {@code ServerData} 取地址与端口后调用 {@link #remote}。
 */
public final class LocalServerKey {

    /** 单人 / 本地游戏固定作用域。 */
    public static final String LOCAL = "local";

    /** 远端作用域前缀，后接 {@code <host>/<port>}。 */
    public static final String REMOTE_PREFIX = "mp/";

    /** 服务端默认端口：{@code ServerData.serverPort} 为 0 时按它算。 */
    public static final int DEFAULT_PORT = 25565;

    /** 主机名（归一化后）长度上限，与 DNS 名称上限一致。 */
    public static final int MAX_HOST_CHARS = 255;

    private LocalServerKey() {
    }

    /** 单人 / 本地游戏的作用域键。 */
    public static String local() {
        return LOCAL;
    }

    /**
     * 远端服务器作用域键：{@code mp/<host>/<port>}。
     *
     * <p>归一化顺序：去首尾空白 → 去首尾方括号（IPv6）→ 再去首尾空白 → 转小写 → 去末尾点。
     * 端口为 0 时按 {@link #DEFAULT_PORT}；其余越界值返回 {@code null}。
     *
     * @return 合法作用域键；地址或端口不可用时返回 {@code null}
     */
    public static String remote(String host, int port) {
        if (host == null) {
            return null;
        }
        String normalized = host.trim();
        if (normalized.length() >= 2 && normalized.charAt(0) == '['
            && normalized.charAt(normalized.length() - 1) == ']') {
            normalized = normalized.substring(1, normalized.length() - 1).trim();
        }
        normalized = normalized.toLowerCase(Locale.ROOT);
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty() || normalized.length() > MAX_HOST_CHARS) {
            return null;
        }
        int actualPort = port == 0 ? DEFAULT_PORT : port;
        if (actualPort < 1 || actualPort > 65535) {
            return null;
        }
        return REMOTE_PREFIX + normalized + "/" + actualPort;
    }

    /** 这个键是不是本地游戏作用域。 */
    public static boolean isLocal(String key) {
        return LOCAL.equals(key);
    }
}
