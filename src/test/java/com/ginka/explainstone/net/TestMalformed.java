package com.ginka.explainstone.net;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 测试用：从 {@link PacketWireTest#samples()} 的真实样本**截断**出一份解析后带
 * {@code malformed} 的包——走的是线上同一条读路径，而不是反射往字段里塞字符串。
 *
 * <p>落点单测要断言"畸形包整份丢弃且不改状态"：先喂真实的截断字节，才能证明
 * `fromBytes` 产出的对象确实会被落点第一行拦下。
 */
final class TestMalformed {

    private TestMalformed() {
    }

    /** 这个包有没有 {@code malformed} 字段（与 {@link #malformedOf} 同一口径）。 */
    static boolean hasMalformedField(Class<?> type) {
        try {
            Field field = type.getDeclaredField("malformed");
            return !Modifier.isStatic(field.getModifiers());
        } catch (NoSuchFieldException e) {
            return false;
        }
    }

    /** 反射读 {@code malformed} 字段（没有该字段或为空返回 null，与 {@link PacketTruncationTest} 同口径）。 */
    static String malformedOf(IMessage parsed) {
        try {
            Field field = parsed.getClass().getDeclaredField("malformed");
            if (Modifier.isStatic(field.getModifiers())) {
                return null;
            }
            field.setAccessible(true);
            Object value = field.get(parsed);
            return value == null ? null : String.valueOf(value);
        } catch (NoSuchFieldException e) {
            return null;
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    /** 把某类包的有效样本依次截断，返回第一份解析出 {@code malformed != null} 的对象。 */
    static IMessage malformed(Class<? extends IMessage> type) throws Exception {
        List<IMessage> samples = PacketWireTest.samples();
        for (IMessage source : samples) {
            if (source.getClass() != type) {
                continue;
            }
            ByteBuf full = Unpooled.buffer();
            try {
                source.toBytes(full);
                for (int keep = 0; keep < full.writerIndex(); keep++) {
                    ByteBuf cut = full.copy(0, keep);
                    try {
                        IMessage parsed = type.getConstructor().newInstance();
                        try {
                            parsed.fromBytes(cut);
                        } catch (Throwable parseFailed) {
                            continue;
                        }
                        if (malformedOf(parsed) != null) {
                            return parsed;
                        }
                    } finally {
                        cut.release();
                    }
                }
            } finally {
                full.release();
            }
        }
        throw new AssertionError("无法从样本截出畸形包：" + type.getSimpleName());
    }
}
