package com.ginka.explainstone.testutil;

import java.io.File;
import java.net.URISyntaxException;
import java.net.URL;

/**
 * 解码类测试用的**真实音频样本**：默认取仓库里 6.5 秒、自生成（440 Hz 正弦）的微小夹具，
 * 可选地用环境变量指向任意真实文件。
 *
 * <p>策略（附录 G.6 的"11 个默认跳过用例"收口）：
 * <ul>
 *   <li>默认套件**不再跳过**真实解码路径：{@code src/test/resources/audio/sample-vorbis.ogg}
 *       （12.9 KB，libvorbis 低码率）与 {@code sample-opus.ogg}（5.8 KB，libopus 8 kbps）都够小，
 *       能直接进仓库；两者都比"等外部文件"更可重复，且覆盖了"头解析 → 整段解码 → 时长"整条链。</li>
 *   <li>仍保留环境变量 {@code EXPLAINSTONE_TEST_OGG} / {@code EXPLAINSTONE_TEST_OPUS}：设了就用
 *       外部文件（本机验证特定曲目时用），没设才回落到内置夹具。</li>
 *   <li>夹具是用 ffmpeg 生成的正弦波（无版权素材）：<br>
 *       {@code ffmpeg -f lavfi -i "sine=frequency=440:sample_rate=44100:duration=6.5" -c:a libvorbis -q:a 0 -ac 1 sample-vorbis.ogg}<br>
 *       {@code ffmpeg -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=6.5" -c:a libopus -b:a 8k -ac 1 -application audio sample-opus.ogg}</li>
 *   <li>过幅 Vorbis 夹具 {@code sample-vorbis-over.ogg}（过幅路径：固定余量 + 软限幅 + 真峰值）由
 *       {@code sample-vorbis.ogg} 重编码生成：<br>
 *       {@code ffmpeg -i sample-vorbis.ogg -af "volume=27dB" -c:a libvorbis -q:a 6 -y sample-vorbis-over.ogg}<br>
 *       真峰值约 2.9（>1），环境变量 {@code EXPLAINSTONE_TEST_VORBIS_OVER} 可指向外部过幅文件。</li>
 * </ul>
 */
public final class TestAudioSamples {

    public static final String ENV_VORBIS = "EXPLAINSTONE_TEST_OGG";
    public static final String ENV_OPUS = "EXPLAINSTONE_TEST_OPUS";
    public static final String ENV_VORBIS_OVER = "EXPLAINSTONE_TEST_VORBIS_OVER";

    /** 内置 Opus 夹具的实际时长（ffprobe：6.5065 秒，取整到毫秒附近的整数毫秒值，容差 100 ms）。 */
    public static final long BUNDLED_OPUS_MS = 6506L;
    /** 内置 Vorbis 夹具的实际时长（ffprobe：6.500 秒）。 */
    public static final long BUNDLED_VORBIS_MS = 6500L;
    /** 内置过幅 Vorbis 夹具的实际时长（由同一 6.5 秒源重编码，ffprobe：6.500 秒）。 */
    public static final long BUNDLED_VORBIS_OVER_MS = 6500L;

    private TestAudioSamples() {
    }

    /** Vorbis 样本：环境变量优先，否则内置夹具。 */
    public static File vorbis() {
        return sample(ENV_VORBIS, "/audio/sample-vorbis.ogg");
    }

    /** Opus 样本：环境变量优先，否则内置夹具。 */
    public static File opus() {
        return sample(ENV_OPUS, "/audio/sample-opus.ogg");
    }

    /** 过幅 Vorbis 样本（真峰值 >1）：环境变量优先，否则内置夹具。 */
    public static File vorbisOver() {
        return sample(ENV_VORBIS_OVER, "/audio/sample-vorbis-over.ogg");
    }

    /** 这一项是不是由环境变量指定的外部文件（判定"没有外部基准时长"时用）。 */
    public static boolean isExternal(String env) {
        String path = System.getenv(env);
        return path != null && !path.isEmpty();
    }

    private static File sample(String env, String resource) {
        String path = System.getenv(env);
        if (path != null && !path.isEmpty()) {
            File file = new File(path);
            if (!file.isFile()) {
                throw new AssertionError(env + " 指向的文件不存在：" + path);
            }
            return file;
        }
        URL url = TestAudioSamples.class.getResource(resource);
        if (url == null) {
            throw new AssertionError("测试类路径缺少音频夹具 " + resource);
        }
        try {
            return new File(url.toURI());
        } catch (URISyntaxException e) {
            throw new AssertionError("夹具 URL 无法转成文件路径：" + url, e);
        }
    }
}
