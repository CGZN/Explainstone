package com.ginka.explainstone.client;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.ModBlocks;
import com.ginka.explainstone.ModItems;

import net.minecraft.block.Block;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import net.minecraft.item.Item;
import net.minecraftforge.client.event.ModelRegistryEvent;
import net.minecraftforge.client.model.ModelLoader;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;

/**
 * 物品模型注册。
 *
 * <p>1.12.2 的物品图标走 {@code models/item/<registryName>.json}，
 * ItemBlock 不一定能靠默认逻辑挂上，显式调 {@code setCustomModelResourceLocation} 最稳。
 *
 * <p><b>两张表都要遍历</b>：{@link ModBlocks#allBlocks()} 管方块对应的 {@code ItemBlock}，
 * {@link ModItems#allItems()} 管纯物品。6.1.1 之前只遍历了前者，于是特朗谱拿不到 {@code inventory}
 * 模型，在物品栏里是一格紫黑——"没注册模型"不崩、不报错，只在日志里沉默，所以别再手写清单。
 *
 * <p>只做标准 JSON 模型注册，不涉及自定义 {@code IModel}/{@code IBakedModel}——
 * 这样 OptiFine 的模型替换逻辑不会和本模组打架，是兼容性最好的做法。
 */
@Mod.EventBusSubscriber(modid = Explainstone.MODID, value = Side.CLIENT)
public final class ModelRegistryHandler {

    private ModelRegistryHandler() {
    }

    @SubscribeEvent
    public static void onRegisterModels(ModelRegistryEvent event) {
        for (Block block : ModBlocks.allBlocks()) {
            registerInventoryModel(Item.getItemFromBlock(block));
        }
        for (Item item : ModItems.allItems()) {
            registerInventoryModel(item);
        }
    }

    /** 把一个物品的 {@code inventory} 变体指到 {@code models/item/<registryName>.json}。 */
    private static void registerInventoryModel(Item item) {
        if (item == null || item.getRegistryName() == null) {
            return;
        }
        ModelLoader.setCustomModelResourceLocation(item, 0,
            new ModelResourceLocation(item.getRegistryName(), "inventory"));
    }
}
