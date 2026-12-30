package com.ginka.explainstone.net;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

import org.junit.Test;

/**
 * 协议包解析边界 fuzz（U52 / G.10.1 门禁）：随机字节流、极端填充、样本变异与全前缀截断
 * 逐个喂给 {@link PacketIds#ENTRIES} 里的每个解码器，断言 {@code fromBytes} 不抛任何 Throwable。
 *
 * <p>为什么值得单测：{@code fromBytes} 抛到 Netty 线程上等于"这条连接坏了"（玩家掉线），
 * 而不是"这一包不算"。{@link PacketTruncationTest} 已经钉住"样本每一刀截断 + 固定长度随机垃圾"；
 * 这里补的是变异样本与更大规模的边界输入。种子固定，失败消息里给出包名、长度与十六进制原文，
 * 照 {@link #FUZZ_SEED} 就能重跑出同一份输入。
 *
 * <p><b>口径（决策 DJ）</b>：种子 {@link #FUZZ_SEED}；每个包随机字节 16 种长度 × 2 轮、
 * 4 种极端填充（各 64 字节）、样本变异 64 轮、全部样本的全前缀截断。落点状态不变断言在
 * {@code ServerLandingMalformedTest} / {@code ClientLandingMalformedTest}；本类只看解析层。
 */
public class PacketDecodeFuzzTest {

    /** 固定种子：失败可复现，不依赖运行时刻。 */
    static final long FUZZ_SEED = 20261225L;

    /** 随机字节的 16 种输入长度（含 0 与边界附近的小长度）。 */
    private static final int[] RANDOM_LENGTHS = {
        0, 1, 2, 3, 4, 5, 8, 9, 12, 13, 16, 20, 24, 40, 64, 128
    };

    /** 极端填充：全 FF / 全 7F / 全 00 / 全 80，各 64 字节。 */
    private static final int[] EXTREME_FILLS = {0xFF, 0x7F, 0x00, 0x80};

    private static final int EXTREME_BYTES = 64;
    private static final int MUTATION_ROUNDS = 64;

    @Test
    public void everyPacketSurvivesRandomBytes() {
        Random random = new Random(FUZZ_SEED);
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            for (int length : RANDOM_LENGTHS) {
                for (int round = 0; round < 2; round++) {
                    byte[] junk = new byte[length];
                    random.nextBytes(junk);
                    parseOrFail(entry, junk, "random length=" + length + " round=" + round);
                }
            }
        }
    }

    @Test
    public void everyPacketSurvivesExtremeFills() {
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            for (int fill : EXTREME_FILLS) {
                byte[] junk = new byte[EXTREME_BYTES];
                Arrays.fill(junk, (byte) fill);
                parseOrFail(entry, junk, "extreme fill=0x" + Integer.toHexString(fill));
            }
        }
    }

    @Test
    public void everyPacketSurvivesMutatedSamples() {
        Random random = new Random(FUZZ_SEED);
        Map<Class<?>, List<IMessage>> samples = samplesByType();
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            List<IMessage> own = samples.get(entry.type);
            assertNotNull("样本表里缺少 " + entry.name(), own);
            for (int round = 0; round < MUTATION_ROUNDS; round++) {
                IMessage base = own.get(random.nextInt(own.size()));
                byte[] mutated = mutate(random, encoded(base));
                parseOrFail(entry, mutated, "mutated round=" + round);
            }
        }
    }

    @Test
    public void everyPacketSurvivesAllPrefixTruncations() {
        for (IMessage sample : PacketWireTest.samples()) {
            PacketIds.Entry entry = entryOf(sample.getClass());
            assertNotNull("样本 " + sample.getClass().getSimpleName() + " 不在 PacketIds.ENTRIES 里", entry);
            byte[] full = encoded(sample);
            for (int keep = 0; keep < full.length; keep++) {
                byte[] cut = new byte[keep];
                System.arraycopy(full, 0, cut, 0, keep);
                parseOrFail(entry, cut, "prefix keep=" + keep + " of " + full.length);
            }
        }
    }

    private static void parseOrFail(PacketIds.Entry entry, byte[] bytes, String caseName) {
        Class<? extends IMessage> type = entry.type.asSubclass(IMessage.class);
        ByteBuf buffer = Unpooled.wrappedBuffer(bytes);
        try {
            IMessage parsed = type.getConstructor().newInstance();
            parsed.fromBytes(buffer);
        } catch (Throwable t) {
            fail(entry.name() + " 的 fromBytes 不该抛异常（" + caseName + "，seed=" + FUZZ_SEED
                + "，长度=" + bytes.length + "，十六进制=" + hex(bytes) + "）：" + t);
        } finally {
            buffer.release();
        }
    }

    /**
     * 样本变异：以真实样本为底，做 1–4 次随机操作——替换字节 / 翻转一位 / 追加随机尾部 / 截断成随机前缀。
     * 每轮只有一组确定的随机数序列，同一份种子必然复现同一串变异输入。
     */
    private static byte[] mutate(Random random, byte[] original) {
        byte[] bytes = new byte[original.length];
        System.arraycopy(original, 0, bytes, 0, bytes.length);
        int mutations = 1 + random.nextInt(4);
        for (int i = 0; i < mutations; i++) {
            int kind = random.nextInt(4);
            if (kind == 0 && bytes.length > 0) {
                bytes[random.nextInt(bytes.length)] = (byte) random.nextInt(256);
            } else if (kind == 1 && bytes.length > 0) {
                int at = random.nextInt(bytes.length);
                bytes[at] = (byte) (bytes[at] ^ (1 << random.nextInt(8)));
            } else if (kind == 2) {
                int extra = 1 + random.nextInt(40);
                byte[] grown = new byte[bytes.length + extra];
                System.arraycopy(bytes, 0, grown, 0, bytes.length);
                for (int j = bytes.length; j < grown.length; j++) {
                    grown[j] = (byte) random.nextInt(256);
                }
                bytes = grown;
            } else {
                bytes = Arrays.copyOf(bytes, bytes.length == 0 ? 0 : random.nextInt(bytes.length));
            }
        }
        return bytes;
    }

    private static byte[] encoded(IMessage message) {
        ByteBuf buffer = Unpooled.buffer();
        try {
            message.toBytes(buffer);
            byte[] bytes = new byte[buffer.readableBytes()];
            buffer.getBytes(buffer.readerIndex(), bytes);
            return bytes;
        } finally {
            buffer.release();
        }
    }

    private static Map<Class<?>, List<IMessage>> samplesByType() {
        Map<Class<?>, List<IMessage>> map = new HashMap<Class<?>, List<IMessage>>();
        for (IMessage sample : PacketWireTest.samples()) {
            List<IMessage> list = map.get(sample.getClass());
            if (list == null) {
                list = new ArrayList<IMessage>();
                map.put(sample.getClass(), list);
            }
            list.add(sample);
        }
        return map;
    }

    private static PacketIds.Entry entryOf(Class<?> type) {
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            if (entry.type == type) {
                return entry;
            }
        }
        return null;
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 3);
        for (int i = 0; i < bytes.length; i++) {
            if (i > 0) {
                out.append(' ');
            }
            out.append(String.format(Locale.ROOT, "%02x", Integer.valueOf(bytes[i] & 0xFF)));
        }
        return out.toString();
    }
}
