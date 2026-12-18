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
 * 在魔数后面塞任意垃圾也能过，于是坏内容照样进共享曲库。投放口登记（{@code CatalogStore.register}）、
 * 认领（{@code adoptOne} / {@code AdoptRules}）都用同一条判定，上传不能比它们更宽。
 *
 * <p>两端共用：客户端在**上传前**据此提醒（但不阻断），服务端在**落盘前**据此拒收。
 * 服务端不信任客户端的结论，仍会自己再判一次。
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
}
