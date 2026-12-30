package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.Hasher;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.PacketUploadChunk;
import com.ginka.explainstone.net.PacketUploadDone;
import com.ginka.explainstone.net.PacketUploadQuery;
import com.ginka.explainstone.net.PacketUploadReply;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.ginka.explainstone.util.Log;
import com.mojang.authlib.GameProfile;

import net.minecraft.entity.player.EntityPlayerMP;

/**
 * 批 4（G.10.1 日志契约化）：关键日志的**稳定前缀 + ASCII 字段名 + 级别**。
 *
 * <p>走 {@link Log#setSinkForTest} 在唯一出口上捕获，逐场景断言整行格式：
 * `catalog reject … why=not-ogg`（E.7 的 V106）、`catalog delete …`、`catalog drop …`、
 * `catalog audit …`、`catalog write blocked …`、`catalog warn music-dir-missing …`、
 * `catalog dir=…`、`upload quota bytes …`。字段名一律 ASCII、拒绝原因统一 `why=`。
 */
public class LogContractTest {

    private static final UUID PLAYER_ID =
        UUID.fromString("00000000-0000-0000-0000-0000000000e4");
    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;
    private Capture capture;
    private final List<Integer> codes = new ArrayList<Integer>();

    /** 捕获口子：存 `level|message`，便于按级别 + 前缀断言。 */
    private static final class Capture implements Log.Sink {
        final List<String> lines = new ArrayList<String>();

        @Override
        public void log(String level, String message, Throwable error) {
            lines.add(level + "|" + message);
        }

        String find(String level, String prefix) {
            for (String raw : lines) {
                int bar = raw.indexOf('|');
                if (bar < 0) {
                    continue;
                }
                if (raw.substring(0, bar).equals(level)
                    && raw.substring(bar + 1).startsWith(prefix)) {
                    return raw.substring(bar + 1);
                }
            }
            throw new AssertionError("缺少日志行 level=" + level + " prefix=" + prefix
                + "；实际捕获=" + lines);
        }
    }

    @Before
    public void setUp() throws Exception {
        root = CONFIG.root();
        capture = new Capture();
        Log.setSinkForTest(capture);
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        UploadStore.setTaskQueueForTest(null);
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        CatalogStore.reset();
        UploadStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
        capture.lines.clear();
    }

    @After
    public void tearDown() {
        Log.clearSinkForTest();
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        HashPipeline.setEntityProbeForTest(null);
        UploadStore.setTaskQueueForTest(null);
        UploadStore.setPlayerFinderForTest(null);
        UploadStore.setReplySinkForTest(null);
        CatalogStore.reset();
        UploadStore.reset();
        DropStore.reset();
        ServerSettings.reset();
    }

    @Test
    public void bootstrapLogsMissingMusicDirAndCatalogDirLine() {
        CatalogStore.reset();
        catalogDir().mkdirs();
        capture.lines.clear();

        assertTrue(CatalogStore.isTrusted());

        String missing = capture.find("warn", "catalog warn music-dir-missing dir=");
        assertTrue(missing.contains("music") || missing.contains("dir="));
        String dirLine = capture.find("info", "catalog dir=");
        assertTrue("应带目录字段", dirLine.contains("dir="));
        assertTrue("应带版本号字段", dirLine.contains(" loaded version="));
        assertTrue("应带曲目数字段", dirLine.contains(" tracks="));
    }

    @Test
    public void invalidOggFromDropLogsCatalogRejectWhyNotOgg() throws Exception {
        clean();
        File music = CatalogStore.musicDir();
        assertTrue(music.isDirectory() || music.mkdirs());
        File source = new File(music, "fake.ogg");
        // 改名成 .ogg 的 mp3：读得到但认不出 Ogg / Vorbis / Opus（V106 的复现素材口径）
        Files.write(source.toPath(), new byte[] {'I', 'D', '3', 4, 0, 0, 0, 0, 0, 0, 0, 0});
        ManualTasks.ManualQueue catalogQueue = new ManualTasks.ManualQueue();
        ManualTasks.HashQueue hashQueue = new ManualTasks.HashQueue();
        CatalogStore.setTaskQueueForTest(catalogQueue);
        HashPipeline.setTaskQueueForTest(hashQueue);

        assertTrue(CatalogStore.rescanNow().ok);
        CatalogStore.pumpHashQueue(true);
        hashQueue.runAll();
        CatalogStore.pumpHashQueue(true);

        String reject = capture.find("warn", "catalog reject name=fake.ogg id=");
        assertTrue("拒绝原因字段统一为 why=", reject.contains(" why=not-ogg"));
        assertTrue("应带字节数字段", reject.contains(" bytes="));
        assertFalse("不应再有 reason= 字段", reject.contains("reason="));
        assertEquals("不合格文件不得进曲库", 0, CatalogStore.size());
        assertTrue("投放口原件保留", source.isFile());
    }

    @Test
    public void deleteTrackLogsStableCatalogDeleteLine() throws Exception {
        clean();
        assertTrue(CatalogStore.isTrusted());
        byte[] page = vorbisPage5s();
        TrackId id = idOf(page);
        File store = CatalogStore.audioDir();
        assertTrue(store.isDirectory() || store.mkdirs());
        Files.write(new File(store, id.hex() + ".ogg").toPath(), page);
        assertEquals(com.ginka.explainstone.media.TrackCatalog.AddResult.ADDED,
            CatalogStore.registerUploadedKnown(id, "gone.ogg", page.length, "alice",
                PLAYER_ID.toString(), 1L, true, Codec.VORBIS, 5000L));

        assertTrue(CatalogStore.deleteTrack(id, "admin").ok);

        String line = capture.find("info", "catalog delete name=gone.ogg id=");
        assertTrue(line.contains(" by=admin"));
        assertTrue(line.contains(" drop="));
        assertTrue(line.contains(" entity="));
        assertTrue(line.contains(" bytes="));
        assertTrue(line.contains(" version="));
        assertTrue(line.contains(" tracks="));
    }

