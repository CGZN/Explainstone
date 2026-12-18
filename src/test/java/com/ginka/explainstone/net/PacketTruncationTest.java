package com.ginka.explainstone.net;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Random;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.ByteBufUtils;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

import org.junit.Test;

import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.logic.TrackListLimits;
import com.ginka.explainstone.logic.TrackNames;

/**
 * 截断 / 畸形 / 垃圾字节必须在解析阶段被判畸形（或安全降级），**不能在 Netty 线程上抛**。
 *
 * <p>为什么值得单测：{@code fromBytes} 抛出去的异常会被 Netty 当成"这条连接坏了"直接断开，
 * 玩家看到的是掉线而不是"这一包不算"。
 *
 * <p>三层覆盖：① 每个注册包的真实样本做**全部前缀截断**（0…长度-1），带 {@code malformed}
 * 字段的包必须每一刀都判畸形；② 每个包喂确定性的随机垃圾与极端长度；③ 具体的漏网分支
 * （回执缺长度前缀、文件分片长度越界）。
 */
public class PacketTruncationTest {

    private static final TrackId ID = TrackId.parseOrNull(
        "0123456789abcdef0123456789abcdef01234567");

    private static ByteBuf encoded(IMessage message) {
        ByteBuf buffer = Unpooled.buffer();
        message.toBytes(buffer);
        return buffer;
    }

    private static ByteBuf cut(IMessage message, int keepBytes) {
        ByteBuf full = encoded(message);
        return full.copy(0, Math.min(keepBytes, full.writerIndex()));
    }

