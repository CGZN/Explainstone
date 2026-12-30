package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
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
 * 决策 DN 第 3 批：上传路径移出主线程。
 *
 * <p>钉住四件事：后台是固定名 daemon 单线程；队列卡住时主线程入口与 tick 不等待磁盘，
 * 回执只在 tick 应用事件后发送；取消 / 重置只入队清理、跑完队列才删残片；
 * 重置或统一代次推进后迟到的探测 / 收尾任务不落 store、不登记、不回执。
 */
public class UploadIoQueueTest {

    private static final UUID PLAYER_ID =
        UUID.fromString("00000000-0000-0000-0000-0000000000c2");

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;
    private EntityPlayerMP player;
    private final List<Integer> codes = new ArrayList<Integer>();
    private final List<Integer> tokens = new ArrayList<Integer>();
    private ManualTasks.ManualQueue uploadQueue;

    private static final class DiscardCatalogQueue implements CatalogStore.TaskQueue {
        @Override
        public void execute(ExecutorService fallback, Runnable task) {
            // 不跑后台扫描：这些用例只关心上传 IO 路径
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
        CatalogStore.setTaskQueueForTest(new DiscardCatalogQueue());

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
                tokens.add(Integer.valueOf(token));
            }
        });
        assertTrue("空库应建立可信基线", CatalogStore.isTrusted());
    }

    @After
    public void tearDown() throws Exception {
        if (uploadQueue != null) {
            UploadStore.setTaskQueueForTest(uploadQueue);
            UploadStore.reset();
            uploadQueue.runAll();
            UploadStore.tick();
            uploadQueue.runAll();
            uploadQueue = null;
        }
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
    public void uploadIoQueueUsesNamedDaemonWorker() throws Exception {
        assertEquals("explainstone-upload-io", UploadIoQueue.THREAD_NAME);
        UploadStore.setTaskQueueForTest(null);
        final CountDownLatch done = new CountDownLatch(1);
        final String[] name = new String[1];
        final boolean[] daemon = new boolean[1];
        UploadIoQueue.submit(new Runnable() {
            @Override
            public void run() {
                name[0] = Thread.currentThread().getName();
                daemon[0] = Thread.currentThread().isDaemon();
                done.countDown();
            }
        });
        assertTrue("上传 IO 线程应在 5 秒内执行任务", done.await(5, TimeUnit.SECONDS));
        assertEquals("explainstone-upload-io", name[0]);
        assertTrue("上传 IO 线程必须是 daemon", daemon[0]);
    }

    @Test
    public void stalledQueueDoesNotBlockEntrypointsAndRepliesWaitForTick() throws Exception {
        ManualTasks.ManualQueue queue = useManualUploadQueue();
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);

        UploadStore.onQuery(player, new PacketUploadQuery(id, "staged.ogg", page.length, true, 31));
        assertEquals("Query 不得同步回执", 0, codes.size());
        assertEquals("建残片任务应排入上传 IO 队列", 1, queue.size());
        UploadStore.tick();
        assertEquals("队列卡住时 tick 不得等待后台", 1, queue.size());
        assertEquals("应用 Begin 结果前不得发 ACCEPT", 0, codes.size());

        queue.runAll();
        assertEquals("后台 begin 完成只放事件，不直接回执", 0, codes.size());
        UploadStore.tick();
        assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), lastCode());
        assertEquals(Integer.valueOf(31), lastToken());
        File part = currentPart();
        assertTrue("begin 成功后残片应创建", part.isFile());

        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        assertEquals("收片任务应排入上传 IO 队列", 1, queue.size());
        UploadStore.tick();
        assertEquals("队列卡住时收片后的 tick 不得等待后台", 1, queue.size());
        assertEquals("收片不产生回执", 1, codes.size());
        queue.runAll();
        UploadStore.tick();
        assertEquals("收片完成也不额外发回执", 1, codes.size());
        assertEquals(page.length, part.length());

        UploadStore.onDone(player, new PacketUploadDone(id));
        assertEquals("Done 探测任务应排入上传 IO 队列", 1, queue.size());
        UploadStore.tick();
        assertEquals("探测未完成前 tick 不得等待后台", 1, queue.size());
        assertEquals("探测未完成前不得回 DONE", 1, codes.size());
        queue.runAll();
        assertEquals("探测完成只放事件，由 tick 应用", 1, codes.size());
        UploadStore.tick();
        assertEquals("Done 复核通过后收尾任务应排入上传 IO 队列", 1, queue.size());
        assertEquals("收尾未完成前不得回 DONE", 1, codes.size());

        queue.runAll();
        assertEquals("收尾完成只放结果，由 tick 应用", 1, codes.size());
        UploadStore.tick();
        assertEquals(Integer.valueOf(PacketUploadReply.DONE), lastCode());
        assertEquals(Integer.valueOf(31), lastToken());
        assertEquals(id, CatalogStore.idOf("staged.ogg"));
        assertFalse("收尾成功后残片应移走", part.exists());
    }

    @Test
    public void cancelAndResetOnlyEnqueueCleanupThenQueueDeletesPart() throws Exception {
        ManualTasks.ManualQueue queue = useManualUploadQueue();
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);

        UploadStore.onQuery(player, new PacketUploadQuery(id, "cancel.ogg", page.length, true, 41));
        pumpUpload(queue);
        assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), lastCode());
        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        pumpUpload(queue);
        File part = currentPart();
        assertTrue("取消前残片应存在", part.isFile());
        int repliesBeforeCancel = codes.size();

        UploadStore.cancel(PLAYER_ID);
        assertTrue("cancel 不得在主线程同步删残片", part.isFile());
        assertEquals("取消清理任务应排入上传 IO 队列", 1, queue.size());
        assertEquals("cancel 不发回执", repliesBeforeCancel, codes.size());
        queue.runAll();
        assertFalse("队列执行后残片应删除", part.exists());
        UploadStore.tick();
        assertEquals("cancel 应用后仍不发回执", repliesBeforeCancel, codes.size());

        UploadStore.onQuery(player, new PacketUploadQuery(id, "reset.ogg", page.length, true, 42));
        pumpUpload(queue);
        assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), lastCode());
        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        pumpUpload(queue);
        File part2 = currentPart();
        assertTrue("重置前残片应存在", part2.isFile());
        int repliesBeforeReset = codes.size();

        assertEquals(1, UploadStore.reset());
        assertTrue("reset 只入队清理，主线程不碰文件", part2.isFile());
        assertEquals("reset 清理任务应排入上传 IO 队列", 1, queue.size());
        assertEquals("reset 不发回执", repliesBeforeReset, codes.size());
        queue.runAll();
        assertFalse("reset 后队列执行应删除残片", part2.exists());
        UploadStore.tick();
        assertEquals("reset 应用后仍不发回执", repliesBeforeReset, codes.size());
    }

    @Test
    public void resetWhileDoneProbeQueuedDiscardsLateProbe() throws Exception {
        ManualTasks.ManualQueue queue = useManualUploadQueue();
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);

        UploadStore.onQuery(player, new PacketUploadQuery(id, "probe-reset.ogg",
            page.length, true, 51));
        pumpUpload(queue);
        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        pumpUpload(queue);
        File part = currentPart();
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        int repliesBeforeDone = codes.size();

        UploadStore.onDone(player, new PacketUploadDone(id));
        assertEquals("Done 探测任务应已入队", 1, queue.size());
        UploadStore.reset();
        assertEquals("reset 不取消已入队任务，靠 abandoned 丢弃副作用", 1, queue.size());
        queue.runAll();
        UploadStore.tick();

        assertFalse("重置后迟到探测必须删掉残片", part.exists());
        assertFalse("重置后迟到探测不得落 store", target.isFile());
        assertFalse("重置后迟到探测不得登记", CatalogStore.containsId(id));
        assertEquals("重置后迟到探测不得回执", repliesBeforeDone, codes.size());
    }

    @Test
    public void resetAfterFinalizeQueuedDiscardsLateFinalize() throws Exception {
        ManualTasks.ManualQueue queue = useManualUploadQueue();
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);

        UploadStore.onQuery(player, new PacketUploadQuery(id, "final-reset.ogg",
            page.length, true, 61));
        pumpUpload(queue);
        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        pumpUpload(queue);
        File part = currentPart();
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        int repliesBeforeDone = codes.size();

        UploadStore.onDone(player, new PacketUploadDone(id));
        queue.runAll();
        UploadStore.tick();
        assertEquals("Done 复核通过后收尾任务应已入队", 1, queue.size());
        assertTrue("收尾前残片仍在", part.isFile());
        assertEquals("收尾前不得回 DONE", repliesBeforeDone, codes.size());

        UploadStore.reset();
        assertEquals("reset 不取消已入队收尾任务，靠 abandoned 丢弃副作用", 1, queue.size());
        queue.runAll();
        UploadStore.tick();

        assertFalse("重置后迟到收尾不得落 store", target.isFile());
        assertFalse("重置后迟到收尾不得登记", CatalogStore.containsId(id));
        assertEquals("重置后迟到收尾不得回执", repliesBeforeDone, codes.size());
        assertEquals("reset 应清掉收尾在途字节", 0L, finalizingBytesGlobal());
    }

    @Test
    public void advancedEpochDiscardsLateFinalize() throws Exception {
        ManualTasks.ManualQueue queue = useManualUploadQueue();
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);

        UploadStore.onQuery(player, new PacketUploadQuery(id, "epoch-final.ogg",
            page.length, true, 71));
        pumpUpload(queue);
        UploadStore.onChunk(player, new PacketUploadChunk(id, 0, page));
        pumpUpload(queue);
        File part = currentPart();
        File target = new File(CatalogStore.audioDir(), id.hex() + ".ogg");
        int repliesBeforeDone = codes.size();

        UploadStore.onDone(player, new PacketUploadDone(id));
        queue.runAll();
        UploadStore.tick();
        assertEquals("收尾任务应已入队", 1, queue.size());

        ServerSessionEpoch.advance();
        queue.runAll();
        UploadStore.tick();

        assertTrue("旧代次收尾不应移动残片", part.isFile());
        assertFalse("旧代次收尾不得落 store", target.isFile());
        assertFalse("旧代次收尾不得登记", CatalogStore.containsId(id));
        assertEquals("旧代次收尾不得回执", repliesBeforeDone, codes.size());
    }

    private ManualTasks.ManualQueue useManualUploadQueue() {
        ManualTasks.ManualQueue queue = new ManualTasks.ManualQueue();
        UploadStore.setTaskQueueForTest(queue);
        uploadQueue = queue;
        return queue;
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

    private Integer lastCode() {
        return codes.get(codes.size() - 1);
    }

    private Integer lastToken() {
        return tokens.get(tokens.size() - 1);
    }

    private static TrackId idOf(byte[] data) {
        MessageDigest digest = Hasher.newDigest();
        digest.update(data);
        return Hasher.finish(digest);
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

    private static long finalizingBytesGlobal() throws Exception {
        Field field = UploadStore.class.getDeclaredField("finalizingBytes");
        field.setAccessible(true);
        return field.getLong(null);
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
