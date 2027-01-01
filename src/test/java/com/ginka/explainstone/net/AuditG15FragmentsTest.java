package com.ginka.explainstone.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.util.math.BlockPos;

import org.junit.Test;

/**
 * G15-1：C→S 32 767 字节上限的字节核算、分片线格式 / 解析边界与重组器规则。
 */
public class AuditG15FragmentsTest {

    private static final BlockPos POS = new BlockPos(3, 64, -5);

    @Test
    public void wireSizeBoundariesMatchPlanNumbers() {
        assertEquals("动作包固定开销 18 字节", 18, SpeakerActionFragments.ACTION_OVERHEAD_BYTES);
        assertEquals("判别器 1 字节", 1, PacketSpeakerAction.DISCRIMINATOR_BYTES);
        assertEquals("正文固定字段 17 字节", 17, PacketSpeakerAction.FIXED_BYTES);
        assertEquals("C→S 上限 32767", 32_767, SpeakerActionFragments.MAX_WIRE_BYTES);

        // 86 首满长合法中文名：单包可发
        PacketSpeakerAction p86 = PacketSpeakerAction.tracks(POS, maxNames(86));
        assertEquals(86 * 376 + 85, p86.payloadBytes() - 17);
        assertEquals(32_439, p86.wireBytes());
        assertFalse("86 首满长 32 439 ≤ 32 767 可单包直发",
            SpeakerActionFragments.needsFragmentation(p86.wireBytes()));

        // 87 首满长：越限，需 2 片
        PacketSpeakerAction p87 = PacketSpeakerAction.tracks(POS, maxNames(87));
        assertEquals(87 * 376 + 86, p87.payloadBytes() - 17);
        assertEquals(32_816, p87.wireBytes());
        assertTrue("87 首满长 32 816 > 32 767 必须分片",
            SpeakerActionFragments.needsFragmentation(p87.wireBytes()));
        assertEquals(2, SpeakerActionFragments.chunkCount(p87.payloadBytes()));

        // 256 首满长合法名：整包 96 529
        PacketSpeakerAction p256 = PacketSpeakerAction.tracks(POS, maxNames(256));
        assertEquals(96_511, p256.payloadBytes() - 17);
        assertEquals(96_529, p256.wireBytes());
        assertEquals(4, SpeakerActionFragments.chunkCount(p256.payloadBytes()));

        // 注释口径（不计 .ogg）：256 × 128 个中文字符 → 整包 98 577
        List<String> zh = new ArrayList<String>(256);
        StringBuilder one = new StringBuilder();
        for (int i = 0; i < 128; i++) {
            one.append('中');
        }
        String name = one.toString();
        assertEquals(384, name.getBytes(StandardCharsets.UTF_8).length);
        for (int i = 0; i < 256; i++) {
            zh.add(name);
        }
        PacketSpeakerAction pComment = PacketSpeakerAction.tracks(POS, zh);
        assertEquals(256 * 384 + 255, pComment.payloadBytes() - 17);
        assertEquals(98_577, pComment.wireBytes());

        // 协议文本上限 128 KB：整包 131 090，分 5 片；单片 ≤ 28 689 字节
        StringBuilder maxText = new StringBuilder(131072);
        for (int i = 0; i < 131072; i++) {
            maxText.append('a');
        }
        PacketSpeakerAction pMax = PacketSpeakerAction.tracks(POS,
            Arrays.asList(maxText.toString()));
        assertEquals(131072, pMax.payloadBytes() - 17);
        assertEquals(131_089, pMax.payloadBytes());
        assertEquals(131_090, pMax.wireBytes());
        assertEquals(SpeakerActionFragments.MAX_FRAGMENTS, SpeakerActionFragments.MAX_FRAGMENTS);
        assertEquals(5, SpeakerActionFragments.MAX_FRAGMENTS);
        assertEquals(SpeakerActionFragments.MAX_FRAGMENTS,
            SpeakerActionFragments.chunkCount(pMax.payloadBytes()));
        assertEquals(16 + 28672, SpeakerActionFragments.FRAGMENT_HEADER_BYTES
            + SpeakerActionFragments.CHUNK_BYTES);
        assertEquals(28_689, SpeakerActionFragments.FRAGMENT_MAX_WIRE_BYTES);
        for (int i = 0; i < 5; i++) {
            int wire = SpeakerActionFragments.fragmentWireBytes(i, pMax.payloadBytes());
            assertTrue("单片载荷不得超过 28 689", wire <= SpeakerActionFragments.FRAGMENT_MAX_WIRE_BYTES);
            assertTrue("单片载荷必须落在 32 767 内", wire <= 32_767);
        }
        assertEquals(16_401,
            SpeakerActionFragments.fragmentWireBytes(4, pMax.payloadBytes())
                - 1 - SpeakerActionFragments.FRAGMENT_HEADER_BYTES);
    }

