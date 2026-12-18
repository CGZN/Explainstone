package com.ginka.explainstone.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.ginka.explainstone.media.Capability;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.testutil.SourceTree;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.relauncher.Side;

import org.junit.Test;

/**
 * 线格式契约：**每一个注册过的包都必须"写出 → 读回 → 再写出"得到同一串字节**，且字段一个不漏。
 *
 * <p>为什么要这样测：包类里没有行为，只有字节。以前它们的正确性靠"进游戏点一遍"，
 * 而"点一遍"只能证明某几跳通的；漏掉一个字段（比如 {@code PacketSpeakerState.listVersion}）
 * 的表现是"列表偶尔串味"，几乎不可能靠手点复现。这里用"再写一遍是否相同"来钉住它：
 * 少写一个字段、多写一个字段、读的顺序错位，都会让第二串字节与第一串不同。
 *
 * <p>表的完备性同样在这里查：{@code net} 下每个实现 {@link IMessage} 的 {@code Packet*} 类
 * 都必须在 {@link PacketIds#ENTRIES} 里，且 id 唯一、不复用退役号、不越界。加一条新包忘了登记，
 * 这里当场红——而不是等到对端把判别器当未知 id 丢掉。
 */
public class PacketWireTest {

    private static final String SHA1 = "0123456789abcdef0123456789abcdef01234567";

    private static TrackId id() {
        TrackId parsed = TrackId.parseOrNull(SHA1);
        assertNotNull("测试用的 sha1 必须能解析", parsed);
        return parsed;
    }

    // ------------------------------------------------------------------ 表本身

