package com.ginka.explainstone.logic;

import java.util.Locale;

import com.ginka.explainstone.media.TrackId;

/**
 * `/es server adopt` 的判据：`store/` 里的一个文件**能不能认领**。
 *
 * <p>只在一种情形下被用到：索引文件丢了、`store/` 里还留着实体。这时候没有任何条目能说明
 * "这份字节该叫什么名字、是不是该在这儿"——所以认领前先按最便宜的三条判一遍：
 * <ol>
 *   <li>**名字**必须是 `<sha1>.ogg`：`store/` 是内容寻址目录，名字就是 id。不按这个形状命名的
 *       文件（有人直接拷进来的 `周杰伦 - 晴天.mp3`）本来就不可能被发送路径认出来；</li>
 *   <li>**体积**必须大于 0：0 字节的实体发出去就是一次注定失败的超时；</li>
 *   <li>**页头**要能认出 Vorbis / Opus（判据由 {@link AdmissionRules} 给，结论有三态：
 *       {@code ACCEPT} / {@code REJECT} / {@code UNDECIDED}；读到 {@code UNDECIDED} 按
 *       {@code SKIP_UNREADABLE} 跳过，不删不认领，留待下一轮，不算合格也不算不合格）。</li>
 * </ol>
 *
 * <p><b>不校验内容哈希与文件名是否一致</b>：那要整读一遍文件，几百首就是几十 GB 的 IO，而这条
 * 命令是"盘已经出过事"之后的抢救，不是日常路径。代价写在 PLAN §4.8：认领的条目可能与内容不符，
 * 症状是"这首放出来是别的歌"，管理员发现后用 `/es server del` 下架、再把正确的拷进 `music/`。
 *
 * <p>纯逻辑（只看名字 / 体积 / 已判定的编码），单测见 `AdoptRulesTest`。
 */
public final class AdoptRules {

    /** 一个文件该被怎么处理。 */
    public enum Verdict {
        /** 合规：认领进列表。 */
        CLAIM,
        /** 名字不是 `<sha1>.ogg`：删（有人往 `store/` 里丢了别的东西）。 */
        DROP_NAME,
        /** 0 字节：删。 */
        DROP_EMPTY,
        /** 页头认不出 Vorbis / Opus：**确定**不合格，删。 */
        DROP_NOT_OGG,
        /**
         * 读不到这份文件：**判不了**，不是判不合格。
         *
         * <p>磁盘抖动、杀软锁文件都会让一次读取失败。这时候把它当"不是音频"删掉，
         * 删的就是用户自己的一份好歌——比多留一个坏文件糟得多。留着，下一轮再认领。
         */
        SKIP_UNREADABLE,
        /**
         * 正在写 / 正在传的中间文件：**别动**。
         *
         * <p>`<sha1>.ogg.ogg.copy`（实体名 + `.ogg.copy`）是实体复制的落点、`<sha1>.ogg.part` 是上传的落点——它们几秒后会
         * 被改名成正式实体并走正常登记，这时候删掉就是把一次正在进行的复制/上传打断。
         */
        SKIP_TEMP
    }

    private static final String OGG = ".ogg";
    private static final String COPY = ".ogg.copy";
    private static final String PART = ".ogg.part";
    /** `adopt` 改大小写时借用的中间名（见 {@code CatalogStore.RENAME_SUFFIX}）：也算"别动"。 */
    private static final String RENAME = ".ogg.rename";

    private AdoptRules() {
    }

    /**
     * 判一个 `store/` 里的文件名。
     *
     * @param fileName  `store/` 下的文件名（不是完整路径）
     * @param bytes     文件字节数；不是普通文件时传负数
     * @param decision  页头判据的结论（{@link AdmissionRules.Decision}）：认得出 / 确定认不出 / 读不到
     */
    public static Verdict check(String fileName, long bytes, AdmissionRules.Decision decision) {
        if (fileName == null || fileName.isEmpty()) {
            return Verdict.DROP_NAME;
        }
        if (isTemp(fileName)) {
            return Verdict.SKIP_TEMP;
        }
        if (idOf(fileName) == null) {
            return Verdict.DROP_NAME;
        }
        if (bytes <= 0L) {
            return Verdict.DROP_EMPTY;
        }
        if (decision == AdmissionRules.Decision.REJECT) {
            return Verdict.DROP_NOT_OGG;
        }
        if (decision != AdmissionRules.Decision.ACCEPT) {
            // 判不了（含 decision 传 null）：别动它
            return Verdict.SKIP_UNREADABLE;
        }
        return Verdict.CLAIM;
    }

    /** 正在写 / 正在传的中间文件（见 {@link Verdict#SKIP_TEMP}）。 */
    public static boolean isTemp(String fileName) {
        if (fileName == null) {
            return false;
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(COPY) || lower.endsWith(PART) || lower.endsWith(RENAME);
    }

    /**
     * `<sha1>.ogg` → id；不合这个形状返回 {@code null}。
     *
     * <p>大小写不敏感：Windows 上文件名可能被改成大写的十六进制，而 id 一律小写。
     */
    public static TrackId idOf(String fileName) {
        if (fileName == null) {
            return null;
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(OGG)) {
            return null;
        }
        String stem = lower.substring(0, lower.length() - OGG.length());
        return TrackId.parseOrNull(stem);
    }

    /** 日志里那个 `why=` 用的稳定词（**别翻译**：控制台编码不同，中文 grep 不到）。 */
    public static String reason(Verdict verdict) {
        switch (verdict) {
            case DROP_EMPTY:
                return "empty";
            case DROP_NOT_OGG:
                return "not-ogg";
            case SKIP_UNREADABLE:
                return "unreadable";
            case DROP_NAME:
                return "name";
            case SKIP_TEMP:
                return "temp";
            case CLAIM:
            default:
                return "claim";
        }
    }
}