    @Test
    public void splitEncodesAndReassemblesOutOfOrder() {
        List<String> names = maxNames(87);
        PacketSpeakerAction original = PacketSpeakerAction.tracks(POS, names);
        byte[] payload = original.encodePayload();
        assertEquals(original.payloadBytes(), payload.length);

        List<SpeakerActionFragment> parts = SpeakerActionFragments.split(payload, 0x12345678);
        assertEquals(2, parts.size());
        assertEquals(0x12345678, parts.get(0).transferId());
        assertEquals(payload.length, parts.get(0).totalLength());
        assertEquals(0, parts.get(0).index());
        assertEquals(1, parts.get(1).index());
        assertEquals(28672, parts.get(0).data().length);
        assertEquals(payload.length - 28672, parts.get(1).data().length);

        SpeakerActionFragment[] decoded = new SpeakerActionFragment[parts.size()];
        for (int i = 0; i < parts.size(); i++) {
            SpeakerActionFragment part = parts.get(i);
            ByteBuf buffer = Unpooled.buffer();
            part.toBytes(buffer);
            int bodyBytes = buffer.readableBytes();
            assertEquals("toBytes = 头 16 + 本片数据",
                SpeakerActionFragments.FRAGMENT_HEADER_BYTES + part.data().length, bodyBytes);
            assertEquals("整条 Forge 载荷（含判别器）应等于 fragmentWireBytes",
                SpeakerActionFragments.fragmentWireBytes(i, payload.length), 1 + bodyBytes);
            SpeakerActionFragment parsed = new SpeakerActionFragment();
            parsed.fromBytes(buffer);
            assertNull(parsed.malformed());
            assertEquals(part.transferId(), parsed.transferId());
            assertEquals(part.totalLength(), parsed.totalLength());
            assertEquals(part.index(), parsed.index());
            assertArrayEquals(part.data(), parsed.data());
            decoded[i] = parsed;
            buffer.release();
        }

        SpeakerActionReassembler reassembler = new SpeakerActionReassembler();
        UUID player = UUID.randomUUID();
        SpeakerActionReassembler.Outcome first = reassembler.accept(player, "steve", decoded[1], 1000L);
        assertEquals(SpeakerActionReassembler.Outcome.Kind.PARTIAL, first.kind());
        SpeakerActionReassembler.Outcome second = reassembler.accept(player, "steve", decoded[0], 1001L);
        assertEquals(SpeakerActionReassembler.Outcome.Kind.COMPLETE, second.kind());
        assertArrayEquals("乱序重组后必须与原始正文逐字节相同", payload, second.payload());

        PacketSpeakerAction back = PacketSpeakerAction.decodePayload(second.payload());
        assertNull(back.malformed());
        assertEquals(original.pos(), back.pos());
        assertEquals(original.action(), back.action());
        assertEquals(original.value(), back.value());
        assertEquals(original.text(), back.text());
        assertEquals(0, reassembler.sweepExpired(1002L));
    }

    @Test
    public void fragmentParsingRejectsMalformedBounds() {
        assertMalformed(shortBuffer(15), "字段小于 16");
        assertMalformed(headerOnly(1, 0, 0, 100), "总长为 0");
        assertMalformed(headerOnly(1, -5, 0, 100), "总长为负");
        assertMalformed(headerOnly(1, SpeakerActionFragments.MAX_FRAGMENTED_PAYLOAD_BYTES + 1, 0, 0),
            "总长超上限");
        assertMalformed(headerOnly(1, 58, -1, 58), "片号为负");
        assertMalformed(headerOnly(1, 58, 1, 58), "片号越界");
        assertMalformed(headerOnly(1, 58, 0, 57), "片长与应有值不符");
        assertMalformed(headerOnly(1, SpeakerActionFragments.CHUNK_BYTES + 1, 1, 2),
            "末片长度越界");
        assertMalformed(fragmentBuffer(1, 100, 0, 100, 50), "数据不足");

        ByteBuf ok = fragmentBuffer(1, 100, 0, 100, 100);
        SpeakerActionFragment parsed = new SpeakerActionFragment();
        parsed.fromBytes(ok);
        assertNull(parsed.malformed());
        assertEquals(100, parsed.data().length);
        assertEquals(1, parsed.transferId());
        assertEquals(100, parsed.totalLength());
        assertEquals(0, parsed.index());
        ok.release();
    }

