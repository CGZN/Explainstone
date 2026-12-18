package com.ginka.explainstone.audio.openal;

import com.ginka.explainstone.media.OggDuration;

/**
 * 直接在字节上走 Ogg 页链，只为回答一个问题：**这条流的最后一页 granulepos 是多少**。
 *
 * <p>实现已收归 {@link OggDuration#lastGranuleOf(byte[])}：服务端时长解析、回退整文件扫描与客户端
 * {@code OpusPcmSource} 的曲末裁剪共用同一条解析入口，避免"登记算不出、播放端能算出"两套口径。
 * 这里保留包级入口给既有单测与调用点，只做委托。
 */
final class OggPages {

    private OggPages() {
    }

    /**
     * 末页的 granulepos（样本数，按 48k 计）。这是**总样本数**，不是时长。
     *
     * @return 找不到有效的末页时返回 {@code -1}
     */
    static long lastGranule(byte[] data) {
        return OggDuration.lastGranuleOf(data);
    }
}
