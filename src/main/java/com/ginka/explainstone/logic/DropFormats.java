package com.ginka.explainstone.logic;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 投放口**支持的格式**：`settings.json` 的 `dropFormats` 条目、以及"这个文件算不算格式错误"的判据。
 *
 * <p>为什么要有：投放口是文件系统，谁都能往里拷。名字不是 {@code .ogg} 的文件（说明、备份、
 * 误放的 mp3 / flac / wav、录像）只是被扫描静默跳过——管理员看到的是"我拷进去了，列表里没有"，
 * 而目录里那坨文件会一直占着投放口的总量。现在它们进 {@code rejected/}，日志里写清原因。
 *
 * <p><b>为什么还要有一份"本构建真的能收"的名单</b>：`dropFormats` 是给管理员写的配置，
 * 写成 {@code ["ogg","mp3"]} 也不会让本模组突然能播 mp3——那只会让 mp3 文件留在投放口里、
 * 被登记成一首谁也播不了的歌。所以配置里本构建不支持的格式**一律忽略**（由调用方记一行 WARN），
 * 实际生效的是 {@link #normalize} 的结果。
 *
 * <p><b>格式 = 扩展名</b>：判定只看文件名后缀（不分大小写、可带或不带点）。不读文件头——
 * 那个判据（是不是可解码的 Ogg）在别处有，且每个文件读一次头会把这个每 1–2 秒一轮的扫描变成
 * 磁盘 IO 风暴。名字后缀是"管理员写配置时看得见"的那一层，与配置条目的语义对得上。
 *
 * <p>纯逻辑，不碰磁盘、不引用 Minecraft，单测见 {@code DropFormatsTest}。
 */
public final class DropFormats {

    /** 默认（也是本构建唯一真正支持的）格式：`ogg` 容器（Vorbis / Opus 都在里面）。 */
    public static final String OGG = "ogg";

    /** 默认名单；配置缺失 / 为空 / 全是本构建不认识的格式时回落到它。 */
    public static final List<String> DEFAULTS = Collections.singletonList(OGG);

    /** 本构建能真正收进列表的格式。配置里出现的其它值一律忽略。 */
    private static final List<String> BUILD_SUPPORTED = DEFAULTS;

    private DropFormats() {
    }

    /**
     * 把配置里的名单收成**实际生效**的名单：去空白、转小写、去掉前导点、去重、丢掉本构建不支持的。
     *
     * <p>顺序按管理员写的来（日志里好对照），但**结果为空就回默认**——一个空名单等于"什么都不收"，
     * 那会把整个投放口清空，不是管理员想要的效果。
     */
    public static List<String> normalize(Collection<String> configured) {
        List<String> result = new ArrayList<String>();
        if (configured != null) {
            for (String raw : configured) {
                String format = normalizeOne(raw);
                if (format == null || result.contains(format)) {
                    continue;
                }
                if (!BUILD_SUPPORTED.contains(format)) {
                    continue;
                }
                result.add(format);
            }
        }
        return result.isEmpty() ? DEFAULTS : Collections.unmodifiableList(result);
    }

    /**
     * 配置里写了、但本构建不支持的格式（调用方据此记一行 WARN：不然管理员以为自己配生效了）。
     *
     * @return 去重后的"写了但没用"的格式名（已转小写、去点）；没有返回空表
     */
    public static List<String> ignored(Collection<String> configured) {
        List<String> ignored = new ArrayList<String>();
        if (configured == null) {
            return Collections.emptyList();
        }
        for (String raw : configured) {
            String format = normalizeOne(raw);
            if (format == null || BUILD_SUPPORTED.contains(format) || ignored.contains(format)) {
                continue;
            }
            ignored.add(format);
        }
        return Collections.unmodifiableList(ignored);
    }

    /** 本构建真的能收这个格式吗（配置写对了也没用，还是看这里）。 */
    public static boolean buildSupports(String format) {
        String normalized = normalizeOne(format);
        return normalized != null && BUILD_SUPPORTED.contains(normalized);
    }

    /**
     * 这个文件名符合名单里的某种格式吗。
     *
     * <p>{@code formats} 为空（配置写坏、调用方忘了 normalize）时按 {@link #DEFAULTS} 判——
     * 不能因为"名单是空的"就把整个投放口判成格式错误。
     */
    public static boolean accepts(String fileName, Collection<String> formats) {
        String extension = extensionOf(fileName);
        if (extension == null) {
            return false;
        }
        Collection<String> effective = formats == null || formats.isEmpty() ? DEFAULTS : formats;
        for (String format : effective) {
            String normalized = normalizeOne(format);
            if (extension.equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 文件名的扩展名（小写、不带点）；没有扩展名（最后一个点在最前或没有点）返回 {@code null}。
     *
     * <p>`.ogg`（只有扩展名的隐藏文件）**不算**——那不是一次正常的投放，交给"名字不合法"那条路。
     */
    public static String extensionOf(String fileName) {
        if (fileName == null) {
            return null;
        }
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot + 1 >= fileName.length()) {
            return null;
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 单个配置值的归一化：去空白、转小写、去掉前导点；空值返回 null。 */
    private static String normalizeOne(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        while (value.startsWith(".")) {
            value = value.substring(1);
        }
        return value.isEmpty() ? null : value;
    }
}