    @Test
    public void reassemblerDropsDuplicatesMismatchesAndMalformedFragments() {
        SpeakerActionReassembler r = new SpeakerActionReassembler();
        UUID player = UUID.randomUUID();
        int total = SpeakerActionFragments.CHUNK_BYTES + 1;
        byte[] first = new byte[SpeakerActionFragments.CHUNK_BYTES];
        Arrays.fill(first, (byte) 7);
        byte[] second = new byte[] {9};
        SpeakerActionFragment f0 = new SpeakerActionFragment(5, total, 0, first);
        SpeakerActionFragment f1 = new SpeakerActionFragment(5, total, 1, second);

        assertEquals("no-player", r.accept(null, "steve", f0, 0L).reason());
        assertEquals("empty", r.accept(player, "steve", null, 0L).reason());

        SpeakerActionFragment malformed = new SpeakerActionFragment();
        malformed.fromBytes(shortBuffer(5));
        assertEquals("malformed", r.accept(player, "steve", malformed, 0L).reason());
        SpeakerActionFragment badGeometry = new SpeakerActionFragment(5, 100, 0, new byte[99]);
        assertEquals("geometry", r.accept(player, "steve", badGeometry, 0L).reason());

        // 重复片号：整份丢弃，重新收齐可以完成
        assertEquals(SpeakerActionReassembler.Outcome.Kind.PARTIAL,
            r.accept(player, "steve", f0, 100L).kind());
        SpeakerActionReassembler.Outcome dup = r.accept(player, "steve", f0, 101L);
        assertEquals(SpeakerActionReassembler.Outcome.Kind.DROPPED, dup.kind());
        assertEquals("duplicate", dup.reason());
        assertEquals(SpeakerActionReassembler.Outcome.Kind.PARTIAL,
            r.accept(player, "steve", f0, 102L).kind());
        SpeakerActionReassembler.Outcome done = r.accept(player, "steve", f1, 103L);
        assertEquals(SpeakerActionReassembler.Outcome.Kind.COMPLETE, done.kind());

        // 同一传输号总长对不上：丢弃
        assertEquals(SpeakerActionReassembler.Outcome.Kind.PARTIAL,
            r.accept(player, "steve", new SpeakerActionFragment(9, total, 0, first), 200L).kind());
        SpeakerActionFragment mismatch = new SpeakerActionFragment(9, 100, 0, new byte[100]);
        SpeakerActionReassembler.Outcome mismatchOutcome = r.accept(player, "steve", mismatch, 201L);
        assertEquals(SpeakerActionReassembler.Outcome.Kind.DROPPED, mismatchOutcome.kind());
        assertEquals("mismatch", mismatchOutcome.reason());
    }

    @Test
    public void reassemblerTimesOutAndForgetsOnLogout() {
        SpeakerActionReassembler r = new SpeakerActionReassembler();
        UUID player = UUID.randomUUID();
        int total = SpeakerActionFragments.CHUNK_BYTES + 1;
        byte[] first = new byte[SpeakerActionFragments.CHUNK_BYTES];
        byte[] second = new byte[] {3};
        SpeakerActionFragment f0 = new SpeakerActionFragment(1, total, 0, first);
        SpeakerActionFragment f1 = new SpeakerActionFragment(1, total, 1, second);

        assertEquals(SpeakerActionReassembler.Outcome.Kind.PARTIAL,
            r.accept(player, "steve", f0, 0L).kind());
        assertEquals("恰好 30000ms 不算超时", 0, r.sweepExpired(30_000L));
        assertEquals("超过 30000ms 应丢弃", 1, r.sweepExpired(30_001L));
        assertEquals("超时后再收单片不得完成",
            SpeakerActionReassembler.Outcome.Kind.PARTIAL,
            r.accept(player, "steve", f1, 30_002L).kind());

        // accept 时也会先清理超时传输
        assertEquals(SpeakerActionReassembler.Outcome.Kind.PARTIAL,
            r.accept(player, "steve", f0, 100_000L).kind());
        assertEquals("超时清理后同一片只能作为新传输（仍缺另一片）",
            SpeakerActionReassembler.Outcome.Kind.PARTIAL,
            r.accept(player, "steve", f1, 130_001L).kind());

        r.forget(player);
        assertEquals(0, r.sweepExpired(130_002L));
        assertEquals(SpeakerActionReassembler.Outcome.Kind.PARTIAL,
            r.accept(player, "steve", f0, 130_003L).kind());
        r.reset();
        assertEquals(0, r.sweepExpired(130_004L));
    }

