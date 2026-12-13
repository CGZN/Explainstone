package com.ginka.explainstone.block;

import net.minecraft.block.Block;
import net.minecraft.block.SoundType;
import net.minecraft.block.material.Material;
import net.minecraft.block.properties.PropertyDirection;
import net.minecraft.block.state.BlockStateContainer;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

/**
 * 广播发信器：**只有外观，没有功能**（6.1.0 从上游搬来当装饰品）。
 *
 * <p>上游（{@code explainstone-and-songmelyn}，1.21）的它是真正的广播源：方块实体、频道注册表、
 * 红石触发、模拟输出、接收端自动收听。这里**只搬壳**——模型、贴图、名字，其余一概不搬：
 *
 * <ul>
 *   <li>**没有方块实体**（{@link #hasTileEntity} 不覆写），因此没有频道、没有播放状态；</li>
 *   <li>**没有 {@code onBlockActivated}**，右键什么也不发生，不会打开界面；</li>
 *   <li>**没有红石与模拟输出**，{@code broadcasting} 这个 boolean 属性也没有搬（blockstate 只有
 *       {@code facing} 四个变体）；</li>
 *   <li>**没有配方**，只能在创造模式物品栏里拿到。</li>
 * </ul>
 *
 * <p>为什么留 {@code facing}：模型正面（{@code transmitter_screen} 那张贴图）朝北，不给朝向的话
 * 放下来永远朝一个方向，当装饰品就没法用了。判定与碰撞仍是**整格**——模型的 12 根棱条已经
 * 把整格的外轮廓填满，并集就是 0–16 / 0–16 / 0–16，所以不覆写任何 shape 方法。
 *
 * <p>名字走语言文件（{@code tile.explainstone.broadcast_transmitter.name}），Java 侧不存中文。
 */
public class BroadcastTransmitterBlock extends Block {

    /** 水平朝向。名字必须是 {@code facing}，与 {@code blockstates/broadcast_transmitter.json} 对齐。 */
    public static final PropertyDirection FACING =
        PropertyDirection.create("facing", EnumFacing.Plane.HORIZONTAL);

    public BroadcastTransmitterBlock() {
        super(Material.ROCK);
        // 与上游 strength(1.05) 对齐：1.12.2 的 setHardness 会把抗爆顺带设成 hardness × 5，
        // 所以抗爆得单独写回 1.05，否则这块"铁皮盒子"会硬得离谱。
        setHardness(1.05F);
        setResistance(1.05F);
        setSoundType(SoundType.STONE);
        setDefaultState(blockState.getBaseState().withProperty(FACING, EnumFacing.NORTH));
    }

    @Override
    protected BlockStateContainer createBlockState() {
        return new BlockStateContainer(this, FACING);
    }

    /**
     * 存档 / 网络用的 metadata：直接用 {@code getHorizontalIndex()}（南 0 / 西 1 / 北 2 / 东 3）。
     *
     * <p>本方块没有任何按"模型旋转圈数"取下标的东西（判定是整格），所以不需要讲解石那套
     * 「存储次序 ≠ 模型次序」的额外换算。这个次序只影响已放置方块的朝向编码，别改。
     */
    @Override
    public int getMetaFromState(IBlockState state) {
        return state.getValue(FACING).getHorizontalIndex();
    }

    @Override
    public IBlockState getStateFromMeta(int meta) {
        return getDefaultState().withProperty(FACING, EnumFacing.getHorizontal(meta & 3));
    }

    /** 正面朝玩家（与讲解石、原版熔炉一致）。 */
    @Override
    public IBlockState getStateForPlacement(World world, BlockPos pos, EnumFacing facing,
                                            float hitX, float hitY, float hitZ,
                                            int meta, EntityLivingBase placer, EnumHand hand) {
        return getDefaultState().withProperty(FACING, placer.getHorizontalFacing().getOpposite());
    }
}
