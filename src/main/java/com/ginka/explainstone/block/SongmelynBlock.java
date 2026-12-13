package com.ginka.explainstone.block;

import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;

/**
 * 颂美铃：壁挂式音响。
 *
 * <p>朝向与 playing 状态都在父类 {@link SpeakerBlock} 里，这里只负责按薄片模型收窄碰撞箱与
 * 选中框；名字走语言文件（{@code tile.explainstone.songmelyn_block.name}），Java 侧不再存中文。
 *
 * <p><b>注意</b>：上游并没有"必须贴墙才能放置"的约束（没有 canPlaceBlockAt 之类的判断），
 * 只是在 {@code SongmelynBlock} 里把 shape 换成了按朝向分的薄片。
 *
 * <p><b>判定必须落在 {@link #layers}</b>：父类的选中框走 {@code getSelectedBoundingBox}、
 * 碰撞走 {@code addCollisionBoxToList}、准星走 {@code collisionRayTrace}，三条路径都读父类
 * 自己的 {@code layers}，根本不看 {@code getBoundingBox}——只覆写后者的话，颂美铃会**按讲解石那个
 * 单盒判定**：薄片所在的那一格按讲解石的外形被挡住、选中框画的也是讲解石那个盒子。这里统一覆写
 * {@link #layers}，一个薄片盒，三处判定同源。
 *
 * <p>薄片数值由 {@link SpeakerShape#wallBounds(int)} 从 {@code models/block/songmelyn_block.json}
 * 的 elements 算出（朝北：x 1.6–14.4、y 1.2–15.2、z 10.8–15.9，单位 1/16 格），其余朝向按
 * {@code blockstate} 的 {@code y: 90/180/270} 顺时针旋转。**别再把数字抄回这里**：抄一份就会和
 * 模型走散，正面上薄薄一条就点不到。
 *
 * <p>模型与贴图来自上游 {@code explainstone-and-songmelyn}（1.21）的 {@code songmelyn_block}：
 * 垫板 + 前面板 + 徽章三块，面板四角由 2px 的小圆角改成直角。正面贴图 128×128 铺在前面板
 * 12.8×14 上，所以 **10 px = 1 单位**，别再按"1 格 = 1/16 格"换算。碰撞箱与选中框始终读同一份
 * {@code SpeakerShape.WALL_NORTH}，改模型就必须改它，单测会拦住漏改。
 */
public class SongmelynBlock extends SpeakerBlock {

    /** 朝北（0 圈）的单个薄片盒，按 4 个朝向预先建好，判定路径上不做分配。 */
    private static final AxisAlignedBB[][] SLABS = new AxisAlignedBB[4][];

    static {
        for (int turns = 0; turns < SLABS.length; turns++) {
            double[] b = SpeakerShape.wallBounds(turns);
            SLABS[turns] = new AxisAlignedBB[] {
                new AxisAlignedBB(b[0], b[1], b[2], b[3], b[4], b[5]),
            };
        }
    }

    /** 朝向 → 圈数。与 {@code blockstate} 的 {@code y} 同一套次序（北 0 / 东 1 / 南 2 / 西 3）。 */
    private static AxisAlignedBB[] slabsOf(IBlockState state) {
        return SLABS[SpeakerShape.quarterTurns(state.getValue(FACING).getName2())];
    }

    /**
     * 三处判定（碰撞 / 准星 / 轮廓）共用的逐层盒：颂美铃只有一层。
     *
     * <p>覆写这一个方法就够，父类那三条路径都会读它。父类（讲解石）也只有一个盒子，
     * 客户端不再有多盒补画的代码，颂美铃这一个薄片盒由原版画选中框即可。
     */
    @Override
    public AxisAlignedBB[] layers(IBlockState state) {
        return slabsOf(state);
    }

    /**
     * 选中框 / 渲染轮廓。
     *
     * <p><b>返回值必须是方块内相对坐标（0..1）</b>，不能自己 {@code offset(pos)}——
     * 1.12.2 的调用方（{@code Block.addCollisionBoxToList}、{@code getSelectedBoundingBox}）
     * 会统一做一次偏移。这里多加一次会把盒子整体推到两个方块之外，
     * 表现为选不中、没有轮廓线、也不产生碰撞，但 TNT 仍能炸掉。
     */
    @Override
    public AxisAlignedBB getBoundingBox(IBlockState state, IBlockAccess source, BlockPos pos) {
        return slabsOf(state)[0];
    }

    /** 碰撞箱。语义同 {@link #getBoundingBox}，同样是相对坐标。 */
    @Override
    public AxisAlignedBB getCollisionBoundingBox(IBlockState state, IBlockAccess worldIn, BlockPos pos) {
        return slabsOf(state)[0];
    }
}
