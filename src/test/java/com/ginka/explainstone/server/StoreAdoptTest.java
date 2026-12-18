package com.ginka.explainstone.server;

import com.ginka.explainstone.media.TestOggPages;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * 4.3.10 的两件东西合在一起验：**"索引读不出内容、store 还有实体"的闸** + **`/es server adopt`**。
 *
 * <p>这是唯一会"删文件、并且整份覆盖索引"的路径，所以不靠代码审阅：
 * <ul>
 *   <li>索引不见了、`store/` 里有实体 ⇒ 进禁写状态（{@code indexMissing}），`rescan` 被拒；</li>
 *   <li>认领：合规的留下、不合规的删掉（名字不对 / 0 字节）、中间文件不动；</li>
 *   <li>名字优先取内容历史里最后一次的那个，没有才退回 `<sha1>.ogg`；</li>
 *   <li>认领完索引落盘（带 `v` 行），历史里记 `adopted` + 来源 `unknown`。</li>
 * </ul>
 */
public class StoreAdoptTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";
    private static final String HEX_C = "3df9795bd8d6601be1da1cc98c69667da9f76bc5";

    private static File root;

    /** configDir 指到临时目录，类跑完还原原值并删掉（原来各自置 null + 删目录）。 */
    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    @BeforeClass
    public static void setUp() throws Exception {
        root = CONFIG.root();
    }

    @AfterClass
    public static void tearDown() {
        // 临时目录与 configDir 由 CONFIG 收：它还原成**原值**，而不是置 null
        CatalogStore.reset();
    }

    /** 每个用例自己开局：清空这个临时目录里的数据文件，再把内存状态归零。 */
    private static void clean() {
        CatalogStore.reset();
        File dir = configDir();
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isDirectory()) {
                    deleteTree(file);
                } else {
                    file.delete();
                }
            }
        }
        dir.mkdirs();
    }

    /** 只删这个测试自己造的目录（不在系统目录上做递归删除）。 */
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

    private static File storeDir() {
        return new File(configDir(), "store");
    }

    private static File configDir() {
        return new File(root, Explainstone.MODID);
    }

    /**
     * 一个能被 {@code OggCodec.detect} 认出是 Vorbis 的最小文件：一页、一个包、`0x01 "vorbis"`。
     *
     * <p>认领的判据之一是"页头认得出编码"，随便几个字节会被判成 not-ogg，测不出想测的东西。
     */
    private static byte[] vorbisPage() {
        byte[] bytes = new byte[64];
        bytes[0] = 'O';
        bytes[1] = 'g';
        bytes[2] = 'g';
        bytes[3] = 'S';
        bytes[4] = 0;            // 页版本必须是 0
        bytes[26] = 1;           // 段表长度
        bytes[27] = 30;          // 第一个包 30 字节（完整 Vorbis 标识头），且在本页内结束
        byte[] packet = TestOggPages.vorbisHead();
        System.arraycopy(packet, 0, bytes, 28, packet.length);
        return TestOggPages.seal(bytes, 58);
    }

    private static File entity(String hex, byte[] content) throws Exception {
        File dir = storeDir();
        dir.mkdirs();
        File file = new File(dir, hex + ".ogg");
        Files.write(file.toPath(), content);
        return file;
    }

    /** 一条历史事件行（`history.ndjson` 的形状）。 */
    private static String historyLine(String hex, String name) {
        return "{\"op\":\"ev\",\"id\":\"" + hex + "\",\"earlier\":0,\"at\":1700000000000,"
            + "\"kind\":\"uploaded\",\"name\":\"" + name + "\",\"who\":\"steve\"}";
    }

    @Test
    public void guardTriggersAndAdoptRebuildsTheIndex() throws Exception {
        clean();
        // 现场：索引文件不存在，`store/` 里两份合法实体 + 两种垃圾 + 一个中间文件
        entity(HEX_A, vorbisPage());
        entity(HEX_B, vorbisPage());
        entity(HEX_C, new byte[0]);                                          // 0 字节
        Files.write(new File(storeDir(), "周杰伦 - 晴天.ogg").toPath(), vorbisPage());  // 名字不对
        Files.write(new File(storeDir(), HEX_A + ".ogg.copy").toPath(), vorbisPage());  // 复制中间文件
        // 历史里留着 A 的名字：认领要捡回来（否则列表里只剩一串 sha1）
        Files.write(new File(configDir(), "history.ndjson").toPath(),
            (historyLine(HEX_A, "晴天.ogg") + "\n").getBytes(StandardCharsets.UTF_8));

        // ① 闸：索引没了但 store 有实体 ⇒ 不是"全新安装"
        CatalogStore.RescanResult blocked = CatalogStore.rescanNow();
        assertFalse(blocked.ok);
        assertTrue("闸没触发，后面几条都会跟着失效", blocked.indexMissing);
        assertTrue(CatalogStore.indexMissing());
        assertFalse("禁写期间不该冒出索引文件", CatalogIndex.file().isFile());

        // ② 认领
        CatalogStore.AdoptResult result = CatalogStore.adoptStore();
        assertTrue(result.ok);
        assertEquals(2, result.adopted);
        assertEquals(2, result.dropped);       // 0 字节 + 名字不对
        assertEquals(1, result.named);         // A 的名字取自历史

        // 名字：A 取自历史，B 退回 sha1
        assertNotNull(CatalogStore.idOf("晴天.ogg"));
        assertEquals(HEX_A, CatalogStore.idOf("晴天.ogg").hex());
        assertNotNull(CatalogStore.idOf(HEX_B + ".ogg"));
        assertEquals(HEX_B, CatalogStore.idOf(HEX_B + ".ogg").hex());

        // 不合规的都删了，中间文件留着
        assertFalse(new File(storeDir(), "周杰伦 - 晴天.ogg").isFile());
        assertFalse(new File(storeDir(), HEX_C + ".ogg").isFile());
        assertTrue(new File(storeDir(), HEX_A + ".ogg.copy").isFile());

        // ③ 基线建成：不再"索引丢失"，重扫恢复可用
        assertFalse(CatalogStore.indexMissing());
        assertTrue(CatalogStore.rescanNow().ok);

        // ④ 索引真的落盘了（带 v 行 + 两条 put）
        WriteQueue.flushAndWait(5000L);
        assertTrue(CatalogIndex.file().isFile());
        String text = new String(Files.readAllBytes(CatalogIndex.file().toPath()),
            StandardCharsets.UTF_8);
        assertTrue(text.contains("\"op\":\"v\""));
        assertEquals(2, countOf(text, "\"op\":\"put\""));

        // ⑤ 历史：认领记成 `adopted`，来源 `unknown`
        String history = new String(Files.readAllBytes(
            new File(configDir(), "history.ndjson").toPath()), StandardCharsets.UTF_8);
        assertTrue(history.contains("\"kind\":\"adopted\""));
        assertTrue(history.contains("\"who\":\"unknown\""));
    }

    /**
     * 4.3.12 的回归：**闸状态下列表必须一直是空的**。
     *
     * <p>用户实测的症状是"隔一段时间，列表里全部变成已删除"。根因不是客户端显示，而是服务端
     * 在禁写状态下仍在扫描登记：`ensureLoaded` 每 5 秒把内存表清空重读（它必须从零开始），
     * 而每 2 秒一次的扫描又把投放口的文件重新登记进去，版本就在 0 与 N 之间来回跳——
     * 客户端每次收到 0 那一份，就把方块列表里的每一首标成「已不在目录」。
     *
     * <p>这里反复跑扫描与哈希入口，断言版本一点都不涨、表一直是空的：登记不出来，就不会有震荡。
     */
    @Test
    public void guardKeepsCatalogEmptyWhileUntrusted() throws Exception {
        clean();
        entity(HEX_A, vorbisPage());
        File music = new File(configDir(), "music");
        assertTrue(music.isDirectory() || music.mkdirs());
        Files.write(new File(music, "one.ogg").toPath(), vorbisPage());
        Files.write(new File(music, "two.ogg").toPath(), vorbisPage());

        // 先让服务端读一次盘：闸触发（indexMissing 只是标志位，读盘才有值）
        assertFalse(CatalogStore.isTrusted());
        assertTrue(CatalogStore.indexMissing());
        int before = CatalogStore.version();
        // 每 2 秒一次的扫描 + 每 tick 一次的哈希：禁写期间都不该登记任何东西
        for (int i = 0; i < 6; i++) {
            CatalogStore.refreshIfChanged();
            CatalogStore.pumpHashQueue(false);
        }
        assertEquals("禁写期间版本不该变（涨了就说明扫描还在登记）",
            before, CatalogStore.version());
        assertEquals(0, CatalogStore.size());
        assertTrue(CatalogStore.entries().isEmpty());
        assertFalse(CatalogIndex.file().isFile());
    }

    /** 没有索引丢失时什么都不做：正常服上误敲一次不能删任何东西。 */
    @Test
    public void adoptDoesNothingWhenIndexIsFine() throws Exception {
        clean();
        // 造一份能读的索引（一条 put）→ 闸不触发
        Files.write(CatalogIndex.file().toPath(),
            ("{\"op\":\"v\",\"v\":1}\n{\"op\":\"put\",\"id\":\"" + HEX_A
                + "\",\"name\":\"keep.ogg\",\"size\":64,\"durationMs\":0,\"codec\":\"vorbis\","
                + "\"mtimeMs\":0,\"addedAt\":0}\n").getBytes(StandardCharsets.UTF_8));
        CatalogStore.reset();
        entity(HEX_B, vorbisPage());
        entity(HEX_C, new byte[0]);
        // 先让服务端真读一遍盘：不读的话 indexMissing 只是初始值 false，断言没意义
        assertTrue(CatalogStore.rescanNow().ok);
        assertFalse(CatalogStore.indexMissing());

        CatalogStore.AdoptResult result = CatalogStore.adoptStore();
        assertFalse(result.ok);
        assertFalse(result.unreadable);
        assertEquals(0, result.adopted);
        assertEquals(0, result.dropped);
        // 两处都得原样：这条命令在正常状态下连"判合规"都不该做
        assertTrue(new File(storeDir(), HEX_B + ".ogg").isFile());
        assertTrue(new File(storeDir(), HEX_C + ".ogg").isFile());
    }

    /**
     * 大写文件名的实体要**改名**成规范名（4.3.13）。
     *
     * <p>{@code AdoptRules.idOf} 大小写不敏感（Windows 上十六进制段可能被写成大写），而发送路径
     * 一律按 `store/<小写 hex>.ogg` 找（{@code AudioStore.resolveById}）。在**大小写敏感**的卷上，
     * 认领 `ABC….OGG` 之后那份实体永远找不到——条目在列表里、点开就失败（V67 第 2 条）。
     * 所以认领前必须先改名；这里断言盘上的名字与"发送路径会拼的那个"逐字相同。
     */
    @Test
    public void adoptRenamesUppercaseEntityToCanonicalName() throws Exception {
        clean();
        File dir = storeDir();
        assertTrue(dir.isDirectory() || dir.mkdirs());
        String upper = HEX_A.toUpperCase(java.util.Locale.ROOT);
        Files.write(new File(dir, upper + ".OGG").toPath(), vorbisPage());

        CatalogStore.AdoptResult result = CatalogStore.adoptStore();
        assertTrue("索引丢了、store 有实体：认领必须成立", result.ok);
        assertEquals(1, result.adopted);
        assertEquals("没有历史名字可用，应当退回 sha1", 0, result.named);

        assertTrue("实体应当已被改名成 " + HEX_A + ".ogg，实际="
            + java.util.Arrays.toString(dir.list()),
            hasFileNamed(dir, HEX_A + ".ogg"));
        assertNotNull(CatalogStore.idOf(HEX_A + ".ogg"));
        WriteQueue.flushAndWait(5000L);
    }

    /**
     * 运行中索引被删 ⇒ **看门狗把完整快照重建出来**（4.3.13）。
     *
     * <p>与 {@code WriteQueueTest.appendRefusedWhenFileShrankBelowBaseline} 是同一件事的两端：
     * 那条守"不往空文件里写碎行"，这条守"真的把整份重写出来"。中间那段（没有任何变更、只是
     * 文件被删）只有 {@code flushDeferred} 的定时检查看得见——那是索引真正会丢的地方：
     * 没人写，追加路径根本不会走到。
     */
    @Test
    public void deletedIndexIsRebuiltByWatchdog() throws Exception {
        clean();
        entity(HEX_A, vorbisPage());
        entity(HEX_B, vorbisPage());
        Files.write(CatalogIndex.file().toPath(),
            ("{\"op\":\"v\",\"v\":2}\n"
                + putLine(HEX_A, "a.ogg") + "\n"
                + putLine(HEX_B, "b.ogg") + "\n").getBytes(StandardCharsets.UTF_8));
        CatalogStore.reset();
        assertTrue(CatalogStore.isTrusted());
        assertEquals(2, CatalogStore.size());

        // 运行中从外面删掉索引（V67 的触发方式），期间没有任何条目变更
        assertTrue(CatalogIndex.file().delete());
        CatalogStore.flushDeferred();
        WriteQueue.flushAndWait(5000L);

        assertTrue("索引被删之后，看门狗必须把整份快照重写出来", CatalogIndex.file().isFile());
        String text = new String(Files.readAllBytes(CatalogIndex.file().toPath()),
            StandardCharsets.UTF_8);
        assertTrue("重写出来的必须是完整快照（带 v 行）", text.contains("\"op\":\"v\""));
        assertEquals("两条都要在：只有后几行就是 V67 那个丢歌", 2, countOf(text, "\"op\":\"put\""));
        assertEquals(2, CatalogStore.size());
    }

    /**
     * 索引**能解析、但中间有坏行**：缺的条目在重放里直接消失，而 ndjson 没有第二份可回滚，
     * 所以必须进闸（禁写），而不是 wran 一行接着写。
     */
    @Test
    public void corruptRowInTheMiddleDisablesWrites() throws Exception {
        clean();
        entity(HEX_A, vorbisPage());
        entity(HEX_B, vorbisPage());
        Files.write(CatalogIndex.file().toPath(),
            ("{\"op\":\"v\",\"v\":2}\n"
                + putLine(HEX_A, "a.ogg") + "\n"
                + "{\"op\":\"put\",\"id\":\"not-a-sha1\",\"name\":\"broken.ogg\"}\n"
                + putLine(HEX_B, "b.ogg") + "\n").getBytes(StandardCharsets.UTF_8));

        CatalogStore.RescanResult blocked = CatalogStore.rescanNow();
        assertFalse(blocked.ok);
        assertFalse(CatalogStore.isTrusted());
        assertTrue("中间有坏行 ⇒ 索引不能当成完整", CatalogStore.indexMissing());
    }

    /**
     * 末尾没有换行的半行是**正常崩溃残留**：不该禁写，而且读盘之后要立刻压缩把它清掉——
     * 留着它，下一次追加会在它前面补一个换行，它就永久留在文件中间，下次启动会误判成上面那种情况。
     */
    @Test
    public void tailHalfLineIsToleratedAndCompactedAway() throws Exception {
        clean();
        entity(HEX_A, vorbisPage());
        entity(HEX_B, vorbisPage());
        Files.write(CatalogIndex.file().toPath(),
            ("{\"op\":\"v\",\"v\":2}\n"
                + putLine(HEX_A, "a.ogg") + "\n"
                + "{\"op\":\"put\",\"id\":\"" + HEX_B + "\",\"name\":\"b.og")
                .getBytes(StandardCharsets.UTF_8));

        assertTrue(CatalogStore.rescanNow().ok);
        assertTrue(CatalogStore.isTrusted());
        assertEquals(1, CatalogStore.size());

        WriteQueue.flushAndWait(5000L);
        String text = new String(Files.readAllBytes(CatalogIndex.file().toPath()),
            StandardCharsets.UTF_8);
        assertFalse("半行必须被压缩掉，否则下次启动就是\"中间有坏行\"", text.contains("\"b.og"));
        assertEquals(1, countOf(text, "\"op\":\"put\""));
    }

    /**
     * 账本 / 历史被清成 0 字节：**当晚不算完**——读盘时要把它重写成一份带标记的空文件，
     * 否则下一次被清空仍然分不清"本来就没有"与"又被删了"。
     */
    @Test
    public void emptyLedgerFilesAreRewrittenWithMarker() throws Exception {
        clean();
        entity(HEX_A, vorbisPage());
        Files.write(CatalogIndex.file().toPath(),
            ("{\"op\":\"v\",\"v\":2}\n" + putLine(HEX_A, "a.ogg") + "\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(new File(configDir(), "deleted.ndjson").toPath(), new byte[0]);
        Files.write(new File(configDir(), "history.ndjson").toPath(), new byte[0]);
        CatalogStore.reset();

        assertTrue(CatalogStore.rescanNow().ok);
        WriteQueue.flushAndWait(5000L);
        String deleted = new String(Files.readAllBytes(
            new File(configDir(), "deleted.ndjson").toPath()), StandardCharsets.UTF_8);
        String history = new String(Files.readAllBytes(
            new File(configDir(), "history.ndjson").toPath()), StandardCharsets.UTF_8);
        assertTrue("空账本要带标记行 deleted=" + deleted, deleted.contains("\"op\":\"v\""));
        assertTrue("空历史要带标记行 history=" + history, history.contains("\"op\":\"v\""));
    }

    /** 一条 `put` 行（`index.ndjson` 的形状；带 codec 时才不会触发"补 codec"的整份回写）。 */
    private static String putLine(String hex, String name) {
        return "{\"op\":\"put\",\"id\":\"" + hex + "\",\"name\":\"" + name
            + "\",\"size\":64,\"durationMs\":0,\"codec\":\"vorbis\",\"mtimeMs\":0,\"addedAt\":0}";
    }

    /** 目录里有没有**恰好**叫这个名字的条目（不能靠 `isFile()`：大小写不敏感的卷上它恒为真）。 */    private static boolean hasFileNamed(File dir, String name) {
        String[] names = dir.list();
        if (names == null) {
            return false;
        }
        for (String item : names) {
            if (item.equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static int countOf(String text, String needle) {        int count = 0;
        int from = 0;
        while (true) {
            int at = text.indexOf(needle, from);
            if (at < 0) {
                return count;
            }
            count++;
            from = at + needle.length();
        }
    }
}
