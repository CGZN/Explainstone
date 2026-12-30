package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TestOggPages;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.PacketUploadChunk;
import com.ginka.explainstone.net.PacketUploadDone;
import com.ginka.explainstone.net.PacketUploadQuery;
import com.ginka.explainstone.net.PacketUploadReply;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.mojang.authlib.GameProfile;

import net.minecraft.entity.player.EntityPlayerMP;

/**
 * G9-I4：每人上传配额必须把 **后台收尾中的在途** 算进去，三个入口（Query / Done / applyFinalized）
 * 都要复核；同 tick Done 后立刻再 Query、收尾慢或并发登记时不能绕过 200 MiB / 50 首。
 */
public class UploadStoreQuotaInFlightTest {

    private static final UUID PLAYER_ID =
        UUID.fromString("00000000-0000-0000-0000-0000000000b2");

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;
    private EntityPlayerMP player;
    private final List<Integer> codes = new ArrayList<Integer>();
    private final List<String> texts = new ArrayList<String>();
    private final List<Integer> tokens = new ArrayList<Integer>();

    @BeforeClass
    public static void setUpClass() throws Exception {
        root = CONFIG.root();
    }

    @Before
    public void setUp() throws Exception {
        CatalogStore.reset();
        File dir = new File(root, Explainstone.MODID);
        deleteTree(dir);
        dir.mkdirs();
        ChunkBudget.reset();
        UploadStore.reset();
        player = fakePlayer(PLAYER_ID, "alice");
        UploadStore.setPlayerFinderForTest(new UploadStore.PlayerFinder() {
            @Override
            public EntityPlayerMP find(UUID uuid) {
                return PLAYER_ID.equals(uuid) ? player : null;
            }
        });
        UploadStore.setReplySinkForTest(new UploadStore.ReplySink() {
            @Override
            public void send(EntityPlayerMP target, PacketUploadReply reply, int token) {
                codes.add(Integer.valueOf(reply.code()));
                texts.add(reply.text());
                tokens.add(Integer.valueOf(token));
            }
        });
    }

    @After
    public void tearDown() throws Exception {
        UploadStore.setTaskQueueForTest(null);
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        UploadStore.reset();
        ChunkBudget.reset();
        CatalogStore.reset();
        WriteQueue.flushAndWait(5000L);
    }

    @AfterClass
    public static void tearDownClass() {
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        UploadStore.reset();
        ChunkBudget.reset();
        CatalogStore.reset();
    }