    /** 包自己有 {@code malformed} 字段就取出来；没有这个字段的包（设计上允许缺尾）返回 null。 */
    private static String malformedOf(IMessage parsed) {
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

    private static boolean hasMalformedField(Class<?> type) {
        try {
            Field field = type.getDeclaredField("malformed");
            return !Modifier.isStatic(field.getModifiers());
        } catch (NoSuchFieldException e) {
            return false;
        }
    }

    private static IMessage parse(Class<? extends IMessage> type, ByteBuf bytes) {
        try {
            IMessage parsed = type.getConstructor().newInstance();
            parsed.fromBytes(bytes);
            return parsed;
        } catch (Throwable t) {
            throw new AssertionError(type.getSimpleName() + ".fromBytes 不该抛：" + t, t);
        }
    }

    // ------------------------------------------------------------------ 具体漏网分支

    @Test
    public void truncatedSyncRequestIsMalformed() {
        PacketSyncRequest packet = new PacketSyncRequest(new BlockPos(1, 64, 2), 7, 1234L);
        PacketSyncRequest parsed = new PacketSyncRequest();
        parsed.fromBytes(cut(packet, 10));
        assertNotNull("对账请求读不满 20 字节就该判畸形", parsed.malformed());
    }

    @Test
    public void truncatedUploadChunkIsMalformed() {
        PacketUploadChunk packet = new PacketUploadChunk(ID, 3, new byte[100]);
        PacketUploadChunk parsed = new PacketUploadChunk();
        // 去掉尾部 5 字节：长度前缀仍说 100，实际只剩 95
        parsed.fromBytes(cut(packet, encoded(packet).writerIndex() - 5));
        assertNotNull("分片数据不足就该判畸形", parsed.malformed());
    }

    @Test
    public void truncatedUploadDoneIsMalformed() {
        PacketUploadDone parsed = new PacketUploadDone();
        parsed.fromBytes(cut(new PacketUploadDone(ID), 3));
        assertNotNull("编号读不出来就该判畸形", parsed.malformed());
    }

    @Test
    public void truncatedFileRequestIsMalformed() {
        PacketFileRequest packet = new PacketFileRequest(ID, 5);
        PacketFileRequest parsed = new PacketFileRequest();
        parsed.fromBytes(cut(packet, 3));
        assertNotNull("编号/片号读不全就该判畸形", parsed.malformed());
    }

    @Test
    public void truncatedFileChunkIsMalformed() {
        PacketFileChunk packet = new PacketFileChunk(ID, 4096L, 1, new byte[100]);
        PacketFileChunk parsed = new PacketFileChunk();
        parsed.fromBytes(cut(packet, encoded(packet).writerIndex() - 5));
        assertNotNull("分片数据不足就该判畸形", parsed.malformed());
    }

    /** 回执声称有 1 条，但后面连 4 字节长度前缀都没有：必须判畸形，不能当"合法空列表"。 */
    @Test
    public void playlistCommittedMissingLengthPrefixIsMalformed() {
        ByteBuf buffer = Unpooled.buffer();
        buffer.writeLong(new BlockPos(1, 64, 2).toLong());
        buffer.writeInt(1);
        PacketPlaylistCommitted parsed = new PacketPlaylistCommitted();
        parsed.fromBytes(buffer);
        assertNotNull("截断的回执不能伪装成合法空列表", parsed.malformed());
        assertTrue(parsed.tracks().isEmpty());
    }

    @Test
    public void playlistCommittedExtremeCountIsMalformed() {
        for (int count : new int[] {-1, Integer.MAX_VALUE, 513}) {
            ByteBuf buffer = Unpooled.buffer();
            buffer.writeLong(0L);
            buffer.writeInt(count);
            PacketPlaylistCommitted parsed = new PacketPlaylistCommitted();
            parsed.fromBytes(buffer);
            assertNotNull("条数 " + count + " 越界就该判畸形", parsed.malformed());
        }
    }

    /** 文件分片的长度越界（负数 / 超过单片上限）同样是畸形，不能当成空片接受。 */
    @Test
    public void fileChunkOutOfRangeLengthIsMalformed() {
        for (int length : new int[] {-1, ChunkPlan.CHUNK_BYTES + 1, Integer.MAX_VALUE}) {
            ByteBuf buffer = Unpooled.buffer();
            ByteBufUtils.writeUTF8String(buffer, ID.hex());
            buffer.writeLong(4096L);
            buffer.writeInt(0);
            buffer.writeInt(length);
            PacketFileChunk parsed = new PacketFileChunk();
            parsed.fromBytes(buffer);
            assertNotNull("片长度 " + length + " 越界就该判畸形", parsed.malformed());
            assertTrue(parsed.data().length == 0);
        }
    }

    /** G9-I2：名单包 total 极大或单名超过 TrackNames 上限时必须在解析阶段判畸形。 */
    @Test
    public void speakerListExtremeTotalOrOverlongNameIsMalformed() {
        ByteBuf hugeTotal = Unpooled.buffer();
        hugeTotal.writeLong(new BlockPos(1, 64, 2).toLong());
        hugeTotal.writeInt(1);
        hugeTotal.writeInt(Integer.MAX_VALUE);
        hugeTotal.writeInt(0);
        hugeTotal.writeInt(0);
        PacketSpeakerList hugeTotalParsed = new PacketSpeakerList();
        hugeTotalParsed.fromBytes(hugeTotal);
        assertNotNull("total 极大必须判畸形", hugeTotalParsed.malformed());

        ByteBuf overBound = Unpooled.buffer();
        overBound.writeLong(new BlockPos(1, 64, 2).toLong());
        overBound.writeInt(1);
        overBound.writeInt(TrackListLimits.MAX_TRACKS + 1);
        overBound.writeInt(0);
        overBound.writeInt(0);
        PacketSpeakerList overBoundParsed = new PacketSpeakerList();
        overBoundParsed.fromBytes(overBound);
        assertNotNull("total 超过满编上限必须判畸形", overBoundParsed.malformed());

        byte[] bytes = new byte[TrackNames.MAX_UTF8_BYTES];
        java.util.Arrays.fill(bytes, (byte) 'a');
        ByteBuf longName = Unpooled.buffer();
        longName.writeLong(new BlockPos(1, 64, 2).toLong());
        longName.writeInt(1);
        longName.writeInt(1);
        longName.writeInt(0);
        longName.writeInt(1);
        longName.writeInt(bytes.length);
        longName.writeBytes(bytes);
        PacketSpeakerList longNameParsed = new PacketSpeakerList();
        longNameParsed.fromBytes(longName);
        assertNotNull("名字字节超过上限必须判畸形", longNameParsed.malformed());
        assertTrue(longNameParsed.names().isEmpty());
    }

    /** G9-I2：目录包 total 极大或单名超长同样整批作废并退化成 ANNOUNCE。 */
    @Test
    public void catalogDigestExtremeTotalOrOverlongNameIsMalformed() {
        ByteBuf hugeTotal = Unpooled.buffer();
        hugeTotal.writeInt(1);
        hugeTotal.writeInt(Integer.MAX_VALUE);
        hugeTotal.writeInt(0);
        hugeTotal.writeInt(1);
        ByteBufUtils.writeUTF8String(hugeTotal, ID.hex());
        ByteBufUtils.writeUTF8String(hugeTotal, "a.ogg");
        hugeTotal.writeLong(10L);
        hugeTotal.writeLong(0L);
        hugeTotal.writeByte(0);
        PacketCatalogDigest hugeParsed = new PacketCatalogDigest();
        hugeParsed.fromBytes(hugeTotal);
        assertNotNull("目录 total 极大必须判畸形", hugeParsed.malformed());
        assertTrue(hugeParsed.entries().isEmpty());
        assertTrue("畸形目录包应退化成 ANNOUNCE",
            hugeParsed.total() == PacketCatalogDigest.ANNOUNCE);

        StringBuilder name = new StringBuilder();
        for (int i = 0; i < TrackNames.MAX_LENGTH + 1; i++) {
            name.append('a');
        }
        ByteBuf longName = Unpooled.buffer();
        longName.writeInt(1);
        longName.writeInt(1);
        longName.writeInt(0);
        longName.writeInt(1);
        ByteBufUtils.writeUTF8String(longName, ID.hex());
        ByteBufUtils.writeUTF8String(longName, name.toString());
        longName.writeLong(10L);
        longName.writeLong(0L);
        longName.writeByte(0);
        PacketCatalogDigest longParsed = new PacketCatalogDigest();
        longParsed.fromBytes(longName);
        assertNotNull("目录名字超长必须判畸形", longParsed.malformed());
        assertTrue(longParsed.entries().isEmpty());
        assertTrue(longParsed.total() == PacketCatalogDigest.ANNOUNCE);
    }

    // ------------------------------------------------------------------ 属性型：全部注册包

    /**
     * 每个包样本从 0 开始逐字节截断：不许抛；带 {@code malformed} 字段的包必须每一刀都判畸形。
     *
     * <p>为什么用属性型而不是再手写几条：包有 21 个、字段几十个，漏一个守卫平时看不出来，
     * 只会在线上变成"某个客户端一按就掉线"。
     */
    @Test
    public void everyPacketSurvivesEveryPrefixCut() {
        List<IMessage> samples = PacketWireTest.samples();
        assertTrue("样本不足以覆盖全部包", samples.size() >= PacketIds.ENTRIES.length);
        for (IMessage sample : samples) {
            String name = sample.getClass().getSimpleName();
            ByteBuf full = encoded(sample);
            try {
                int length = full.writerIndex();
                byte[] bytes = new byte[length];
                full.getBytes(0, bytes);
                boolean checksMalformed = hasMalformedField(sample.getClass());
                for (int keep = 0; keep < length; keep++) {
                    IMessage parsed = parse(sample.getClass().asSubclass(IMessage.class),
                        Unpooled.wrappedBuffer(bytes, 0, keep));
                    if (checksMalformed) {
                        String why = malformedOf(parsed);
                        assertNotNull(name + " 截到 " + keep + "/" + length + " 字节仍未判畸形", why);
                    }
                }
                // 完整包当然不该判畸形
                if (checksMalformed) {
                    IMessage whole = parse(sample.getClass().asSubclass(IMessage.class),
                        Unpooled.wrappedBuffer(bytes));
                    assertTrue(name + " 完整包被判畸形：" + malformedOf(whole),
                        malformedOf(whole) == null);
                }
            } finally {
                full.release();
            }
        }
    }

    /** 随机垃圾与极端长度：不抛异常即算过关（能不能读成合法值是另一回事）。 */
    @Test
    public void everyPacketSurvivesRandomGarbage() {
        Random random = new Random(20261217L);
        int[] lengths = {0, 1, 2, 3, 4, 5, 8, 9, 12, 13, 16, 20, 24, 40, 64, 128};
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            for (int length : lengths) {
                for (int round = 0; round < 3; round++) {
                    byte[] junk = new byte[length];
                    random.nextBytes(junk);
                    parse(entry.type.asSubclass(IMessage.class), Unpooled.wrappedBuffer(junk));
                }
            }
            // 极端长度前缀：全 FF / 全 7F / 全 0
            for (int pattern : new int[] {0xFF, 0x7F, 0x00}) {
                byte[] junk = new byte[64];
                java.util.Arrays.fill(junk, (byte) pattern);
                parse(entry.type.asSubclass(IMessage.class), Unpooled.wrappedBuffer(junk));
            }
            // 也测一下空包
            parse(entry.type.asSubclass(IMessage.class), Unpooled.EMPTY_BUFFER);
        }
    }

    /** 保证 {@code PacketWireTest.samples()} 覆盖了注册表里的每个包（属性测试不会悄悄漏包）。 */
    @Test
    public void everyRegisteredPacketHasASample() {
        List<IMessage> samples = PacketWireTest.samples();
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            boolean found = false;
            for (IMessage sample : samples) {
                if (sample.getClass() == entry.type) {
                    found = true;
                    break;
                }
            }
            assertTrue("缺少样本：" + entry.name(), found);
        }
    }
}
