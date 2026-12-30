package com.ginka.explainstone.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.Test;

import com.ginka.explainstone.logic.DeletedView;
import com.ginka.explainstone.logic.TrackNames;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.ByteBufUtils;

/**
 * G.9 协议解析层的边界修复：
 * <ul>
 *   <li>G9-I5：删除账本负条数不是合法空账本，整份判畸形并保留旧版本；</li>
 *   <li>G9-I7：曲名必须原样通过 {@link TrackNames#sanitize}（控制字符 / § / 路径符拒收）；
 *       状态快照的时间、音量、范围、tick 钳到合法区间，operator 清洗后只用于显示；</li>
 *   <li>G9-I8：房主判定空 owner 不放行，名字大小写不敏感。</li>
 * </ul>
 */
public class PacketValidationTest {

    private static final TrackId ID = TrackId.parseOrNull(
        "0123456789abcdef0123456789abcdef01234567");

    @Test
    public void deletedListRejectsNegativeCountAndExtremeCount() {
        int[] badCounts = {-1, -2, Integer.MIN_VALUE, DeletedView.MAX_IDS + 1};
        for (int count : badCounts) {
            ByteBuf buffer = Unpooled.buffer();
            buffer.writeInt(5);
            buffer.writeInt(count);
            PacketDeletedList packet = new PacketDeletedList();
            packet.fromBytes(buffer);
            assertNotNull("条数 " + count + " 应判畸形", packet.malformed());
            assertEquals("版本 -1 让客户端保留手上那份", -1, packet.version());
            assertTrue(packet.ids().isEmpty());
        }

        ByteBuf zero = Unpooled.buffer();
        zero.writeInt(5);
        zero.writeInt(0);
        PacketDeletedList empty = new PacketDeletedList();
        empty.fromBytes(zero);
        assertNull("空账本仍是合法包", empty.malformed());
        assertEquals(5, empty.version());
        assertTrue(empty.ids().isEmpty());
    }

    @Test
    public void catalogDigestRejectsInvalidEntryNameAndFallsBackToAnnounce() {
        String[] badNames = {
            "bad\u00A7.ogg", "../escape.ogg", "bad:name.ogg", "bad\u0001.ogg", "noext.txt"
        };
        for (String name : badNames) {
            PacketCatalogDigest packet = catalogDigestWithName(name);
            assertNotNull("名字不合法应整批作废: " + name, packet.malformed());
            assertTrue(packet.entries().isEmpty());
            assertEquals("畸形目录包退化成 ANNOUNCE",
                PacketCatalogDigest.ANNOUNCE, packet.total());
        }

        PacketCatalogDigest ok = catalogDigestWithName("ok.ogg");
        assertNull(ok.malformed());
        assertEquals(1, ok.entries().size());
        assertEquals("ok.ogg", ok.entries().get(0).name());
    }

    @Test
    public void playlistCommittedRejectsInvalidName() {
        for (String name : new String[] {"bad\u00A7.ogg", "bad\t.ogg", "../x.ogg"}) {
            PacketPlaylistCommitted packet = playlistWithName(name);
            assertNotNull("名字不合法应判畸形: " + name, packet.malformed());
            assertTrue(packet.tracks().isEmpty());
        }
        PacketPlaylistCommitted ok = playlistWithName("ok.ogg");
        assertNull(ok.malformed());
        assertEquals(1, ok.tracks().size());
        assertEquals("ok.ogg", ok.tracks().get(0));
    }

    @Test
    public void speakerListRejectsInvalidName() {
        for (String name : new String[] {"bad\u00A7.ogg", "bad\u0007.ogg", "dir/song.ogg"}) {
            PacketSpeakerList packet = speakerListWithName(name);
            assertNotNull("名单里的非法曲名应判畸形: " + name, packet.malformed());
            assertTrue(packet.names().isEmpty());
        }
        PacketSpeakerList ok = speakerListWithName("ok.ogg");
        assertNull(ok.malformed());
        assertEquals(1, ok.names().size());
        assertEquals("ok.ogg", ok.names().get(0));
    }

    @Test
    public void speakerStateClampsExtremeFieldsAndSanitizesOperator() {
        PacketSpeakerState packet = speakerState(Long.MAX_VALUE, -5L, 9999, 9999,
            -9L, Long.MIN_VALUE, "\u00A7cOp\u0007");
        assertNull(packet.malformed());
        assertEquals("已播钳到 30 分钟上限", TrackEntry.MAX_DURATION_MS, packet.elapsedMs());
        assertEquals("负时长按未知 0 处理", 0L, packet.durationMs());
        assertEquals("音量上限 100", 100, packet.volume());
        assertEquals("可听范围上限 48", 48, packet.audibleRange());
        assertEquals("负 tick 按 0 处理", 0L, packet.serverTick());
        assertEquals("负锚点按 0 处理", 0L, packet.anchorTick());
        assertEquals("operator 去掉 § 与控制字符", "cOp", packet.operator());

        PacketSpeakerState low = speakerState(-123L, Long.MAX_VALUE, -1, -1, 5L, 6L, "Steve");
        assertNull(low.malformed());
        assertEquals("负已播按 0 处理", 0L, low.elapsedMs());
        assertEquals("超长时长钳到 30 分钟上限",
            TrackEntry.MAX_DURATION_MS, low.durationMs());
        assertEquals("负音量按 0 处理", 0, low.volume());
        assertEquals("负范围按 0 处理", 0, low.audibleRange());
        assertEquals("Steve", low.operator());
    }