    /** 一页最小 Vorbis：采样率 44100、granule = 44100×5 → 时长 5000ms。 */
    private static byte[] vorbisPage5s() {
        byte[] bytes = new byte[58];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;
        bytes[5] = 0x02;
        long granule = 44100L * 5L;
        for (int i = 0; i < 8; i++) {
            bytes[6 + i] = (byte) (granule >>> (8 * i));
        }
        bytes[14] = 1;
        bytes[26] = 1;
        bytes[27] = 30;
        bytes[28] = 1;
        byte[] magic = "vorbis".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, bytes, 29, magic.length);
        bytes[39] = 2;
        bytes[40] = (byte) 44100;
        bytes[41] = (byte) (44100 >>> 8);
        bytes[42] = (byte) (44100 >>> 16);
        bytes[43] = (byte) (44100 >>> 24);
        bytes[56] = (byte) 0xB8;
        bytes[57] = 1;
        return TestOggPages.seal(bytes);
    }

    private static TrackId idOf(byte[] data) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(data);
        return Hasher.finish(digest);
    }

    private static TrackId hexId(int value) {
        return TrackId.of(String.format("%040x", value));
    }

    private static void registerOwned(TrackId id, String name, long size) {
        TrackCatalogResultCheck.check(CatalogStore.registerUploadedKnown(id, name, size,
            "alice", PLAYER_ID.toString(), 1L, true, Codec.VORBIS, 5000L));
    }

    /** 仅让断言更像原测试；直接断言 ADDED。 */
    private static final class TrackCatalogResultCheck {
        static void check(com.ginka.explainstone.media.TrackCatalog.AddResult result) {
            assertEquals(com.ginka.explainstone.media.TrackCatalog.AddResult.ADDED, result);
        }
    }

    private static void beginFinalizing(long bytes, boolean fresh) throws Exception {
        Method method = UploadStore.class.getDeclaredMethod("beginFinalizing", UUID.class,
            long.class, boolean.class);
        method.setAccessible(true);
        method.invoke(null, PLAYER_ID, Long.valueOf(bytes), Boolean.valueOf(fresh));
    }

    private static long finalizingBytesGlobal() throws Exception {
        Field field = UploadStore.class.getDeclaredField("finalizingBytes");
        field.setAccessible(true);
        return field.getLong(null);
    }

    private static int uploadEpoch() {
        return ServerSessionEpoch.current();
    }

    private TrackEntry entryOf(String name) {
        for (TrackEntry entry : CatalogStore.entries()) {
            if (entry.name().equals(name)) {
                return entry;
            }
        }
        return null;
    }

    private static void pumpUpload(ManualTasks.ManualQueue queue) {
        for (int i = 0; i < 50; i++) {
            queue.runAll();
            UploadStore.tick();
            if (queue.isEmpty()) {
                return;
            }
        }
        throw new AssertionError("上传后台任务未收敛");
    }

    private void query(TrackId id, String name, long bytes, int token) {
        UploadStore.onQuery(player, new PacketUploadQuery(id, name, bytes, true, token));
    }

    @Test
    public void queryCountsInFlightFinalizingBytesTowardPlayerQuota() throws Exception {
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        registerOwned(hexId(1001), "huge.ogg", UploadStore.PER_PLAYER_BYTES - 100L);
        beginFinalizing(200L, true);

        query(hexId(1002), "new.ogg", 10L, 7);

        assertEquals("目录已用 + 后台在途 + 本次超过每人字节上限应拒收",
            Integer.valueOf(PacketUploadReply.QUOTA_BYTES), codes.get(codes.size() - 1));
        assertEquals("拒绝回执要带回本次询问的 token",
            Integer.valueOf(7), tokens.get(tokens.size() - 1));
        assertEquals("不应建立上传会话", 0, UploadStore.reset());
    }

    @Test
    public void queryCountsInFlightFinalizingTracksTowardPlayerQuota() throws Exception {
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        for (int i = 0; i < UploadStore.PER_PLAYER_TRACKS - 1; i++) {
            registerOwned(hexId(2000 + i), "t" + i + ".ogg", 1L);
        }
        beginFinalizing(10L, true);

        query(hexId(3000), "one-more.ogg", 10L, 8);

        assertEquals("49 首已用 + 1 首在途收尾 = 50：再传第 51 首应拒",
            Integer.valueOf(PacketUploadReply.QUOTA_TRACKS), codes.get(codes.size() - 1));
        assertEquals(Integer.valueOf(8), tokens.get(tokens.size() - 1));
    }

    @Test
    public void sameTickDoneThenQueryCannotBypassQuota() throws Exception {
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);

        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        UploadStore.setTaskQueueForTest(queue);
        try {
            query(id, "song.ogg", page.length, 1);
            pumpUpload(queue);
            assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), codes.get(codes.size() - 1));
            UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
            pumpUpload(queue);

            UploadStore.onDone(player, new PacketUploadDone(id));
            assertEquals("Done 探测应交给注入的队列", 1, queue.size());

            // 探测还没应用：这时把目录用量顶到只差当前这一份；同 tick 立刻再问下一首
            registerOwned(hexId(4001), "near.ogg",
                UploadStore.PER_PLAYER_BYTES - page.length);
            query(hexId(4002), "next.ogg", 10L, 2);

            assertEquals("同 tick Done 后立刻 Query 必须计入探测在途字节",
                Integer.valueOf(PacketUploadReply.QUOTA_BYTES), codes.get(codes.size() - 1));
            assertEquals("拒绝回执要带回本次询问的 token",
                Integer.valueOf(2), tokens.get(tokens.size() - 1));
            assertNull("被拒的下一首不应建立会话（在途那份仍挂在后台）",
                entryOf("next.ogg"));

            // 跑完后台上传探测与收尾，再由主线程 tick 登记：当前这笔确实在配额内，应成功
            pumpUpload(queue);
            assertNotNull("后台上传完成后应登记本条", entryOf("song.ogg"));
            assertEquals("收尾完成后在途字节归零", 0L, finalizingBytesGlobal());
            assertEquals("成功回执为 DONE",
                Integer.valueOf(PacketUploadReply.DONE), codes.get(codes.size() - 1));
        } finally {
            UploadStore.setTaskQueueForTest(null);
        }
    }

    @Test
    public void doneRechecksQuotaAndDeletesPart() throws Exception {
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);

        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        UploadStore.setTaskQueueForTest(queue);
        try {
            query(id, "late.ogg", page.length, 1);
            pumpUpload(queue);
            assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), codes.get(codes.size() - 1));
            UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
            pumpUpload(queue);
            // Query 到 Done 之间同一玩家用量被别的提交顶满
            registerOwned(hexId(5001), "fill.ogg", UploadStore.PER_PLAYER_BYTES - 10L);

            File part = currentPart();
            UploadStore.onDone(player, new PacketUploadDone(id));
            pumpUpload(queue);

            assertEquals("Done 复核超限应回配额错误",
                Integer.valueOf(PacketUploadReply.QUOTA_BYTES), codes.get(codes.size() - 1));
            assertEquals(Integer.valueOf(1), tokens.get(tokens.size() - 1));
            assertFalse("超限残片必须删掉", part.isFile());
            assertFalse("不应交给后台收尾", CatalogStore.containsId(id));
            assertEquals("没有记在途字节", 0L, finalizingBytesGlobal());
        } finally {
            UploadStore.setTaskQueueForTest(null);
        }
    }

    @Test
    public void applyFinalizedOverQuotaRollsBackMovedEntity() throws Exception {
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        UploadStore.reset();
        int epoch = uploadEpoch();
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        target.getParentFile().mkdirs();
        Files.write(target.toPath(), page);

        // 模拟慢收尾期间该玩家又被别的在途顶爆配额（含当前这一份）
        beginFinalizing(UploadStore.PER_PLAYER_BYTES + 100L, true);
        enqueueFinalized(epoch, id, "over.ogg", page.length, "alice", PLAYER_ID,
            123L, true, 9, new File(CatalogStore.audioDir(), "over.part"), target,
            UploadStore.FINALIZE_OK, 5000L, true);

        UploadStore.tick();

        assertFalse("配额复核超限：本次移出的实体要回滚删除", target.isFile());
        assertNull("不得登记超限曲目", entryOf("over.ogg"));
        assertEquals(Integer.valueOf(PacketUploadReply.QUOTA_BYTES),
            codes.get(codes.size() - 1));
        assertEquals(Integer.valueOf(9), tokens.get(tokens.size() - 1));
    }

    @Test
    public void applyFinalizedNotOggStillReleasesPerPlayerInFlight() throws Exception {
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        UploadStore.reset();
        int epoch = uploadEpoch();
        TrackId id = idOf(vorbisPage5s());
        File dir = CatalogStore.audioDir();
        if (!dir.isDirectory()) {
            dir.mkdirs();
        }
        File target = new File(dir, id.hex() + ".ogg");
        beginFinalizing(58L, true);
        enqueueFinalized(epoch, id, "bad.ogg", 58L, "alice", PLAYER_ID, 1L, true, 10,
            new File(dir, "bad.part"), target, UploadStore.FINALIZE_NOT_OGG, 0L, false);

        UploadStore.tick();

        assertEquals(Integer.valueOf(PacketUploadReply.NOT_OGG), codes.get(codes.size() - 1));
        // 失败也要把该玩家在途释放：下一次 Query 不能被已失败的收尾继续挡着
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        UploadStore.setTaskQueueForTest(queue);
        try {
            query(hexId(6001), "after-fail.ogg", 10L, 11);
            pumpUpload(queue);
            assertEquals("在途已释放：小文件在空配额下应受理",
                Integer.valueOf(PacketUploadReply.ACCEPT), codes.get(codes.size() - 1));
        } finally {
            UploadStore.setTaskQueueForTest(null);
        }
        UploadStore.reset();
    }

    @SuppressWarnings("unchecked")
    private static void enqueueFinalized(int epoch, TrackId id, String name, long totalBytes,
                                         String playerName, UUID uuid, long addedAt,
                                         boolean fresh, int token, File part, File target,
                                         int outcome, long durationMs, boolean movedTarget)
        throws Exception {
        Class<?> jobClass = Class.forName("com.ginka.explainstone.server.UploadStore$FinalizeJob");
        Constructor<?> jobCtor = jobClass.getDeclaredConstructor(int.class, TrackId.class,
            String.class, long.class, String.class, UUID.class, long.class, boolean.class,
            int.class, File.class, File.class);
        jobCtor.setAccessible(true);
        Object job = jobCtor.newInstance(Integer.valueOf(epoch), id, name, Long.valueOf(totalBytes),
            playerName, uuid, Long.valueOf(addedAt), Boolean.valueOf(fresh), Integer.valueOf(token),
            part, target);
        Class<?> finalizedClass =
            Class.forName("com.ginka.explainstone.server.UploadStore$Finalized");
        Constructor<?> finalizedCtor = finalizedClass.getDeclaredConstructor(jobClass,
            UploadStore.FileResult.class);
        finalizedCtor.setAccessible(true);
        Object finalized = finalizedCtor.newInstance(job,
            new UploadStore.FileResult(outcome, Codec.VORBIS, durationMs, null, movedTarget));
        Field queueField = UploadStore.class.getDeclaredField("FINISHED");
        queueField.setAccessible(true);
        ((Queue<Object>) queueField.get(null)).add(finalized);
    }

    @SuppressWarnings("unchecked")
    private static File currentPart() throws Exception {
        Field jobsField = UploadStore.class.getDeclaredField("JOBS");
        jobsField.setAccessible(true);
        Map<UUID, Object> jobs = (Map<UUID, Object>) jobsField.get(null);
        Object job = jobs.get(PLAYER_ID);
        assertNotNull("应有进行中的上传会话", job);
        Field sessionField = job.getClass().getDeclaredField("session");
        sessionField.setAccessible(true);
        Object session = sessionField.get(job);
        Method part = session.getClass().getMethod("part");
        return (File) part.invoke(session);
    }

    private static void deleteTree(File dir) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isDirectory()) {
                    deleteTree(file);
                }
                file.delete();
            }
        }
        dir.delete();
    }

    private static EntityPlayerMP fakePlayer(UUID id, String name) throws Exception {
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocate = unsafe.getClass().getMethod("allocateInstance", Class.class);
        EntityPlayerMP instance = (EntityPlayerMP) allocate.invoke(unsafe, EntityPlayerMP.class);
        GameProfile profile = new GameProfile(id, name);
        boolean profileSet = false;
        boolean uuidSet = false;
        for (Class<?> type = EntityPlayerMP.class; type != null && type != Object.class;
             type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (field.getType() == GameProfile.class) {
                    field.setAccessible(true);
                    field.set(instance, profile);
                    profileSet = true;
                } else if (field.getType() == UUID.class) {
                    field.setAccessible(true);
                    field.set(instance, id);
                    uuidSet = true;
                }
            }
        }
        if (!profileSet || !uuidSet) {
            throw new AssertionError("EntityPlayerMP 层次结构缺少 GameProfile / UUID 字段");
        }
        return instance;
    }
}
