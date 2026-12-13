package com.ginka.explainstone.block;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

/**
 * 判定盒与**模型文件**必须一致。
 *
 * <p>两处都靠这一条守住：
 * <ul>
 *   <li>讲解石：五个变体共用几何母版 {@code models/block/speaker_base.json}，判定盒来自
 *       {@link SpeakerShape#singleBox(int)}。</li>
 *   <li>颂美铃：模型是 {@code models/block/songmelyn_block.json}，判定盒来自
 *       {@link SpeakerShape#wallBounds(int)}（改颂美铃的宽 / 高 / 贴墙深度时两者一起改，这里是那道闸）。</li>
 * </ul>
 *
 * <p>做法是把**资源文件**里所有 element 的 {@code from}/{@code to} 解析出来求并集，
 * 再与 {@code SpeakerShape} 的常量比对——"改了模型忘改判定"会在单测里直接红掉，
 * 不用等到游戏里看着框不对才发现。之前这两份拷贝（模型 elements 与 Java 常量）就是靠人工同步的。
 */
public class SpeakerModelConsistencyTest {

    /** 模型资源在主资源集里，测试运行时在 classpath 上。 */
    private static final String BASE_MODEL = "assets/explainstone/models/block/speaker_base.json";
    private static final String WALL_MODEL = "assets/explainstone/models/block/songmelyn_block.json";

    /** {@code "from": [a, b, c]} / {@code "to": [a, b, c]}，允许任意空白与小数。 */
    private static final Pattern FROM_TO = Pattern.compile(
        "\"(?:from|to)\"\\s*:\\s*\\[\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)\\s*\\]");

    @Test
    public void singleBoxMatchesTheBaseModelBoundingBox() throws IOException {
        assertBox("speaker_base", union(readResource(BASE_MODEL)), SpeakerShape.singleBox(0));
    }

    /** 母版必须真的含 17 个 element（一个都不多一个都不少），否则上面的解析没意义。 */
    @Test
    public void baseModelHasSeventeenElements() throws IOException {
        assertEquals(17, countElements(readResource(BASE_MODEL)));
    }

    @Test
    public void wallBoundsMatchesTheSongmelynModel() throws IOException {
        assertBox("songmelyn_block", union(readResource(WALL_MODEL)), SpeakerShape.wallBounds(0));
    }

    /** 颂美铃模型是三个 element（贴墙垫板 / 前面板 / 徽章）——与上游 1.21 的模型同构。 */
    @Test
    public void songmelynModelHasThreeElements() throws IOException {
        assertEquals(3, countElements(readResource(WALL_MODEL)));
    }

    /**
     * 比对口径：模型那边是 1/16 格，{@code SpeakerShape} 那边是「格」，故乘 16 后逐值比。
     *
     * @param box 长度 6，顺序 {@code minX, minY, minZ, maxX, maxY, maxZ}，单位「格」
     */
    private static void assertBox(String what, double[] union, double[] box) {
        String[] names = { "minX", "minY", "minZ", "maxX", "maxY", "maxZ" };
        for (int i = 0; i < 6; i++) {
            assertEquals(what + " 的 " + names[i] + "：模型与判定盒不一致", union[i], box[i] * 16.0, 1e-6);
        }
    }

    /** 所有 element 的 {@code from}/{@code to} 求并集，返回 1/16 格的 {@code minX..maxZ}。 */
    private static double[] union(String json) {
        double[] min = { Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE };
        double[] max = { -Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE };

        Matcher m = FROM_TO.matcher(json);
        while (m.find()) {
            for (int axis = 0; axis < 3; axis++) {
                // 每个 "from"/"to" 三个分量；并集的每一轴分别取更小 / 更大
                double v = Double.parseDouble(m.group(axis + 1));
                min[axis] = Math.min(min[axis], v);
                max[axis] = Math.max(max[axis], v);
            }
        }
        assertTrue("模型里一个 element 都没解析出来", min[0] != Double.MAX_VALUE);
        return new double[] { min[0], min[1], min[2], max[0], max[1], max[2] };
    }

    private static int countElements(String json) {
        Matcher m = Pattern.compile("\"from\"\\s*:").matcher(json);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    private static String readResource(String path) throws IOException {
        InputStream in = SpeakerModelConsistencyTest.class.getClassLoader().getResourceAsStream(path);
        // 找不到就当场失败：return null 的话，调用方拿 null 去 matcher() 只会抛 NPE，
        // 报错里只有一行 "NullPointerException"、没有路径，看着像解析逻辑坏了而不是资源没进 classpath。
        assertNotNull("测试 classpath 上找不到 " + path
            + "（processResources 是否漏掉了 src/main/resources？）", in);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), Charset.forName("UTF-8"));
        } finally {
            in.close();
        }
    }
}
