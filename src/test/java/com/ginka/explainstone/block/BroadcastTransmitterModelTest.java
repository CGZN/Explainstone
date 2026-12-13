package com.ginka.explainstone.block;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.Charset;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

/**
 * 装饰用的两个小件（6.1.0 从上游搬来）只靠资源成立，所以这里把资源本身钉住。
 *
 * <p>它们没有方块实体、没有界面、没有红石（见 {@link BroadcastTransmitterBlock} 的类注释），
 * Java 侧几乎没得测；会出错的只有资源四件事：
 *
 * <ol>
 *   <li>blockstate 的变体与 {@code facing} 四个朝向一一对应，且 {@code y} 旋转次序对
 *       （北 0 / 东 90 / 南 180 / 西 270）——错一个，模型就朝着错的方向；</li>
 *   <li>blockstate 里**不许**再出现 {@code broadcasting}——那是上游"正在广播"的状态位，
 *       本模组没有广播功能，多一个永远 false 的属性只会让人以为它有用；</li>
 *   <li>模型所有 element 的并集必须是**整格**（0–16 三轴）——Java 侧没覆写任何 shape 方法，
 *       全靠这一条让碰撞与选中框覆盖整格；哪天模型改窄了，这里先红；</li>
 *   <li>模型与物品模型引用到的贴图必须真的在 jar 里，名字与 1.12.2 的目录（{@code textures/blocks}、
 *       {@code textures/items}）一致——路径写错不会崩，只是紫黑格，游戏里很难一眼看出是哪张；</li>
 *   <li>blockstate 的 {@code model} 值不带 {@code block/} 前缀（1.12.2 会自动拼一次，写了两遍就找不到模型），
 *       且纯物品在 {@code ModelRegistryHandler} 里挂上了 {@code inventory} 模型——两条都是 6.1.1 修过的
 *       "紫黑格"来源，一个只在放置后出现、一个只在物品栏里出现。</li>
 * </ol>
 */
public class BroadcastTransmitterModelTest {

    private static final String BLOCKSTATE = "assets/explainstone/blockstates/broadcast_transmitter.json";
    private static final String BLOCK_MODEL = "assets/explainstone/models/block/broadcast_transmitter.json";
    private static final String BLOCK_ITEM_MODEL = "assets/explainstone/models/item/broadcast_transmitter.json";
    private static final String TRUMPET_ITEM_MODEL = "assets/explainstone/models/item/trumpet.json";

    private static final Pattern FROM_TO = Pattern.compile(
        "\"(?:from|to)\"\\s*:\\s*\\[\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)\\s*,\\s*(-?[0-9.]+)\\s*\\]");

    /** 引用本模组 {@code textures/blocks/} 下贴图的写法。 */
    private static final Pattern BLOCK_TEXTURE = Pattern.compile("\"explainstone:blocks/([a-z0-9_]+)\"");

    /** blockstate 里的模型引用。 */
    private static final Pattern STATE_MODEL = Pattern.compile("\"model\"\\s*:\\s*\"([^\"]+)\"");

    /** 客户端模型注册的源码（{@code 工作目录 = 工程根}，与 {@code arch/ImportRulesTest} 同一套约定）。 */
    private static final File MODEL_REGISTRY =
        new File("src/main/java/com/ginka/explainstone/client/ModelRegistryHandler.java");

    /** 纯物品注册表。 */
    private static final File MOD_ITEMS = new File("src/main/java/com/ginka/explainstone/ModItems.java");

    @Test
    public void blockstateHasOnlyFacing() throws IOException {
        String json = readResource(BLOCKSTATE);
        assertFalse("blockstate 里不该再有 broadcasting：本模组没有广播功能", json.contains("broadcasting"));
        for (String facing : new String[] { "north", "east", "south", "west" }) {
            assertTrue("blockstate 缺 facing=" + facing, json.contains("\"facing=" + facing + "\""));
        }
        assertEquals("blockstate 的变体数变了（只该有四个朝向）", 4, count(json, "\"model\""));
    }

