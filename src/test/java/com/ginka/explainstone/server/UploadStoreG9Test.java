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
import java.util.concurrent.ExecutorService;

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
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.PacketUploadChunk;
import com.ginka.explainstone.net.PacketUploadDone;
import com.ginka.explainstone.net.PacketUploadQuery;
import com.ginka.explainstone.net.PacketUploadReply;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.mojang.authlib.GameProfile;

import net.minecraft.entity.player.EntityPlayerMP;

/**
 * G.9 上传通道的稳健性修复：
 * <ul>
 *   <li>G9-S10：一条后台收尾结果处理抛异常，不能挡住队列里其余条目的登记与回执；</li>
 *   <li>G9-S13：投放口里已有同名文件（哪怕还没登记）时，上传询问直接回 NAME_TAKEN；</li>
 *   <li>G9-S14：同玩家同内容重复 Query 使用各自会话号命名的残片，旧收尾任务只动自己那份。</li>
 * </ul>
 */
public class UploadStoreG9Test {

    private static final UUID PLAYER_ID =
        UUID.fromString("00000000-0000-0000-0000-0000000000c1");

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;
    private EntityPlayerMP player;
    private final List<Integer> codes = new ArrayList<Integer>();
    private final List<String> texts = new ArrayList<String>();
    private final List<Integer> tokens = new ArrayList<Integer>();

    private static final class DiscardCatalogQueue implements CatalogStore.TaskQueue {
        @Override
        public void execute(ExecutorService fallback, Runnable task) {
            // 不跑后台扫描：这些用例只关心询问/收尾的同步路径
        }
    }

    @BeforeClass
    public static void setUpClass() {
        root = CONFIG.root();
    }

    @Before
    public void setUp() throws Exception {
        UploadStore.setTaskQueueForTest(null);
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        CatalogStore.setTaskQueueForTest(null);
        CatalogStore.reset();
        UploadStore.reset();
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
        CatalogStore.setTaskQueueForTest(new DiscardCatalogQueue());
    }

    @After
    public void tearDown() {
        UploadStore.setTaskQueueForTest(null);
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        CatalogStore.setTaskQueueForTest(null);
        UploadStore.reset();
        ChunkBudget.reset();
        CatalogStore.reset();
        WriteQueue.flushAndWait(5000L);
    }

    @AfterClass
    public static void tearDownClass() {
        UploadStore.setTaskQueueForTest(null);
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        CatalogStore.setTaskQueueForTest(null);
        UploadStore.reset();
        ChunkBudget.reset();
        CatalogStore.reset();
    }

    @Test
    public void queryRejectsNameWithUnregisteredDropFile() throws Exception {
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        File music = new File(CatalogStore.musicDir(), "pending.ogg");
        assertTrue(music.getParentFile().isDirectory() || music.getParentFile().mkdirs());
        Files.write(music.toPath(), vorbisPage5s());

        query(hexId(9001), "pending.ogg", 10L, 5);

        assertEquals(Integer.valueOf(PacketUploadReply.NAME_TAKEN), lastCode());
        assertEquals("占位 text 用 -", "-", lastText());
        assertEquals(Integer.valueOf(5), lastToken());
        assertEquals("不应建立上传会话", 0, UploadStore.reset());
    }

    @Test
    public void queryRejectsRegisteredName() throws Exception {
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        TrackId taken = hexId(9101);
        CatalogStore.registerUploaded(taken, "taken.ogg", 10L, "bob",
            UUID.randomUUID().toString(), 1L, false);

        query(hexId(9102), "taken.ogg", 10L, 6);

        assertEquals(Integer.valueOf(PacketUploadReply.NAME_TAKEN), lastCode());
        assertEquals(taken.shortHex(), lastText());
        assertEquals(Integer.valueOf(6), lastToken());
        assertEquals(0, UploadStore.reset());
    }

