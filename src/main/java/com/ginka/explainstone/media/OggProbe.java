package com.ginka.explainstone.media;

import java.io.File;

/**
 * 上传内容是不是真正的 Ogg（Vorbis / Opus）音频：**与投放口扫描、认领同一条判定**。
 *
 * <p>为什么需要它：玩家最常见的一种"传了没反应"是把 `.mp3` / `.flac` 改名成 `.ogg`。
 * 扩展名对了、大小对了、sha1 也是那份内容的 sha1，**一切都对，只有内容不是 ogg**。
 * 到了客户端解码那一步才失败，而失败发生在别人的机器上，还永远自愈不了
 * （文件名与 id 都是"对的"）。
 *
 * <p><b>口径</b>：委托 {@link OggCodec#detect(File)} 读前 8 KB，验第一个 Ogg 页的页结构
 * （页头 27 字节、段表、包边界）、首页 CRC，并认出里面的 Vorbis / Opus 标识头（Vorbis 的完整
 * 30 字节标识头由 {@link VorbisHeadInfo} 统一校验，OpusHead 的长度 / 版本 / 声道 / family 由
 * {@link OpusHeadInfo} 统一校验）。只查 `OggS` 四个字节是不够的：
 * 在魔数后面塞任意垃圾也能过，于是坏内容照样进共享曲库。投放口登记（{@code CatalogStore} 的登记链路）、
 * 认领（{@code adoptOne} / {@code AdoptRules}）都用同一条判定，上传不能比它们更宽。
 *
 * <p>两端共用：客户端在**上传前**据此提醒（但不阻断），服务端在**落盘前**据此拒收。
 * 服务端不信任客户端的结论，仍会自己再判一次。
 *
 * <p><b>三个入口，一条判据</b>：上传（服务端落盘前）、认领、投放口登记都在**内容进曲库之前**
 * 问一次这条判定。三处必须同宽：宽了一处，坏内容就从那个口进曲库，然后让每个客户端都白等一次。
 *
 * <p>本类只管**探测**（读得到没有、认得出没有）；"这份内容该不该进曲库"的处置口径在
 * {@code logic/AdmissionRules}（认得出 / 确定认不出 / 读不到判不了，三态由三处共用）。
 *
 * <p>纯 `java.io`，不引用 Minecraft，可直接单测。
 */
public final class OggProbe {

    private OggProbe() {
    }

    /**
     * @return 文件存在、且按 {@link OggCodec} 的页结构判定是 Vorbis / Opus 的 Ogg
     */
    public static boolean looksLikeOgg(File file) {
        return OggCodec.detect(file) != Codec.UNKNOWN;
    }

    /**
     * 这份内容**确定**不是可播音频吗：读到了，但按 {@link OggCodec} 的页结构判定认不出
     * Vorbis / Opus。
     *
     * <p>与 {@link #looksLikeOgg(File)} 是同一条判据的两个方向（一个是"是"、一个是"确定不是"），
     * 所以投放口登记、上传、认领三处口径一致：谁都不该把"认不出来的内容"放进共享曲库，
     * 让每个客户端都白等一次。
     *
     * <p><b>读不到文件不算"确定不是"</b>：磁盘抖动、杀软锁文件都会让一次读取失败，
     * 那时只能说"判不了"——把一份好歌踢出曲库的代价，远大于多留一个坏文件。
     * 所以这里只认"读到了、且确实认不出"这一种结论。
     */
    public static boolean notPlayable(OggCodec.Head head) {
        return head != null && head.readable && head.codec == Codec.UNKNOWN;
    }
}