    /** 朝向 → 模型 {@code y} 旋转：北 0 / 东 90 / 南 180 / 西 270，与讲解石同一套次序。 */
    @Test
    public void facingRotationsMatchTheModel() throws IOException {
        String json = readResource(BLOCKSTATE);
        String[] facings = { "north", "east", "south", "west" };
        int[] rotations = { 0, 90, 180, 270 };
        for (int i = 0; i < facings.length; i++) {
            String chunk = variantChunk(json, facings[i]);
            if (rotations[i] == 0) {
                assertFalse("facing=north 不该带 y 旋转", chunk.contains("\"y\""));
            } else {
                assertTrue("facing=" + facings[i] + " 的 y 应为 " + rotations[i] + "，实际片段：" + chunk,
                    chunk.contains("\"y\": " + rotations[i]));
            }
        }
    }

    /** 模型并集必须是整格：Java 侧不覆写 shape，碰撞与选中框就是默认的整格。 */
    @Test
    public void modelUnionIsTheWholeCube() throws IOException {
        String json = readResource(BLOCK_MODEL);
        double[] min = { Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE };
        double[] max = { -Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE };
        Matcher m = FROM_TO.matcher(json);
        while (m.find()) {
            for (int axis = 0; axis < 3; axis++) {
                double v = Double.parseDouble(m.group(axis + 1));
                min[axis] = Math.min(min[axis], v);
                max[axis] = Math.max(max[axis], v);
            }
        }
        assertTrue("模型里一个 element 都没解析出来", min[0] != Double.MAX_VALUE);
        String[] names = { "minX", "minY", "minZ" };
        for (int axis = 0; axis < 3; axis++) {
            assertEquals("模型并集不是整格：" + names[axis], 0.0, min[axis], 1e-6);
            assertEquals("模型并集不是整格：" + names[axis].replace("min", "max"), 16.0, max[axis], 1e-6);
        }
    }

    @Test
    public void everyReferencedBlockTextureExists() throws IOException {
        String json = readResource(BLOCK_MODEL);
        Matcher m = BLOCK_TEXTURE.matcher(json);
        int seen = 0;
        while (m.find()) {
            String name = m.group(1);
            assertNotNull("模型引用了不存在的贴图：" + name,
                BroadcastTransmitterModelTest.class.getClassLoader()
                    .getResourceAsStream("assets/explainstone/textures/blocks/" + name + ".png"));
            seen++;
        }
        assertTrue("模型里一张本模组贴图都没引用到", seen > 0);
    }

    /** 方块物品模型必须指回方块模型，否则创造栏里是个紫黑方块。 */
    @Test
    public void blockItemModelPointsAtTheBlockModel() throws IOException {
        String json = readResource(BLOCK_ITEM_MODEL);
        assertTrue("方块物品模型应指回 explainstone:block/broadcast_transmitter，实际：" + json,
            json.contains("\"explainstone:block/broadcast_transmitter\""));
    }

    /** 特朗谱是纯物品：{@code item/generated} + 一张 16×16，路径在 1.12.2 的 {@code textures/items}。 */
    @Test
    public void trumpetItemModelUsesAnExistingTexture() throws IOException {
        String json = readResource(TRUMPET_ITEM_MODEL);
        assertTrue("特朗谱应走 item/generated，实际：" + json, json.contains("\"item/generated\""));
        assertTrue("特朗谱的 layer0 应为 explainstone:items/trumpet，实际：" + json,
            json.contains("\"explainstone:items/trumpet\""));
        assertNotNull("贴图不在 jar 里：assets/explainstone/textures/items/trumpet.png",
            BroadcastTransmitterModelTest.class.getClassLoader()
                .getResourceAsStream("assets/explainstone/textures/items/trumpet.png"));
    }

