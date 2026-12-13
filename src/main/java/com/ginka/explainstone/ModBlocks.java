package com.ginka.explainstone;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.ginka.explainstone.block.BroadcastTransmitterBlock;
import com.ginka.explainstone.block.SongmelynBlock;
import com.ginka.explainstone.block.SpeakerBlock;
import com.ginka.explainstone.tile.SpeakerTileEntity;

import net.minecraft.block.Block;
import net.minecraft.init.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.event.RegistryEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.registry.GameRegistry;

/**
 * 方块注册。1.12.2 的流程是：先在 preInit 构造实例，再由
 * {@link RegistryEvent.Register} 统一塞进注册表——没有 1.13+ 的 DeferredRegister。
 */
@Mod.EventBusSubscriber(modid = Explainstone.MODID)
public final class ModBlocks {

    private static final List<Block> BLOCKS = new ArrayList<>();

    public static Block songmelynBlock;
    /** 广播发信器：**装饰品**（6.1.0）。U14 那条功能（广播源）仍撤出，这只是它的壳。 */
    public static Block broadcastTransmitter;

    private ModBlocks() {
    }

    public static void register() {
        if (!BLOCKS.isEmpty()) {
            return;
        }
        for (SpeakerVariant variant : SpeakerVariant.ACTIVE) {
            // 五个变体共用同一套几何与判定，差异只在 registryName 与贴图
            Block block = new SpeakerBlock();
            block.setRegistryName(Explainstone.MODID, variant.registryName);
            block.setUnlocalizedName(Explainstone.MODID + "." + variant.registryName);
            block.setCreativeTab(ExplainstoneTab.INSTANCE);
            BLOCKS.add(block);
        }

        songmelynBlock = new SongmelynBlock();
        songmelynBlock.setRegistryName(Explainstone.MODID, "songmelyn_block");
        songmelynBlock.setUnlocalizedName(Explainstone.MODID + ".songmelyn_block");
        songmelynBlock.setCreativeTab(ExplainstoneTab.INSTANCE);
        BLOCKS.add(songmelynBlock);

        // 装饰用的广播发信器：只有外观与朝向，没有方块实体、不响应右键、不接红石（见方块类注释）。
        // 放在最后 = 创造标签页里排在颂美铃之后，不影响讲解石排在前面。
        broadcastTransmitter = new BroadcastTransmitterBlock();
        broadcastTransmitter.setRegistryName(Explainstone.MODID, "broadcast_transmitter");
        broadcastTransmitter.setUnlocalizedName(Explainstone.MODID + ".broadcast_transmitter");
        broadcastTransmitter.setCreativeTab(ExplainstoneTab.INSTANCE);
        BLOCKS.add(broadcastTransmitter);
    }

    public static List<Block> allBlocks() {
        return Collections.unmodifiableList(BLOCKS);
    }

    /** 创造模式标签页图标用第一个启用的讲解石。 */
    public static Block iconBlock() {
        return BLOCKS.isEmpty() ? Blocks.STONE : BLOCKS.get(0);
    }

    @SubscribeEvent
    public static void onRegisterBlocks(RegistryEvent.Register<Block> event) {
        for (Block block : BLOCKS) {
            event.getRegistry().register(block);
        }
        GameRegistry.registerTileEntity(SpeakerTileEntity.class,
            new ResourceLocation(Explainstone.MODID, "speaker"));
    }

    @SubscribeEvent
    public static void onRegisterItems(RegistryEvent.Register<Item> event) {
        for (Block block : BLOCKS) {
            event.getRegistry().register(
                new ItemBlock(block).setRegistryName(block.getRegistryName()));
        }
    }
}
