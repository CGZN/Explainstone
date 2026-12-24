package com.ginka.explainstone.logic;

import java.util.Locale;

/**
 * 音频文件名的校验与归一化。
 *
 * <p><b>为什么单独成一个类</b>：这是唯一一处"外部输入直接参与拼路径"的地方，写错就是路径穿越；
 * 同时它又是纯函数，可以脱离 Minecraft 单测（见 {@code src/test}）。
 *
 * <p><b>为什么用黑名单而不是 ASCII 白名单</b>：白名单（{@code a-z A-Z 0-9 space . _ - ( ) [ ] ' + , &}）
 * 会让中文、日文、带重音的曲名被 {@code sanitize} 静默返回 null——玩家勾了这首，服务端把它
 * 丢掉，表现为"勾了不播、也不报错"。这里用黑名单：只挡真正危险的东西。
 *
 * <p>被挡的四类，各自对应一种真实风险：
 * <ul>
 *   <li>路径分隔符与 {@code ..}：逃出 {@code config/explainstone/music/}</li>
 *   <li>冒号：Windows 下 {@code a:b.ogg} 会被解释成 NTFS 备用数据流</li>
 *   <li>控制字符：曲目名以 {@code \n} 分隔打包上传，控制字符会破坏协议</li>
 *   <li>{@code §}（Minecraft 格式码）：曲名会原样进界面 / 聊天 / 日志，必须挡住染色与格式注入</li>
 *   <li>Windows 保留设备名（{@code CON} / {@code PRN} / {@code AUX} / {@code NUL} / {@code COM1}–{@code COM9} /
 *       {@code LPT1}–{@code LPT9}，可带任意扩展名、不分大小写，另含上标数字 {@code COM¹/²/³}、{@code LPT¹/²/³}
 *       与 {@code CONIN$} / {@code CONOUT$} / {@code CLOCK$}）：Windows 上以这种名字开文件会落到设备上而不是
 *       普通文件，文件既建不出来也读不出来——放任它进列表，表现就是"能添加、永远播不了"。在扫描、上传与
 *       列表校验时就挡掉，比进去之后再报播放失败干净</li>
 * </ul>
 * 另外 Windows 文件名本身不允许的 {@code * ? " < > |} 也一并挡掉，免得"能存进去却建不出文件"。
 */
public final class TrackNames {

    /** 文件名长度上限，同时兜住 NBT 与网络包。 */
    public static final int MAX_LENGTH = 128;

    /**
     * 名字按 UTF-8 最坏情况的字节上限（128 个 BMP 字符 × 3 字节/字符）。
     *
     * <p>网络包的长度前缀按它封顶，避免先用超长字节串分配内存再被名字校验丢掉。
     */
    public static final int MAX_UTF8_BYTES = MAX_LENGTH * 3;

    private static final String FORBIDDEN = "/\\:*?\"<>|";
    private static final String OGG = ".ogg";
    /** Minecraft 格式码前缀（§）：曲名 / 操作者会进界面与聊天，放任它会被染色或伪造格式。 */
    private static final char FORMAT_CODE = 0xA7;

    /** Windows 保留设备名（不带扩展名的基名，比较时已转大写）。 */
    private static final String[] RESERVED_DEVICE_NAMES = {
        "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$", "CLOCK$"
    };

    /** Windows 把上标 ¹²³ 也当作 COM / LPT 的编号（U+00B9 / U+00B2 / U+00B3）。 */
    private static final char SUPERSCRIPT_ONE = '\u00B9';
    private static final char SUPERSCRIPT_TWO = '\u00B2';
    private static final char SUPERSCRIPT_THREE = '\u00B3';

    private TrackNames() {
    }

    /**
     * 这个文件名是不是 Windows 保留设备名（含带扩展名的写法，如 {@code CON.ogg}）。
     *
     * <p>单独的纯函数供校验与日志原因共用。取**第一个点之前**的基名（设备名后的扩展名会被 Windows
     * 忽略，{@code NUL.tar.gz} 同样等价于 {@code NUL}），并去掉基名末尾的空格与点：Windows 解析
     * 设备名时也会把 {@code CON .ogg} 的尾部空格吃掉。
     */
    public static boolean isReservedDeviceName(String fileName) {
        if (fileName == null) {
            return false;
        }
        int dot = fileName.indexOf('.');
        String stem = dot < 0 ? fileName : fileName.substring(0, dot);
        int end = stem.length();
        while (end > 0 && (stem.charAt(end - 1) == ' ' || stem.charAt(end - 1) == '.')) {
            end--;
        }
        String upper = stem.substring(0, end).toUpperCase(Locale.ROOT);
        if (upper.isEmpty()) {
            return false;
        }
        for (String reserved : RESERVED_DEVICE_NAMES) {
            if (upper.equals(reserved)) {
                return true;
            }
        }
        if (upper.length() == 4 && (upper.startsWith("COM") || upper.startsWith("LPT"))) {
            char last = upper.charAt(3);
            return (last >= '1' && last <= '9')
                || last == SUPERSCRIPT_ONE || last == SUPERSCRIPT_TWO || last == SUPERSCRIPT_THREE;
        }
        return false;
    }

    /**
     * 展示用文本（操作者等）：去掉控制字符与 {@code §} 格式码，截到 {@link #MAX_LENGTH}；
     * {@code null} 返回空串。只用于显示，不参与文件寻址（G9-I7）。
     */
    public static String displaySafe(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), MAX_LENGTH));
        for (int i = 0; i < raw.length() && out.length() < MAX_LENGTH; i++) {
            char c = raw.charAt(i);
            if (c == FORMAT_CODE || c < 0x20 || c == 0x7F) {
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    /**
     * 校验并归一化：只允许单层文件名，必须 {@code .ogg} 结尾。
     *
     * @return 合法的文件名（已 trim）；不合法返回 null，调用方按"不存在"处理
     */
    public static String sanitize(String name) {
        if (name == null) {
            return null;
        }
        String trimmed = name.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_LENGTH) {
            return null;
        }
        // 只允许单层文件名：分隔符与 .. 一律拒绝，避免被拼成目录外的路径
        if (trimmed.contains("..")) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == FORMAT_CODE || c < 0x20 || c == 0x7F || FORBIDDEN.indexOf(c) >= 0) {
                return null;
            }
        }
        if (!trimmed.toLowerCase(Locale.ROOT).endsWith(OGG)) {
            return null;
        }
        // Windows 保留设备名带任何扩展名都仍指向设备（CON.ogg 等价于 CON），不是普通文件
        if (isReservedDeviceName(trimmed)) {
            return null;
        }
        return trimmed;
    }
}
