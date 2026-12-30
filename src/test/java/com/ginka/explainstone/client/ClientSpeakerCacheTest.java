package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.util.math.BlockPos;

import org.junit.Test;

import com.ginka.explainstone.net.PacketSpeakerList;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;

/**
 * {@code ClientSpeakerCache.Snapshot} 的下标语义。
 *
 * <p>钉的是"快照先到、名单后到"这条**必然**路径：进世界 / 换维度时先收状态快照，再按版本号去拉名单，
 * 那一刻本地名单是空的。若把服务端给的 {@code current} 夹成 0 并就此记住，名单到齐后
 * {@code withTracks} 用这个 0 重算，就永远得到第 1 首——玩家听到的不是大家在听的那首，
 * 而 5 秒对账只校位置、不校曲目，纠正不了。
 */
public class ClientSpeakerCacheTest {

    private static ClientSpeakerCache.Snapshot snapshot(int current, List<String> tracks) {
        return new ClientSpeakerCache.Snapshot(PlaybackState.PLAYING, true, 1000L, 600000L,
            current, 100, 32, PlayMode.SEQUENCE, tracks, 10L, 10L, 10L, 0L, "");
    }

    @Test
    public void lateTracksKeepTheServedIndex() {
        ClientSpeakerCache.Snapshot early = snapshot(2, Collections.<String>emptyList());
        assertEquals("名单还没到时先按第 1 首显示", 0, early.current);
        assertNull(early.currentTrack());

        ClientSpeakerCache.Snapshot full =
            early.withTracks(Arrays.asList("a.ogg", "b.ogg", "c.ogg"));
        assertEquals("名单到齐后必须回到第 3 首，而不是第 1 首", 2, full.current);
        assertEquals("c.ogg", full.currentTrack());
    }

    @Test
    public void shrinkingListStillClamps() {
        ClientSpeakerCache.Snapshot early = snapshot(4,
            Arrays.asList("a.ogg", "b.ogg", "c.ogg", "d.ogg", "e.ogg"));
        ClientSpeakerCache.Snapshot shrunk = early.withTracks(Arrays.asList("a.ogg", "b.ogg"));
        assertEquals(1, shrunk.current);
        assertEquals("b.ogg", shrunk.currentTrack());
    }

    @Test
    public void emptyTracksResetToZero() {
        ClientSpeakerCache.Snapshot early = snapshot(3, Arrays.asList("a.ogg", "b.ogg"));
        ClientSpeakerCache.Snapshot emptied = early.withTracks(Collections.<String>emptyList());
        assertEquals(0, emptied.current);
        assertNull(emptied.currentTrack());
    }

    /**
     * 名单版本连续变化（例如有人反复改列表，状态快照带着新版本一个接一个到）时，
     * 客户端不能每个版本各发一条 REQUEST_LIST：2 秒内只发一条，到点由 tick 补拉最新版。
     */
    @Test
    public void rapidVersionChangesDoNotStormRequests() throws Exception {
        final List<BlockPos> sent = new ArrayList<BlockPos>();
        ClientSpeakerCache.RequestSender previous = ClientSpeakerCache.SENDER;
        ClientSpeakerCache.SENDER = new ClientSpeakerCache.RequestSender() {
            @Override
            public void sendRequest(BlockPos pos) {
                sent.add(pos);
            }
        };
        try {
            ClientSpeakerCache.clear();
            BlockPos pos = new BlockPos(1, 64, 2);
            ClientSpeakerCache.requestListIfStale(pos, 1, 1000L);
            assertEquals("第一个版本应立即请求一次", 1, sent.size());
            for (int v = 2; v <= 8; v++) {
                ClientSpeakerCache.requestListIfStale(pos, v, 1000L + (v - 1) * 10L);
            }
            assertEquals("2 秒节流窗口内版本连续变化不得再发请求", 1, sent.size());
            ClientSpeakerCache.tick(2999L);
            assertEquals("还没到间隔：tick 也不补发", 1, sent.size());
            ClientSpeakerCache.tick(3000L);
            assertEquals("间隔到点：tick 补发一条请求最新版", 2, sent.size());
            assertEquals(pos, sent.get(1));

            // 客户端在此之前已收到快照（名单只接受有快照的坐标）
            cacheMap().put(pos, snapshot(0, Collections.<String>emptyList()));
            // 服务端按最新版回一份完整名单（1 首）：拼完后不再请求
            ClientSpeakerCache.acceptList(listPacket(pos, 8, 0, 1, "a.ogg"));
            ClientSpeakerCache.requestListIfStale(pos, 8, 9000L);
            assertEquals("同一版本拼完整后不再请求", 2, sent.size());
        } finally {
            ClientSpeakerCache.SENDER = previous;
            ClientSpeakerCache.clear();
        }
    }