    @Test
    public void reassemblerEnforcesTransferByteAndPlayerLimits() {
        int total = SpeakerActionFragments.CHUNK_BYTES + 1;
        byte[] first = new byte[SpeakerActionFragments.CHUNK_BYTES];

        SpeakerActionReassembler r = new SpeakerActionReassembler();
        UUID player = UUID.randomUUID();
        for (int id = 1; id <= SpeakerActionReassembler.MAX_TRANSFERS_PER_PLAYER; id++) {
            assertEquals(SpeakerActionReassembler.Outcome.Kind.PARTIAL,
                r.accept(player, "steve", new SpeakerActionFragment(id, total, 0, first), 0L).kind());
        }
        SpeakerActionReassembler.Outcome overTransfers = r.accept(player, "steve",
            new SpeakerActionFragment(SpeakerActionReassembler.MAX_TRANSFERS_PER_PLAYER + 5,
                total, 0, first), 0L);
        assertEquals(SpeakerActionReassembler.Outcome.Kind.DROPPED, overTransfers.kind());
        assertEquals("overflow", overTransfers.reason());

        // 每玩家预留字节上限：两份满编正文后，再来一份小传输也超限
        SpeakerActionReassembler r2 = new SpeakerActionReassembler();
        UUID p2 = UUID.randomUUID();
        int big = SpeakerActionFragments.MAX_FRAGMENTED_PAYLOAD_BYTES;
        assertEquals(SpeakerActionReassembler.Outcome.Kind.PARTIAL,
            r2.accept(p2, "alex", new SpeakerActionFragment(1, big, 0, first), 0L).kind());
        assertEquals(SpeakerActionReassembler.Outcome.Kind.PARTIAL,
            r2.accept(p2, "alex", new SpeakerActionFragment(2, big, 0, first), 0L).kind());
        SpeakerActionReassembler.Outcome overBytes = r2.accept(p2, "alex",
            new SpeakerActionFragment(3, total, 0, first), 0L);
        assertEquals(SpeakerActionReassembler.Outcome.Kind.DROPPED, overBytes.kind());
        assertEquals("overflow", overBytes.reason());

        // 玩家数上限 256
        SpeakerActionReassembler r3 = new SpeakerActionReassembler();
        for (int i = 0; i < SpeakerActionReassembler.MAX_PLAYERS; i++) {
            UUID p = new UUID(0L, (long) i);
            assertEquals(SpeakerActionReassembler.Outcome.Kind.PARTIAL,
                r3.accept(p, "p" + i, new SpeakerActionFragment(1, total, 0, first), 0L).kind());
        }
        SpeakerActionReassembler.Outcome overPlayers = r3.accept(
            new UUID(1L, 0L), "extra", new SpeakerActionFragment(1, total, 0, first), 0L);
        assertEquals(SpeakerActionReassembler.Outcome.Kind.DROPPED, overPlayers.kind());
        assertEquals("overflow", overPlayers.reason());
    }

    // ------------------------------------------------------------------ helpers

    private static List<String> maxNames(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 124; i++) {
            sb.append('中');
        }
        sb.append(".ogg");
        String name = sb.toString();
        assertEquals(376, name.getBytes(StandardCharsets.UTF_8).length);
        List<String> names = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) {
            names.add(name);
        }
        return names;
    }

    private static ByteBuf shortBuffer(int bytes) {
        ByteBuf buffer = Unpooled.buffer();
        buffer.writeBytes(new byte[bytes]);
        return buffer;
    }

    private static ByteBuf headerOnly(int transferId, int totalLength, int index, int length) {
        ByteBuf buffer = Unpooled.buffer();
        buffer.writeInt(transferId);
        buffer.writeInt(totalLength);
        buffer.writeInt(index);
        buffer.writeInt(length);
        return buffer;
    }

    private static ByteBuf fragmentBuffer(int transferId, int totalLength, int index,
                                          int declaredLength, int writtenDataBytes) {
        ByteBuf buffer = headerOnly(transferId, totalLength, index, declaredLength);
        if (writtenDataBytes > 0) {
            buffer.writeBytes(new byte[writtenDataBytes]);
        }
        return buffer;
    }

    private static void assertMalformed(ByteBuf buffer, String why) {
        SpeakerActionFragment parsed = new SpeakerActionFragment();
        parsed.fromBytes(buffer);
        assertNotNull("应判畸形：" + why, parsed.malformed());
        assertEquals("畸形时数据必须为空：" + why, 0, parsed.data().length);
        buffer.release();
    }
}
