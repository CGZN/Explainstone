package com.ginka.explainstone.logic;

import java.io.File;

import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.OggCodec;
import com.ginka.explainstone.media.OggProbe;

/**
 * **准入判据**：一份内容能不能进曲库。投放口登记、上传落盘、认领三个入口共用这一条。
 *
 * <p><b>为什么要单独一个类</b>：探测本身早就是一条（{@code media/OggCodec}：读前 8 KB、验页结构
 * 与首页 CRC、认 Vorbis / Opus 标识头），但"探测结论怎么解释"一直散在各个调用点，各写各的：
 * 有的一律拒收，有的一律放行，认领那处甚至把"读不到"和"认不出"压成同一个值，于是
 * 一份只是被锁住的好歌会被当成垃圾删掉。判据与处置分开写、只有一处，是这件事不再分叉的前提。
 *
 * <p><b>三态，不是两态</b>：
 * <ul>
 *   <li>{@link Decision#ACCEPT}：认得出 Vorbis / Opus；</li>
 *   <li>{@link Decision#REJECT}：读到了，但按页结构认不出 —— <b>确定不合格</b>；</li>
 *   <li>{@link Decision#UNDECIDED}：读不到（文件不在 / 被锁 / 读不动）—— <b>判不了</b>，
 *       不能据此说它不是音频（磁盘抖动、杀软锁文件都会这样，一次读盘失败就把好歌踢出曲库，
 *       代价远大于多留一个坏文件）。</li>
 * </ul>
 *
 * <p><b>三个入口各自只声明一件事</b>：遇到 {@link Decision#UNDECIDED} 怎么办。
 * 这确实是场景差异，允许不同，但必须显式写出来（见各自调用点的注释）：
 * 投放口登记放行（不替人删文件）、上传落盘拒收（那是我们自己在写的残片，读不到就是异常）、
 * 认领跳过（读不到不是判不合格，别删用户的实体）。
 *
 * <p>纯逻辑，不引用 Minecraft，可直接单测（见 {@code AdmissionRulesTest}）。
 */
public final class AdmissionRules {

    /** 一份内容的准入结论。 */
    public enum Decision {
        /** 认得出 Vorbis / Opus：可进曲库。 */
        ACCEPT,
        /** 读到了，但认不出 Vorbis / Opus：确定不合格。 */
        REJECT,
        /** 读不到：判不了，不下结论。 */
        UNDECIDED
    }

    private AdmissionRules() {
    }

    /**
     * 按一次页头探测的结论判准入。
     *
     * @param head 探测结论；{@code null} 当作"判不了"
     */
    public static Decision decide(OggCodec.Head head) {
        if (head == null || !head.readable) {
            return Decision.UNDECIDED;
        }
        // "读到了、确实认不出" = 确定不合格（media/OggProbe 那一处的口径）
        return OggProbe.notPlayable(head) ? Decision.REJECT : Decision.ACCEPT;
    }

    /** 探一份文件并判准入：一次调用读完前 8 KB 并给结论。 */
    public static Decision probe(File file) {
        return decide(OggCodec.probe(file));
    }

    /**
     * 日志里的 {@code why=}（ASCII 稳定词，不翻译：控制台编码不同，中文 grep 不到）。
     */
    public static String reason(Decision decision) {
        if (decision == null) {
            return "unreadable";
        }
        switch (decision) {
            case ACCEPT:
                return "audio";
            case REJECT:
                return "not-ogg";
            case UNDECIDED:
            default:
                return "unreadable";
        }
    }

    /** 这个编码是不是"认得出"（{@link Codec#UNKNOWN} = 认不出）。给只想问编码的调用点用。 */
    public static boolean isAudio(Codec codec) {
        return codec != null && codec != Codec.UNKNOWN;
    }
}