    @Test
    public void uploadChunkRejectsNegativeIndexAndOutOfRangeLengthAsMalformed() {
        PacketUploadChunk negativeIndex = uploadChunkWith(-1, 0, new byte[0]);
        assertNotNull("负片号应判畸形", negativeIndex.malformed());
        assertEquals("畸形分片不携带数据", 0, negativeIndex.data().length);

        PacketUploadChunk tooLong = uploadChunkWith(0, ChunkPlan.CHUNK_BYTES + 1, new byte[0]);
        assertNotNull("超长片应判畸形", tooLong.malformed());
        assertEquals(0, tooLong.data().length);

        PacketUploadChunk negativeLength = uploadChunkWith(0, -1, new byte[0]);
        assertNotNull("负长度应判畸形", negativeLength.malformed());
        assertEquals(0, negativeLength.data().length);

        byte[] payload = {1, 2, 3};
        PacketUploadChunk ok = uploadChunkWith(4, payload.length, payload);
        assertNull("合法分片不应被判畸形", ok.malformed());
        assertEquals(4, ok.index());
        assertArrayEquals(payload, ok.data());
    }

    @Test
    public void hostNameRequiresNonEmptyOwnerAndCaseInsensitiveMatch() {
        assertFalse(PacketSpeakerAction.isHostName(null, "alice"));
        assertFalse(PacketSpeakerAction.isHostName("", "alice"));
        assertFalse(PacketSpeakerAction.isHostName("   ", "alice"));
        assertTrue(PacketSpeakerAction.isHostName("Alice", "alice"));
        assertTrue(PacketSpeakerAction.isHostName("bob", "BOB"));
        assertFalse(PacketSpeakerAction.isHostName("alice", "bob"));
        assertFalse(PacketSpeakerAction.isHostName("alice", null));
        assertFalse(PacketSpeakerAction.isHostName(null, null));
    }

    private static PacketUploadChunk uploadChunkWith(int index, int length, byte[] payload) {
        ByteBuf buffer = Unpooled.buffer();
        ByteBufUtils.writeUTF8String(buffer, ID.hex());
        buffer.writeInt(index);
        buffer.writeInt(length);
        buffer.writeBytes(payload);
        PacketUploadChunk packet = new PacketUploadChunk();
        packet.fromBytes(buffer);
        return packet;
    }

    private static PacketCatalogDigest catalogDigestWithName(String name) {
        ByteBuf buffer = Unpooled.buffer();
        buffer.writeInt(1);
        buffer.writeInt(1);
        buffer.writeInt(0);
        buffer.writeInt(1);
        ByteBufUtils.writeUTF8String(buffer, ID.hex());
        ByteBufUtils.writeUTF8String(buffer, name);
        buffer.writeLong(1024L);
        buffer.writeLong(5000L);
        buffer.writeByte(0);
        PacketCatalogDigest packet = new PacketCatalogDigest();
        packet.fromBytes(buffer);
        return packet;
    }

    private static PacketPlaylistCommitted playlistWithName(String name) {
        ByteBuf buffer = Unpooled.buffer();
        buffer.writeLong(new BlockPos(1, 64, 2).toLong());
        buffer.writeInt(1);
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        buffer.writeInt(bytes.length);
        buffer.writeBytes(bytes);
        PacketPlaylistCommitted packet = new PacketPlaylistCommitted();
        packet.fromBytes(buffer);
        return packet;
    }

    private static PacketSpeakerList speakerListWithName(String name) {
        ByteBuf buffer = Unpooled.buffer();
        buffer.writeLong(new BlockPos(1, 64, 2).toLong());
        buffer.writeInt(1);
        buffer.writeInt(1);
        buffer.writeInt(0);
        buffer.writeInt(1);
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        buffer.writeInt(bytes.length);
        buffer.writeBytes(bytes);
        PacketSpeakerList packet = new PacketSpeakerList();
        packet.fromBytes(buffer);
        return packet;
    }

    private static PacketSpeakerState speakerState(long elapsedMs, long durationMs,
                                                   int volume, int audibleRange,
                                                   long serverTick, long anchorTick,
                                                   String operator) {
        ByteBuf buffer = Unpooled.buffer();
        buffer.writeLong(new BlockPos(1, 64, 2).toLong());
        buffer.writeByte(0);
        buffer.writeBoolean(true);
        buffer.writeLong(elapsedMs);
        buffer.writeLong(durationMs);
        buffer.writeInt(0);
        buffer.writeInt(volume);
        buffer.writeInt(audibleRange);
        buffer.writeByte(0);
        buffer.writeInt(0);
        buffer.writeInt(1);
        buffer.writeLong(serverTick);
        buffer.writeLong(anchorTick);
        ByteBufUtils.writeUTF8String(buffer, operator);
        PacketSpeakerState packet = new PacketSpeakerState();
        packet.fromBytes(buffer);
        return packet;
    }
}
