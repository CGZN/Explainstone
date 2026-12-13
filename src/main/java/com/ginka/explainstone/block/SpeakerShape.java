package com.ginka.explainstone.block;

/**
 * 讲解石的外形（按朝向），只给一个盒子。
 *
 * <p><b>纯算术，不引用任何 Minecraft 类型</b>，这样能用普通单测锁住数据与旋转方向——
 * 四个朝向里只要有一个转反了，游戏里就是"贴边点不到、隔着空气被挡住"，很难靠肉眼发现。
 *
 * <p><b>讲解石只有一种外形</b>：一个能包住整个方块的**最小六面体**
 * （每个面与某个坐标平面平行、每条棱与某个坐标轴平行）。
 * 五个讲解石变体（石头 / 圆石 / 花岗岩 / 闪长岩 / 安山岩）现在**共用同一套几何**
 * （母版 {@code models/block/speaker_base.json}），只在贴图上不同，所以判定也共用这一份盒子。
 *
 * <p>台阶档（旧模型的四层数据）不保留：对应的模型已经不存在，留着就是一份
 * "改了模型也不同步"的常量副本。
 *
 * <p>数值来自 {@code models/block/speaker_base.json} 的 17 个 element 求并集，
 * 见 {@link #SINGLE_NORTH}。
 *
 * <p>朝北时正面的格栅在 z 小的那一侧。其余三个朝向按 {@code blockstate} 里 {@code y: 90/180/270}
 * 的同一方向（自上而下看顺时针）推出：{@code (x, z) → (1 - z, x)}。
 *
 * <p><b>朝向 → 圈数要用 {@link #quarterTurns(String)}，不能用 {@code EnumFacing#getHorizontalIndex()}</b>：
 * 后者的次序是「南 0、西 1、北 2、东 3」（1.7 时代为了方块 metadata 留下来的老约定，见 1.12.2
 * {@code EnumFacing} 的构造参数），而模型按 {@code blockstate} 转的是「北 0、东 1、南 2、西 3」。
 * 拿它当下标的话，四个朝向整体错位——朝北被当成 180°，框看着往后退了一截。
 */
public final class SpeakerShape {

    /**
     * 讲解石朝北时的**最小包围六面体**，单位 1/16 格。
     *
     * <p>取法：把 {@code models/block/speaker_base.json} 里 17 个 element 的
     * {@code from}/{@code to} 求并集，得到 {@code x 3–13、y 0–12、z 4–13}。
     * 这组数与上游 {@code StoneSpeaker} 的 {@code SHAPE_NORTH}
     * （{@code Shapes.box(3/16, 0, 4/16, 13/16, 12/16, 13/16)}）**逐值一致**，所以不用再手调。
     *
     * <p>注意 z 下界是 4 而不是 0：新模型的正面（格栅）朝 z 小的一侧，底座只到 z 4，
     * 后面留出的空间本来就是空的——最小包围盒不包它。
     */
    private static final double[] SINGLE_NORTH = { 3.0, 0.0, 4.0, 13.0, 12.0, 13.0 };

    private SpeakerShape() {
    }

    /**
     * 朝向名（{@code EnumFacing#getName2()}，即 {@code "north"} 等）→ 顺时针四分之一圈数。
     *
     * <p>只认四个水平朝向；认不出的（含 {@code "up"} / {@code "down"}）回落 0，与
     * {@code withProperty(FACING, NORTH)} 的默认值一致。
     *
     * <p><b>不要换回 {@code getHorizontalIndex()}</b>：那是「南 0、西 1、北 2、东 3」的老次序。
     * 这里要的是 {@code blockstate} 的 {@code y: 0/90/180/270} 次序：「北 0、东 1、南 2、西 3」。
     */
    public static int quarterTurns(String facingName) {
        if ("east".equals(facingName)) {
            return 1;
        }
        if ("south".equals(facingName)) {
            return 2;
        }
        if ("west".equals(facingName)) {
            return 3;
        }
        return 0;
    }

