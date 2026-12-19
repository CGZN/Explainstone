package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.logic.DeletedTracks;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.testutil.ConfigDirRule;
import com.mojang.authlib.GameProfile;

import net.minecraft.entity.player.EntityPlayerMP;

/**
 * G9-I3：同一 tick 重复请求删除账本不能反复换回整份账本（最多 21 KB）：
 * 同版本 1 秒冷却 + 每 tick 条数 / 实际线字节双额度；测试直接统计真正发出的回包字节。
 */
public class DeletedSyncThrottleTest {

    private static final UUID PLAYER_ID =
        UUID.fromString("00000000-0000-0000-0000-0000000000a1");

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static File root;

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
        // 先把基线建起来，再直接操作内存账本，避免 bootstrap 从空盘覆盖刚记的条目
        CatalogStore.isTrusted();
        DeletedLedger.load(new DeletedTracks());
        for (int i = 0; i < 512; i++) {
            DeletedLedger.record(TrackId.of(String.format("%040x", i + 1)), "gone-" + i + ".ogg");
        }
        DeletedLedger.bump();
        ChunkBudget.reset();
        ChunkBudget.tick();
        DeletedSync.reset();
    }

    @After
    public void tearDown() {
        DeletedSync.setSenderForTest(null);
        DeletedSync.reset();
        ChunkBudget.reset();
        CatalogStore.reset();
    }

    @AfterClass
    public static void tearDownClass() {
        DeletedSync.setSenderForTest(null);
        DeletedSync.reset();
        ChunkBudget.reset();
        CatalogStore.reset();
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

    @Test
    public void sameTickRepeatedRequestsAreThrottledAndBytesCounted() throws Exception {
        final EntityPlayerMP player = fakePlayer(PLAYER_ID, "alice");
        final AtomicInteger sends = new AtomicInteger();
        final AtomicInteger bytes = new AtomicInteger();
        DeletedSync.setSenderForTest(new DeletedSync.Sender() {
            @Override
            public void send(EntityPlayerMP target, int version, List<TrackId> ids) {
                sends.incrementAndGet();
                bytes.addAndGet(8 + ids.size() * 41);
            }
        });

        DeletedSync.answer(player, 1000L);
        assertEquals("第一次请求应回一份账本", 1, sends.get());
        int oneWire = 8 + 512 * 41;
        assertEquals("回包字节应等于整份账本线字节", oneWire, bytes.get());

        DeletedSync.answer(player, 1001L);
        DeletedSync.answer(player, 1002L);
        assertEquals("同 tick 同版本重复请求不再重发（否则响应放大）", 1, sends.get());
        assertEquals("没有发出任何额外字节", oneWire, bytes.get());

        // 换一个版本但仍然同 tick：条数额度只允许 2 份，其中第 1 份已被同版本占掉
        DeletedLedger.bump();
        DeletedSync.answer(player, 1003L);
        assertEquals("第二个版本放行（同 tick 第 2 份）", 2, sends.get());
        assertEquals(2 * oneWire, bytes.get());

        // 第三个版本：同 tick 条数已满，不再发
        DeletedLedger.bump();
        DeletedSync.answer(player, 1004L);
        assertEquals("同 tick 第 3 份被额度拦下", 2, sends.get());
        assertEquals("被拦下的请求不产生回包字节", 2 * oneWire, bytes.get());

        // 下一 tick 恢复额度；上一 tick 被拦的版本没记冷却，这里立即放行
        ChunkBudget.tick();
        DeletedSync.answer(player, 1005L);
        assertEquals("下一 tick 额度恢复", 3, sends.get());
        assertTrue("累计回包字节与放行次数一致", bytes.get() == 3 * oneWire);
    }

    /**
     * 造一个只有身份的 EntityPlayerMP（与 ServerLandingMalformedTest 同一套 Unsafe 夹具）。
     */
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