    /** G9-I2：没有先收到状态快照的坐标不能建立名单缓存（防按任意坐标灌 LISTS）。 */
    @Test
    public void listWithoutSnapshotIsDropped() throws Exception {
        ClientSpeakerCache.clear();
        try {
            BlockPos pos = new BlockPos(4, 64, 5);
            ClientSpeakerCache.acceptList(listPacket(pos, 1, 0, 1, "a.ogg"));
            assertTrue("没有快照时不得建立名单缓存", listsMap().isEmpty());
        } finally {
            ClientSpeakerCache.clear();
        }
    }

    /** G9-I2：大量坐标的名单请求也受坐标上限约束，孤儿名单可被一次清掉。 */
    @Test
    public void listTableIsBoundedAndOrphansArePruned() throws Exception {
        ClientSpeakerCache.RequestSender previous = ClientSpeakerCache.SENDER;
        final int[] sent = {0};
        ClientSpeakerCache.SENDER = new ClientSpeakerCache.RequestSender() {
            @Override
            public void sendRequest(BlockPos pos) {
                sent[0]++;
            }
        };
        try {
            ClientSpeakerCache.clear();
            int count = ClientSpeakerCache.MAX_ENTRIES + 64;
            for (int i = 0; i < count; i++) {
                ClientSpeakerCache.requestListIfStale(new BlockPos(i, 64, 0), 1, 1000L);
            }
            assertTrue("名单缓存不能超过坐标上限：" + listsMap().size(),
                listsMap().size() <= ClientSpeakerCache.MAX_ENTRIES);
            assertTrue("每个坐标都应发出过请求", sent[0] > 0);

            ClientSpeakerCache.pruneOrphanLists();
            assertTrue("没有快照的名单孤儿应被清理", listsMap().isEmpty());
        } finally {
            ClientSpeakerCache.SENDER = previous;
            ClientSpeakerCache.clear();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<BlockPos, Object> listsMap() throws Exception {
        return mapField("LISTS");
    }

    @SuppressWarnings("unchecked")
    private static Map<BlockPos, Object> cacheMap() throws Exception {
        return mapField("CACHE");
    }

    @SuppressWarnings("unchecked")
    private static Map<BlockPos, Object> mapField(String name) throws Exception {
        Field field = ClientSpeakerCache.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Map<BlockPos, Object>) field.get(null);
    }

    private static PacketSpeakerList listPacket(BlockPos pos, int version, int offset, int total,
                                                String... names) {
        ByteBuf buffer = Unpooled.buffer();
        buffer.writeLong(pos.toLong());
        buffer.writeInt(version);
        buffer.writeInt(total);
        buffer.writeInt(offset);
        buffer.writeInt(names.length);
        for (String name : names) {
            byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
            buffer.writeInt(bytes.length);
            buffer.writeBytes(bytes);
        }
        PacketSpeakerList packet = new PacketSpeakerList();
        packet.fromBytes(buffer);
        return packet;
    }
}
