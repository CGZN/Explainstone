package com.ginka.explainstone;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import net.minecraft.item.Item;
import net.minecraftforge.event.RegistryEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

/**
 * 物品注册（目前只有一件：特朗谱）。
 *
 * <p>方块对应的 {@code ItemBlock} 仍在 {@link ModBlocks} 里注册——一条流一个落点，
 * 别把两者混在一张表里；这里只收"没有方块、纯物品"的东西。
 *
 * <p><b>特朗谱只有外观，没有功能</b>（6.1.0 从上游搬来当装饰品）。上游的那件是手持版讲解石：
 * 右键开界面、手持说话、频道与音量存在组件里。这里**一件都不搬**——就是一个
 * {@code new Item()}，没有 {@code onItemRightClick}，没有 NBT、没有组件、没有配方。
 */
@Mod.EventBusSubscriber(modid = Explainstone.MODID)
public final class ModItems {

    /**
     * 所有纯物品，按注册顺序。
     *
     * <p>为什么要有一张表：6.1.1 修过一个"物品加了、图标没挂"的 bug——{@code trumpet} 是裸字段，
     * 客户端的模型注册只遍历 {@link ModBlocks}，于是它拿不到 {@code inventory} 模型，物品栏里是紫黑格。
     * 与 {@link ModBlocks#allBlocks()} 同一个理由：新增一件就自动被遍历到，不靠人记得。
     */
    private static final List<Item> ITEMS = new ArrayList<>();

    /** 特朗谱。名字走语言文件 {@code item.explainstone.trumpet.name}。 */
    public static Item trumpet;

    private ModItems() {
    }

    /**
     * 在 {@code preInit} 里构造实例（与 {@link ModBlocks#register()} 同一步），
     * 再由 {@link RegistryEvent.Register} 统一塞进注册表。
     */
    public static void register() {
        if (trumpet != null) {
            return;
        }
        trumpet = new Item();
        trumpet.setRegistryName(Explainstone.MODID, "trumpet");
        trumpet.setUnlocalizedName(Explainstone.MODID + ".trumpet");
        trumpet.setCreativeTab(ExplainstoneTab.INSTANCE);
        // 装饰品也按"手持一下"的直觉给 1 件，不叠放；没有耐久，用不坏
        trumpet.setMaxStackSize(1);
        ITEMS.add(trumpet);
    }

    public static List<Item> allItems() {
        return Collections.unmodifiableList(ITEMS);
    }

    @SubscribeEvent
    public static void onRegisterItems(RegistryEvent.Register<Item> event) {
        for (Item item : ITEMS) {
            event.getRegistry().register(item);
        }
    }
}
