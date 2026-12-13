package com.ginka.explainstone.block;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.util.Arrays;

import org.junit.Test;

/**
 * 颂美铃的薄片盒（{@link SpeakerShape#wallBounds(int)}）与它的覆写点。
 *
 * <p>锁两件事：
 *
 * <ol>
 *   <li><b>数值</b>：薄片要贴 {@code models/block/songmelyn_block.json} 的 elements——尤其 z 下界
 *       是 10.8（徽章凸出的最前一点），多留一分空隙会让正面一条点不到。</li>
 *   <li><b>覆写点</b>：{@link SongmelynBlock} 必须覆写 {@code layers(IBlockState)}。坑在于
 *       只覆写 {@code getBoundingBox} / {@code getCollisionBoundingBox}，而父类的三条判定路径
 *       都读自己的 {@code layers}，薄片方块就会按讲解石那个单盒判定。这条用例是纯反射，
 *       不实例化方块，跑得很快——它守的是"别再退回去只覆写那两个方法"。</li>
 * </ol>
 */
public class SongmelynShapeTest {

    /**
     * 模型 elements 的并集（单位 1/16 格）：x 1.6–14.4、y 1.2–15.2、z 10.8–15.9。
     *
     * <p>取自上游 {@code explainstone-and-songmelyn}（1.21）的 {@code songmelyn_block}：
     * 垫板 + 前面板 + 徽章三块。z 下界 10.8 由徽章出（比前面板再往北凸 0.4），
     * z 上界 15.9 是贴墙的那一面。
     */
    private static final double MIN_X = 1.6 / 16.0;
    private static final double MIN_Y = 1.2 / 16.0;
    private static final double MIN_Z = 10.8 / 16.0;
    private static final double MAX_X = 14.4 / 16.0;
    private static final double MAX_Y = 15.2 / 16.0;
    private static final double MAX_Z = 15.9 / 16.0;

    @Test
    public void northSlabMatchesModelExtents() {
        double[] b = SpeakerShape.wallBounds(0);
        assertEquals(MIN_X, b[0], 1e-9);
        assertEquals(MIN_Y, b[1], 1e-9);
        assertEquals(MIN_Z, b[2], 1e-9);
        assertEquals(MAX_X, b[3], 1e-9);
        assertEquals(MAX_Y, b[4], 1e-9);
        assertEquals(MAX_Z, b[5], 1e-9);
    }

    @Test
    public void everyFacingStaysInsideTheBlock() {
        for (int turns = 0; turns < 4; turns++) {
            double[] b = SpeakerShape.wallBounds(turns);
            assertTrue("turns=" + turns, b[0] >= 0.0 && b[0] < b[3] && b[3] <= 1.0);
            assertTrue("turns=" + turns, b[1] >= 0.0 && b[1] < b[4] && b[4] <= 1.0);
            assertTrue("turns=" + turns, b[2] >= 0.0 && b[2] < b[5] && b[5] <= 1.0);
        }
    }

    /** 薄片判据：贴墙的那一轴（北 / 南看 z，东 / 西看 x）跨度不超过 6/16。 */
    @Test
    public void slabIsThinAgainstTheWall() {
        for (int turns = 0; turns < 4; turns++) {
            double[] b = SpeakerShape.wallBounds(turns);
            boolean alongZ = turns % 2 == 0;
            double thickness = alongZ ? b[5] - b[2] : b[3] - b[0];
            assertTrue("turns=" + turns + " thickness=" + thickness, thickness <= 6.0 / 16.0);
        }
    }

    /** 旋转 90° 后水平两个方向的跨度互换，与讲解石同一套旋转方向。 */
    @Test
    public void quarterTurnSwapsHorizontalSpans() {
        double[] north = SpeakerShape.wallBounds(0);
        double[] east = SpeakerShape.wallBounds(1);
        assertEquals(north[5] - north[2], east[3] - east[0], 1e-9);
        assertEquals(north[3] - north[0], east[5] - east[2], 1e-9);
    }

    /** 四个朝向互不相同：转反或漏转的话这里会撞上。 */
    @Test
    public void fourFacingsAreDistinct() {
        for (int a = 0; a < 4; a++) {
            for (int b = a + 1; b < 4; b++) {
                assertFalse("turns " + a + " vs " + b,
                    Arrays.equals(SpeakerShape.wallBounds(a), SpeakerShape.wallBounds(b)));
            }
        }
    }

    /** 颂美铃不能再套讲解石的外包：两者数值必须不同（否则就是这条 bug 的另一半）。 */
    @Test
    public void slabDiffersFromSpeakerBody() {
        assertNotEquals(Arrays.toString(SpeakerShape.bounds(0)),
            Arrays.toString(SpeakerShape.wallBounds(0)));
    }

    /** 覆写点：{@code SongmelynBlock} 自己声明了 {@code layers}，而不是靠父类那四层。 */
    @Test
    public void songmelynOverridesLayers() throws Exception {
        Method layers = SongmelynBlock.class.getMethod("layers",
            net.minecraft.block.state.IBlockState.class);
        assertEquals(SongmelynBlock.class, layers.getDeclaringClass());
        assertEquals(SpeakerBlock.class, SpeakerBlock.class.getMethod("layers",
            net.minecraft.block.state.IBlockState.class).getDeclaringClass());
    }
}