    /**
     * 讲解石的单个六面体（单位「格」，方块内相对坐标 0..1）。
     *
     * <p>就是能包住整个方块的**最小轴对齐包围盒**：每个面与某个坐标平面平行、
     * 每条棱与某个坐标轴平行。
     *
     * @param quarterTurns 顺时针 90° 的次数，按 4 取模。
     *                     与 {@code blockstate} 的 {@code y} 对齐：0 = 北、1 = 东、2 = 南、3 = 西。
     *                     由朝向换算请走 {@link #quarterTurns(String)}。
     */
    public static double[] singleBox(int quarterTurns) {
        return rotate(toBlocks(SINGLE_NORTH), quarterTurns);
    }

    /**
     * 整块的外包盒（单位「格」），与 {@link #singleBox(int)} 同值。
     *
     * <p><b>纯别名，没有自己的数据</b>：讲解石本身就是那个最小盒，两个名字同值。
     * 保留别名是因为既有的调用方与单测都是按这个名字写的，改名只增噪音。
     */
    public static double[] bounds(int quarterTurns) {
        return singleBox(quarterTurns);
    }

    /**
     * 颂美铃（壁挂薄片）朝北时的外包，单位 1/16 格，取自
     * {@code models/block/songmelyn_block.json} 的三个 element：
     * 贴墙垫板 x 2–14 / y 1.6–14.8 / z 14.6–15.9，前面板 x 1.6–14.4 / y 1.2–15.2 / z 11.2–14.6，
     * 徽章 x 6.6–9.4 / y 12.1–14.9 / z 10.8–11.22。
     *
     * <p>三者取并集：x 1.6–14.4、y 1.2–15.2、z 10.8–15.9。z 下界 10.8 来自徽章——它比前面板再往北
     * 凸 0.4，是全块最靠前的一点；z 上界 15.9 由贴墙垫板出，那是贴墙的那一面，动它方块就会浮离墙面。
     *
     * <p>前面板 12.8 × 14，正面贴图 128 × 128，故 **10 px = 1 单位**。模型与贴图来自上游
     * {@code explainstone-and-songmelyn}（1.21）的 {@code songmelyn_block}，只把面板四角由
     * 2px 的小圆角改成直角。
     *
     * <p>**判断要不要动这个常量看并集，不看单个 element。** {@code SongmelynShapeTest} 与
     * {@code SpeakerModelConsistencyTest} 会核对模型与这里是否一致。
     */
    private static final double[] WALL_NORTH = { 1.6, 1.2, 10.8, 14.4, 15.2, 15.9 };

    /**
     * 颂美铃的单个薄片盒（两者在这里都是"一个盒子"，没有"层数"的差别）。
     *
     * <p>朝向换算与 {@link #singleBox(int)} 完全同一套：{@code blockstate} 的 {@code y} 顺时针，
     * 朝北时贴着 z 大侧、正面朝 z 小侧。
     */
    public static double[] wallBounds(int quarterTurns) {
        return rotate(toBlocks(WALL_NORTH), quarterTurns);
    }

    /** 1/16 格 → 格。 */
    private static double[] toBlocks(double[] sixteenths) {
        return new double[] {
            sixteenths[0] / 16.0, sixteenths[1] / 16.0, sixteenths[2] / 16.0,
            sixteenths[3] / 16.0, sixteenths[4] / 16.0, sixteenths[5] / 16.0,
        };
    }

    /** 绕方块中心的 y 轴顺时针旋转（自上而下看），{@code (x, z) → (1 - z, x)}。 */
    private static double[] rotate(double[] box, int quarterTurns) {
        double minX = box[0];
        double minY = box[1];
        double minZ = box[2];
        double maxX = box[3];
        double maxY = box[4];
        double maxZ = box[5];
        for (int i = 0; i < (quarterTurns & 3); i++) {
            double nextMinX = 1.0 - maxZ;
            double nextMaxX = 1.0 - minZ;
            double nextMinZ = minX;
            double nextMaxZ = maxX;
            minX = nextMinX;
            maxX = nextMaxX;
            minZ = nextMinZ;
            maxZ = nextMaxZ;
        }
        return new double[] { minX, minY, minZ, maxX, maxY, maxZ };
    }
}