    @Test
    public void queryAcceptsDifferentNameWhileDropFilePending() throws Exception {
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        File music = new File(CatalogStore.musicDir(), "pending.ogg");
        assertTrue(music.getParentFile().isDirectory() || music.getParentFile().mkdirs());
        Files.write(music.toPath(), vorbisPage5s());
        ManualTasks.ManualQueue uploads = new ManualTasks.ManualQueue();
        UploadStore.setTaskQueueForTest(uploads);

        query(hexId(9201), "free.ogg", 10L, 7);
        pumpUpload(uploads);

        assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), lastCode());
        assertEquals(Integer.valueOf(7), lastToken());
        assertNotNull("不冲突的名字应正常建会话", currentPart());
    }

    @Test
    public void repeatedQueryUsesDistinctPartAndStaleFinalizeLeavesNewPart() throws Exception {
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        ManualTasks.ManualQueue uploads = new ManualTasks.ManualQueue();
        UploadStore.setTaskQueueForTest(uploads);

        query(id, "dup.ogg", page.length, 1);
        pumpUpload(uploads);
        assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), lastCode());
        assertEquals(Integer.valueOf(1), lastToken());
        File part1 = currentPart();
        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        pumpUpload(uploads);

        UploadStore.onDone(player, new PacketUploadDone(id));
        assertEquals("旧会话 Done 探测任务应已入队", 1, uploads.size());

        // 旧会话的 Done 还没在后台探测完，同一玩家同内容又开了一次
        query(id, "dup.ogg", page.length, 2);
        uploads.runAll();
        UploadStore.tick();
        File part2 = currentPart();
        assertFalse("同玩家同内容重复 Query 必须换一份残片",
            part1.getAbsolutePath().equals(part2.getAbsolutePath()));
        assertEquals("重复 Query 的 ACCEPT 由 tick 应用结果时发送",
            Integer.valueOf(PacketUploadReply.ACCEPT), lastCode());
        assertEquals(Integer.valueOf(2), lastToken());
        assertTrue("旧收尾应用前两份残片都还在", part1.isFile() && part2.isFile());
        assertEquals("旧会话收尾任务应已入队（新会话分片排在它后面）", 1, uploads.size());

        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        pumpUpload(uploads);
        assertFalse("旧收尾只移动自己的残片", part1.isFile());
        assertTrue("新会话的残片不能被旧收尾删/移走", part2.isFile());
        assertEquals(page.length, part2.length());
        assertEquals(id, CatalogStore.idOf("dup.ogg"));

        UploadStore.onDone(player, new PacketUploadDone(id));
        assertEquals("新会话 Done 探测任务应已入队", 1, uploads.size());
        pumpUpload(uploads);

        assertEquals(id, CatalogStore.idOf("dup.ogg"));
        assertFalse("新会话收尾成功后残片应删掉", part2.exists());
        assertEquals(0L, finalizingBytesGlobal());
        assertEquals(Integer.valueOf(PacketUploadReply.DUPLICATE), lastCode());
        assertEquals(Integer.valueOf(2), lastToken());
        assertEquals(0, UploadStore.reset());
    }

    @Test
    public void failingFinalizeApplyDoesNotBlockNextEntry() throws Exception {
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
        UploadStore.reset();
        int epoch = uploadEpoch();
        TrackId idA = hexId(7001);
        TrackId idB = hexId(7002);
        File dir = CatalogStore.audioDir();
        if (!dir.isDirectory()) {
            dir.mkdirs();
        }
        File targetA = new File(dir, idA.hex() + ".ogg");
        File targetB = new File(dir, idB.hex() + ".ogg");
        beginFinalizing(PLAYER_ID, 10L, true);
        beginFinalizing(PLAYER_ID, 10L, true);
        setFinalizingBytes(20L);

        final int[] finderCalls = {0};
        UploadStore.setPlayerFinderForTest(new UploadStore.PlayerFinder() {
            @Override
            public EntityPlayerMP find(UUID uuid) {
                finderCalls[0]++;
                if (finderCalls[0] == 1) {
                    throw new IllegalStateException("finder boom");
                }
                return player;
            }
        });

        enqueueFinalized(epoch, idA, "a.ogg", 10L, "alice", PLAYER_ID, 1L, true, 11,
            new File(dir, "a.part"), targetA, UploadStore.FINALIZE_OK, 5000L, false);
        enqueueFinalized(epoch, idB, "b.ogg", 10L, "alice", PLAYER_ID, 2L, true, 12,
            new File(dir, "b.part"), targetB, UploadStore.FINALIZE_OK, 5000L, false);

        UploadStore.tick();

        assertNull("第一条登记因异常中断", CatalogStore.idOf("a.ogg"));
        assertEquals("第二条仍要登记", idB, CatalogStore.idOf("b.ogg"));
        assertEquals("收尾失败不能把异常抛出去", 0L, finalizingBytesGlobal());
        assertEquals(0, playerMapSize("FINALIZING_BYTES_BY_PLAYER"));
        assertEquals(0, playerMapSize("FINALIZING_TRACKS_BY_PLAYER"));
        assertEquals(Integer.valueOf(PacketUploadReply.DONE), lastCode());
        assertEquals(Integer.valueOf(12), lastToken());
        assertEquals("两条都轮到 playerFinder", 2, finderCalls[0]);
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

    private boolean hasCodeWithToken(int code, int token) {
        for (int i = 0; i < codes.size(); i++) {
            if (codes.get(i).intValue() == code && tokens.get(i).intValue() == token) {
                return true;
            }
        }
        return false;
    }

    private void query(TrackId id, String name, long bytes, int token) {
        UploadStore.onQuery(player, new PacketUploadQuery(id, name, bytes, true, token));
    }

    private Integer lastCode() {
        return codes.get(codes.size() - 1);
    }

    private String lastText() {
        return texts.get(texts.size() - 1);
    }

    private Integer lastToken() {
        return tokens.get(tokens.size() - 1);
    }

    private static TrackId hexId(int value) {
        return TrackId.of(String.format("%040x", value));
    }

    private static TrackId idOf(byte[] data) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(data);
        return Hasher.finish(digest);
    }

    /** 一页最小 Vorbis：采样率 44100、granule = 44100×5 → 5000ms。 */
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

    private static void beginFinalizing(UUID uuid, long bytes, boolean fresh) throws Exception {
        Method method = UploadStore.class.getDeclaredMethod("beginFinalizing", UUID.class,
            long.class, boolean.class);
        method.setAccessible(true);
        method.invoke(null, uuid, Long.valueOf(bytes), Boolean.valueOf(fresh));
    }

    private static void setFinalizingBytes(long value) throws Exception {
        Field field = UploadStore.class.getDeclaredField("finalizingBytes");
        field.setAccessible(true);
        field.setLong(null, value);
    }

    private static long finalizingBytesGlobal() throws Exception {
        Field field = UploadStore.class.getDeclaredField("finalizingBytes");
        field.setAccessible(true);
        return field.getLong(null);
    }

    private static int playerMapSize(String name) throws Exception {
        Field field = UploadStore.class.getDeclaredField(name);
        field.setAccessible(true);
        return ((Map<?, ?>) field.get(null)).size();
    }

    private static int uploadEpoch() {
        return ServerSessionEpoch.current();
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
