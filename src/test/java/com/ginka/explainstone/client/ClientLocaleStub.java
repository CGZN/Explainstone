package com.ginka.explainstone.client;

import java.lang.reflect.Field;

import net.minecraft.client.resources.I18n;
import net.minecraft.client.resources.Locale;

/**
 * 单测不启动 Minecraft：{@code I18n} 的语言表要手动塞一份空的（缺键回退为键名本身），
 * 这样 {@code GuiText.format} 的提示路径能在纯 JUnit 环境下跑通。
 */
final class ClientLocaleStub {

    private ClientLocaleStub() {
    }

    /** 装上空语言表，返回原值以便测试结束恢复。 */
    static Object install() throws Exception {
        Field field = I18n.class.getDeclaredField("i18nLocale");
        field.setAccessible(true);
        Object previous = field.get(null);
        field.set(null, new Locale());
        return previous;
    }

    static void restore(Object previous) throws Exception {
        Field field = I18n.class.getDeclaredField("i18nLocale");
        field.setAccessible(true);
        field.set(null, previous);
    }
}