    @Test
    public void auditDropLogsCatalogDropAndAuditSummary() throws Exception {
        clean();
        CatalogStore.musicDir().mkdirs();
        File config = configDir();
        String index = "{\"op\":\"v\",\"v\":1}\n"
            + "{\"op\":\"put\",\"id\":\"" + HEX_A + "\",\"name\":\"old.ogg\",\"size\":58,"
            + "\"durationMs\":1000,\"codec\":\"vorbis\",\"mtimeMs\":0,\"addedAt\":0}\n";
        Files.write(new File(config, "index.ndjson").toPath(),
            index.getBytes(StandardCharsets.UTF_8));
        CatalogStore.reset();
        capture.lines.clear();

        assertTrue(CatalogStore.isTrusted());

        String drop = capture.find("warn", "catalog drop id=");
        assertTrue(drop.contains(" name=old.ogg"));
        assertTrue("删除原因字段统一为 why=", drop.contains(" why=no-entity-no-source"));
        String audit = capture.find("info", "catalog audit missing=");
        assertTrue(audit.contains(" restored="));
        assertTrue(audit.contains(" dropped="));
        assertTrue(audit.contains(" suspected="));
        assertTrue(audit.contains(" deferred="));
        assertTrue(audit.contains(" version="));
        assertEquals("两处都没有的条目应被摘掉", 0, CatalogStore.size());
    }

    @Test
    public void writeBlockedLogsErrorWithStableText() throws Exception {
        clean();
        File store = CatalogStore.audioDir();
        assertTrue(store.isDirectory() || store.mkdirs());
        Files.write(new File(store, HEX_A + ".ogg").toPath(), new byte[] {1, 2, 3});
        CatalogStore.reset();
        capture.lines.clear();

        assertFalse("索引缺失但 store 有实体时应不可信", CatalogStore.isTrusted());
        assertFalse(CatalogStore.deleteTrack(TrackId.parseOrNull(HEX_A), "admin").ok);

        String blocked = capture.find("error", "catalog write blocked: baseline unreadable");
        assertTrue(blocked.contains("nothing is written"));
        assertTrue(blocked.contains("waiting for the next load attempt"));
    }

    @Test
    public void uploadQuotaRejectLogsUploadQuotaLine() throws Exception {
        clean();
        assertTrue(CatalogStore.isTrusted());
        EntityPlayerMP player = fakePlayer(PLAYER_ID, "alice");
        ManualTasks.ManualQueue uploadQueue = new ManualTasks.ManualQueue();
        UploadStore.setTaskQueueForTest(uploadQueue);
        UploadStore.setPlayerFinderForTest(new UploadStore.PlayerFinder() {
            @Override
            public EntityPlayerMP find(UUID uuid) {
                return PLAYER_ID.equals(uuid) ? PlayerHolder.player : null;
            }
        });
        UploadStore.setReplySinkForTest(new UploadStore.ReplySink() {
            @Override
            public void send(EntityPlayerMP target, PacketUploadReply reply, int token) {
                codes.add(Integer.valueOf(reply.code()));
            }
        });
        byte[] small = new byte[100];
        TrackId smallId = idOf(small);
        UploadStore.onQuery(player, new PacketUploadQuery(smallId, "late.ogg", small.length, true, 1));
        pumpUpload(uploadQueue);
        assertEquals(Integer.valueOf(PacketUploadReply.ACCEPT), codes.get(0));
        UploadStore.onChunk(player, new PacketUploadChunk(smallId, 0, small));
        pumpUpload(uploadQueue);
        // Query 已受理后，把该玩家用量顶到只差这一份；Done 复核时超限 → 打 upload quota bytes
        byte[] fill = new byte[] {9, 9};
        TrackId fillId = idOf(fill);
        assertEquals(com.ginka.explainstone.media.TrackCatalog.AddResult.ADDED,
            CatalogStore.registerUploadedKnown(fillId, "fill.ogg",
                UploadStore.PER_PLAYER_BYTES - 10L, "alice", PLAYER_ID.toString(), 1L, true,
                Codec.VORBIS, 5000L));
        UploadStore.onDone(player, new PacketUploadDone(smallId));
        pumpUpload(uploadQueue);

        String line = capture.find("warn", "upload quota bytes name=late.ogg id=");
        assertTrue(line.contains(" bytes="));
        assertTrue(line.contains(" by=alice"));
    }

    // ------------------------------------------------------------------ 夹具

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

    private static final class PlayerHolder {
        private static EntityPlayerMP player;
    }

    private static void clean() {
        CatalogStore.setTaskQueueForTest(null);
        HashPipeline.setTaskQueueForTest(null);
        CatalogStore.reset();
        UploadStore.reset();
        DropStore.reset();
        ServerSettings.reset();
        File dir = configDir();
        deleteTree(dir);
        dir.mkdirs();
    }

    private static File configDir() {
        return new File(root, Explainstone.MODID);
    }

    private static File catalogDir() {
        return configDir();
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
        byte[] magic = "vorbis".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, bytes, 29, magic.length);
        bytes[39] = 2;
        bytes[40] = (byte) 44100;
        bytes[41] = (byte) (44100 >>> 8);
        bytes[42] = (byte) (44100 >>> 16);
        bytes[43] = (byte) (44100 >>> 24);
        bytes[56] = (byte) 0xB8;
        bytes[57] = 1;
        return com.ginka.explainstone.media.TestOggPages.seal(bytes);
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
        PlayerHolder.player = instance;
        return instance;
    }
}