    @Test
    public void idsAreUniqueAndInRange() {
        Set<Integer> seen = new HashSet<Integer>();
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            assertTrue(entry.name() + " 的 id 必须在 0..255（判别器在线上一字节）", entry.id >= 0 && entry.id <= 255);
            assertTrue("id " + entry.id + " 被两条包共用：" + entry.name(), seen.add(entry.id));
            assertNotNull(entry.name() + " 缺方向", entry.side);
        }
    }

    /** 退役的号一个都不许拿回来：复用会让"旧端 + 新端"的错配从崩溃变成灵异。 */
    @Test
    public void retiredIdsStayFree() {
        Set<Integer> used = new HashSet<Integer>();
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            used.add(entry.id);
        }
        for (int retired : PacketIds.RETIRED) {
            assertTrue("退役 id " + retired + " 又被注册了", !used.contains(retired));
        }
    }

    /** 每个 {@code Packet*} 类都在表里：加包忘了登记会在这里红。 */
    @Test
    public void everyPacketClassIsRegistered() throws Exception {
        File dir = new File(SourceTree.mainJava(), "com/ginka/explainstone/net");
        assertTrue("找不到 net 包源码目录：" + dir.getAbsolutePath(), dir.isDirectory());
        File[] files = dir.listFiles();
        assertNotNull(files);
        Set<String> registered = new HashSet<String>();
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            registered.add(entry.name());
        }
        List<String> missing = new ArrayList<String>();
        for (File file : files) {
            String name = file.getName();
            if (!name.startsWith("Packet") || !name.endsWith(".java")) {
                continue;
            }
            String simple = name.substring(0, name.length() - ".java".length());
            String text = read(file);
            if (!text.contains("implements IMessage")) {
                continue;
            }
            if (!registered.contains(simple)) {
                missing.add(simple);
            }
        }
        assertTrue("这些包实现了 IMessage 却没进 PacketIds.ENTRIES：" + missing, missing.isEmpty());
    }

    /** 样本必须覆盖表里的每一条：否则"往返全绿"只是覆盖了其中一部分。 */
    @Test
    public void samplesCoverEveryEntry() {
        Set<String> sampled = new HashSet<String>();
        for (IMessage message : samples()) {
            sampled.add(message.getClass().getSimpleName());
        }
        List<String> missing = new ArrayList<String>();
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            if (!sampled.contains(entry.name())) {
                missing.add(entry.name());
            }
        }
        assertTrue("这些包还没有往返样本：" + missing, missing.isEmpty());
        assertEquals("样本里有表外的包（多写了一条？）", PacketIds.ENTRIES.length, sampled.size());
    }

    // ------------------------------------------------------------------ 往返

    @Test
    public void everyRegisteredPacketRoundTrips() throws Exception {
        for (IMessage out : samples()) {
            assertRoundTrip(out);
        }
    }

    /**
     * 写出 → 读回 → 再写出，两串字节必须一致；读完不许剩字节（剩了说明读端漏字段，
     * 下一批就会错位）。
     */
    private static void assertRoundTrip(IMessage out) throws Exception {
        String name = out.getClass().getSimpleName();
        ByteBuf buffer = Unpooled.buffer();
        try {
            out.toBytes(buffer);
            byte[] first = new byte[buffer.writerIndex()];
            buffer.getBytes(0, first, 0, first.length);
            buffer.readerIndex(0);

            IMessage in = out.getClass().getConstructor().newInstance();
            in.fromBytes(buffer);
            assertEquals(name + " 读完之后还剩字节：读端漏了字段", 0, buffer.readableBytes());

            ByteBuf again = Unpooled.buffer();
            try {
                in.toBytes(again);
                byte[] second = new byte[again.writerIndex()];
                again.getBytes(0, second, 0, second.length);
                assertArrayEquals(name + " 往返后字节不同（字段没写到线上，或读的顺序错）",
                    first, second);
            } finally {
                again.release();
            }
            assertSameFields(name, out, in);
        } finally {
            buffer.release();
        }
    }

    /** 逐字段比对（{@code malformed} 不参与：它是解析结果，不是线上字段）。 */
    private static void assertSameFields(String name, Object out, Object in) throws Exception {
        for (Field field : out.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            if ("malformed".equals(field.getName())) {
                continue;
            }
            field.setAccessible(true);
            Object a = field.get(out);
            Object b = field.get(in);
            String label = name + "." + field.getName();
            if (a instanceof byte[]) {
                assertArrayEquals(label, (byte[]) a, (byte[]) b);
            } else if (a instanceof List) {
                // TrackEntry 没有 equals：用 toString 比内容，足够钉住"线上带回了同样的东西"
                assertEquals(label, String.valueOf(a), String.valueOf(b));
            } else {
                assertEquals(label, a, b);
            }
        }
    }

    /**
     * 每条包一份"字段都填满"的样本。
     *
     * <p>填满是有意的：默认值（0 / 空串 / 空表）往返也"相等"，但它们证明不了"这个字段真的上线了"。
     */
    static List<IMessage> samples() {
        List<IMessage> samples = new ArrayList<IMessage>();
        BlockPos pos = new BlockPos(12, 64, -7);
        TrackId id = id();

        samples.add(new PacketSpeakerAction(pos, PacketSpeakerAction.SET_TRACKS, 3, "a.ogg\nb.ogg"));
        samples.add(new PacketSpeakerState(pos, PlaybackState.PLAYING, true, 1234L, 65000L, 2,
            80, 48, (byte) 1, 5, 9, 777L, 700L, "Steve"));
        samples.add(new PacketClientHello(Protocol.PROTOCOL_VERSION, "5.0.0",
            Capability.CURRENT_CLIENT));
        samples.add(new PacketServerHello(Protocol.PROTOCOL_VERSION, 3, Protocol.SESSION_NONE));
        samples.add(catalogDigest(id));
        samples.add(new PacketCatalogRequest(41, Capability.CURRENT_CLIENT));
        samples.add(new PacketUploadQuery(id, "歌.ogg", 1234L, true, 7));
        samples.add(new PacketUploadChunk(id, 3, new byte[] {1, 2, 3, 4}));
        samples.add(new PacketUploadDone(id));
        samples.add(new PacketFileRequest(id, 3));
        samples.add(new PacketFileChunk(id, 4096L, 3, new byte[] {9, 8, 7}));
        samples.add(new PacketUploadReply(PacketUploadReply.DONE, "歌.ogg", 2048L, 11L).token(31));
        samples.add(new PacketOpenSpeaker(pos, Protocol.SOURCE_BLOCK));
        samples.add(new PacketPlaylistCommitted(pos, Arrays.asList("a.ogg", "b.ogg")));
        samples.add(new PacketSyncRequest(pos, 12, 345L));
        samples.add(new PacketSyncState(pos, 12, PlaybackState.PAUSED, 100L, 200L, 3,
            400L, 390L, 355L));
        samples.add(new PacketRejected(PacketRejected.TRACKS_TOO_LONG, "999/512"));
        samples.add(speakerList(pos));
        samples.add(new PacketAdminAction("adopt", "target"));
        samples.add(deletedList(id));
        samples.add(new PacketDeletedRequest());
        return samples;
    }

    /**
     * **最小合法包**也要能往返：字段全填满的样本测不出"长度下限算错"。
     *
     * <p>这一组专门钉 5.0.0 交付当天踩到的一次：{@code PacketSpeakerState} 的读端守卫按
     * "operator 是 4 字节长度前缀"算成 67，而 {@code ByteBufUtils} 用的是 **varint**（空串 1 字节），
     * 于是"上一次操作者未知"的正常快照（64 字节）被整份丢掉，症状是界面显示「已不在目录」
     * 却还在出声——服务端明明发了 STOPPED，客户端把它当畸形包扔了。
     *
     * <p>所以这里每条都取"空串 / 空表 / 全零"，让每个包的线上长度落到最小。守卫只要算大一个字节，
     * 这组就会红。
     */
    @Test
    public void smallestLegitimatePacketsRoundTrip() throws Exception {
        for (IMessage out : minimalSamples()) {
            assertRoundTrip(out);
        }
    }

    private static List<IMessage> minimalSamples() {
        List<IMessage> samples = new ArrayList<IMessage>();
        BlockPos pos = new BlockPos(0, 0, 0);
        TrackId id = id();

        samples.add(new PacketSpeakerAction(pos, (byte) 0, 0, ""));
        // 64 字节：47 个固定字段 + 两个 long + 空 operator 的 1 字节 varint 前缀
        samples.add(new PacketSpeakerState(pos, PlaybackState.STOPPED, false, 0L, 0L, 0,
            0, 0, (byte) 0, 0, 0, 0L, 0L, ""));
        samples.add(new PacketClientHello(Protocol.PROTOCOL_VERSION, "", Capability.NONE));
        samples.add(new PacketServerHello(0, 0, 0));
        samples.add(new PacketCatalogRequest(0, 0));
        samples.add(new PacketUploadQuery(id, "", 0L, false, 0));
        samples.add(new PacketUploadChunk(id, 0, new byte[0]));
        samples.add(new PacketUploadDone(id));
        samples.add(new PacketFileRequest(id, 0));
        samples.add(new PacketFileChunk(id, 0L, 0, new byte[0]));
        samples.add(new PacketUploadReply(PacketUploadReply.NO_SESSION, "", 0L, 0L));
        samples.add(new PacketOpenSpeaker(pos, Protocol.SOURCE_BLOCK));
        samples.add(new PacketPlaylistCommitted(pos, Arrays.<String>asList()));
        samples.add(new PacketSyncRequest(pos, 0, 0L));
        samples.add(new PacketSyncState(pos, 0, PlaybackState.STOPPED, 0L, 0L, 0, 0L, 0L, 0L));
        samples.add(new PacketRejected(PacketRejected.MALFORMED, ""));
        samples.add(new PacketAdminAction("", ""));
        samples.add(new PacketDeletedRequest());
        samples.add(emptySpeakerList(pos));
        samples.add(emptyCatalogDigest());
        samples.add(emptyDeletedList());
        return samples;
    }

    private static PacketSpeakerList emptySpeakerList(BlockPos pos) {
        PacketSpeakerList list = new PacketSpeakerList();
        set(list, "pos", pos);
        set(list, "version", 0);
        set(list, "total", 0);
        set(list, "offset", 0);
        set(list, "names", Arrays.<String>asList());
        return list;
    }

    private static PacketCatalogDigest emptyCatalogDigest() {
        PacketCatalogDigest digest = new PacketCatalogDigest();
        set(digest, "version", 0);
        set(digest, "total", 0);
        set(digest, "offset", 0);
        set(digest, "entries", new ArrayList<TrackEntry>());
        return digest;
    }

    private static PacketDeletedList emptyDeletedList() {
        PacketDeletedList list = new PacketDeletedList();
        set(list, "version", 0);
        set(list, "ids", new ArrayList<TrackId>());
        return list;
    }

    /** {@code PacketCatalogDigest} 的构造器是私有的：按字段填满，和线上那一份等价。 */
    private static PacketCatalogDigest catalogDigest(TrackId id) {
        PacketCatalogDigest digest = new PacketCatalogDigest();
        List<TrackEntry> entries = new ArrayList<TrackEntry>();
        entries.add(new TrackEntry(id, "歌.ogg", 1024L, 5000L, Codec.VORBIS));
        entries.add(new TrackEntry(id, "second.ogg", 2048L, 9000L, Codec.OPUS));
        set(digest, "version", 42);
        set(digest, "total", 2);
        set(digest, "offset", 0);
        set(digest, "entries", entries);
        return digest;
    }

    private static PacketSpeakerList speakerList(BlockPos pos) {
        PacketSpeakerList list = new PacketSpeakerList();
        set(list, "pos", pos);
        set(list, "version", 7);
        set(list, "total", 2);
        set(list, "offset", 0);
        set(list, "names", Arrays.asList("a.ogg", "b.ogg"));
        return list;
    }

    private static PacketDeletedList deletedList(TrackId id) {
        PacketDeletedList list = new PacketDeletedList();
        set(list, "version", 3);
        set(list, "ids", Arrays.asList(id));
        return list;
    }

    /** 私有字段直接写：这些类的构造器要么私有、要么参数顺序与线上顺序无关。 */
    private static void set(Object target, String field, Object value) {
        try {
            Field declared = target.getClass().getDeclaredField(field);
            declared.setAccessible(true);
            declared.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("测试样本设置字段失败：" + target.getClass().getSimpleName()
                + "." + field, e);
        }
    }

    private static String read(File file) throws Exception {
        byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 方向与类名的对照：C→S 的都是"客户端发"，S→C 的都是"客户端收"，写反了会一条包都收不到。 */
    @Test
    public void directionsMatchTheTable() {
        int toServer = 0;
        int toClient = 0;
        for (PacketIds.Entry entry : PacketIds.ENTRIES) {
            if (entry.side == Side.SERVER) {
                toServer++;
            } else {
                toClient++;
            }
        }
        assertEquals("C→S 的条数变了：确认是不是漏登记/多登记", 10, toServer);
        assertEquals("S→C 的条数变了：确认是不是漏登记/多登记", 11, toClient);
    }
}