    /**
     * blockstate 里的 {@code model} **不许**自己带 {@code block/} 前缀。
     *
     * <p>1.12.2 的 {@code Variant.Deserializer} 会无条件把路径改写成 {@code "block/" + path}，
     * 所以 {@code "explainstone:block/broadcast_transmitter"} 实际去找
     * {@code models/block/block/broadcast_transmitter.json}——找不到就换整块紫黑模型
     * （{@code FileNotFoundException}，只在 {@code debug.log} 里有一行）。6.1.1 修的就是这个：
     * 放下来是紫黑方块，而物品栏反而是好的（物品走 {@code models/item/}，不经过这条改写）。
     */
    @Test
    public void blockstateModelPathsCarryNoBlockPrefix() throws IOException {
        String json = readResource(BLOCKSTATE);
        Matcher m = STATE_MODEL.matcher(json);
        int seen = 0;
        while (m.find()) {
            String model = m.group(1);
            seen++;
            assertFalse("blockstate 的 model 不该写 block/ 前缀（会被再拼一次变成 models/block/block/…）：" + model,
                model.contains(":block/") || model.startsWith("block/"));
        }
        assertTrue("blockstate 里一个 model 都没解析出来", seen > 0);
    }

    /**
     * 纯物品也必须挂上 {@code inventory} 模型。
     *
     * <p>这条读源码文本，不加载类：{@code ModelRegistryHandler} 是客户端类，单测 JVM 里没有 Forge。
     * 6.1.1 的 bug 是"注册表里加了 {@code trumpet}，模型注册只遍历了方块表"，游戏里表现为
     * 物品栏一格紫黑——不崩、不报错，只靠人眼发现，所以钉在这里：模型注册必须遍历
     * {@code ModItems.allItems()}，而 {@code ModItems} 必须真的有这张表。
     */
    @Test
    public void everyModItemGetsAnInventoryModel() throws IOException {
        String registry = readSource(MODEL_REGISTRY);
        assertTrue("模型注册没有遍历 ModItems.allItems()，纯物品会拿不到 inventory 模型"
                + "（物品栏里是紫黑格）：" + MODEL_REGISTRY,
            registry.contains("ModItems.allItems()"));
        assertTrue("registerInventoryModel 应该对物品走同一个 ModelResourceLocation(…, \"inventory\")："
                + MODEL_REGISTRY, registry.contains("\"inventory\""));

        String items = readSource(MOD_ITEMS);
        assertTrue("ModItems 没有 allItems()：模型注册无法遍历纯物品", items.contains("public static List<Item> allItems()"));
        assertTrue("ModItems 里的物品没有进 ITEMS 表（加了字段却没 add，模型注册就漏掉它）",
            items.contains("ITEMS.add("));
    }

    /** 从某个 {@code "facing=xxx"} 开始，取到下一个 {@code "facing=} 之前的那一段。 */
    private static String variantChunk(String json, String facing) {
        int start = json.indexOf("\"facing=" + facing + "\"");
        assertTrue("找不到 facing=" + facing, start >= 0);
        int next = json.indexOf("\"facing=", start + 1);
        return next < 0 ? json.substring(start) : json.substring(start, next);
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        int i = haystack.indexOf(needle);
        while (i >= 0) {
            n++;
            i = haystack.indexOf(needle, i + 1);
        }
        return n;
    }

    private static String readResource(String path) throws IOException {
        InputStream in = BroadcastTransmitterModelTest.class.getClassLoader().getResourceAsStream(path);
        assertNotNull("测试 classpath 上找不到 " + path, in);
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

    /** 读一份源码文本（工作目录是工程根）。 */
    private static String readSource(File file) throws IOException {
        assertTrue("找不到源码文件（工作目录是 " + new File(".").getAbsolutePath() + "）：" + file,
            file.isFile());
        Reader reader = new InputStreamReader(new FileInputStream(file), Charset.forName("UTF-8"));
        try {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = reader.read(buf)) > 0) {
                sb.append(buf, 0, n);
            }
            return sb.toString();
        } finally {
            reader.close();
        }
    }
}
