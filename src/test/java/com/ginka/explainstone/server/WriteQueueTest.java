package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.testutil.ConfigDirRule;

/**
 * {@link WriteQueue}：真正落盘的那半（线程、追加累积、压缩、停服等写）。
 *
 * <p>{@code WriteSchedule}（什么时候写）有单独的单测；这里守的是它守不到的几件事：
 * <ul>
 *   <li>**追加只增不减**：连着追加两批，两批都要在文件里——4.2.6 的"新内容顶掉旧的"
 *       对增量是致命的，顶一次就是丢一次变更（这是本类最重要的一条）；</li>
 *   <li>**压缩覆盖全量**：压缩写的是当前状态，写完之后文件里不该还有历史行；</li>
 *   <li>**停服等得到**：{@code flushAndWait} 返回时文件已经在盘上——这是"拷完歌立刻 stop"不丢条目的判据；</li>
 *   <li>**线程不会死**：一份内容编码炸了，下一份照样能写（否则整条落盘链从此静默）。</li>
 * </ul>
 */
public class WriteQueueTest {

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
        // 临时目录与 configDir 由 CONFIG 收（还原原值，不是置 null）
    }

    /**
     * 每个用例前把 WriteQueue 的**类级静态状态**清回全新世界：待写槽、压缩阈值基线
     * （{@code COMPACT_BYTES}）、追加计数、大小基线全都是跨用例共享的。不清的话
     * "小增量不该压缩"这类断言会被别的用例留下的增长量污染，只能自我放弃（G.6）。
     */
    @Before
    public void isolate() throws Exception {
        WriteQueue.setAppendHookForTest(null);
        WriteQueue.setWorkerSpawnForTest(null);
        WriteQueue.resetEpoch();
        for (WriteQueue.Kind kind : WriteQueue.Kind.values()) {
            Files.deleteIfExists(WriteQueue.file(kind).toPath());
            WriteQueue.noteBaseline(kind);
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String read(WriteQueue.Kind kind) throws Exception {
        return new String(Files.readAllBytes(WriteQueue.file(kind).toPath()),
            StandardCharsets.UTF_8);
    }

    private static void clear(WriteQueue.Kind kind) throws Exception {
        Files.deleteIfExists(WriteQueue.file(kind).toPath());
        // 4.3.13：大小基线是**跨用例的静态状态**。文件都删了，基线不跟着归零的话，
        // 下一条用例的追加会被"基线丢了"挡住（它判的是真的盘，不是这个用例的意图）
        WriteQueue.noteBaseline(kind);
    }

    /** 停服路径：追加之后 flushAndWait 回来，盘上就该有这份内容。 */
    @Test
    public void flushWritesPendingContent() throws Exception {
        clear(WriteQueue.Kind.DELETED);
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("a\nb\n"), false);
        WriteQueue.flushAndWait(5000L);
        assertEquals("a\nb\n", read(WriteQueue.Kind.DELETED));
        assertTrue(WriteQueue.isIdle());
    }

    /**
     * **追加不能被覆盖**：同一轮里连着追加两批，两批都要落盘。
     *
     * <p>4.2.6 的槽是"每个文件一个待写内容，新的顶掉旧的"——那对整份快照是对的，
     * 对增量会让前一批变更**永久消失**（它们已经不在内存的待写队列里了）。
     */
    @Test
    public void appendsAccumulateInsteadOfReplacing() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"a\":1}\n"), false);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"b\":2}\n"), false);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"c\":3}\n"), false);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"a\":1}\n{\"b\":2}\n{\"c\":3}\n", read(WriteQueue.Kind.INDEX));
    }

    /** 跨两次 flush 的追加也要接在后面：第二次不能把第一次的整份盖掉。 */
    @Test
    public void appendAfterFlushKeepsEarlierLines() throws Exception {
        clear(WriteQueue.Kind.HISTORY);
        WriteQueue.append(WriteQueue.Kind.HISTORY, bytes("1\n"), true);
        WriteQueue.flushAndWait(5000L);
        WriteQueue.append(WriteQueue.Kind.HISTORY, bytes("2\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("1\n2\n", read(WriteQueue.Kind.HISTORY));
    }

    /** 压缩是全量替换：文件里不该同时留着压缩前的内容。 */
    @Test
    public void compactReplacesWholeFile() throws Exception {
        clear(WriteQueue.Kind.DELETED);
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("old-a\nold-b\n"), false);
        WriteQueue.flushAndWait(5000L);
        WriteQueue.compact(WriteQueue.Kind.DELETED, new Fixed(bytes("new\n")), false);
        WriteQueue.flushAndWait(5000L);
        assertEquals("new\n", read(WriteQueue.Kind.DELETED));
    }

    /** 连着提交三份全量：只写最后一份（中间版本没人需要），中间那两份最多编一次。 */
    @Test
    public void latestCompactWins() throws Exception {
        clear(WriteQueue.Kind.HISTORY);
        final AtomicInteger encoded = new AtomicInteger();
        WriteQueue.compact(WriteQueue.Kind.HISTORY, counting(encoded, "first\n"), false);
        WriteQueue.compact(WriteQueue.Kind.HISTORY, counting(encoded, "second\n"), false);
        WriteQueue.compact(WriteQueue.Kind.HISTORY, counting(encoded, "third\n"), false);
        WriteQueue.flushAndWait(5000L);
        assertEquals("third\n", read(WriteQueue.Kind.HISTORY));
        // 各写一遍 = 3 次编码，那正是这里要防的
        assertTrue("encoded=" + encoded.get(), encoded.get() < 3);
    }

    /**
     * 压缩优先于追加：压缩写的是"当前全量"，已经把待追加的变更包含在内，
     * 所以那份追加**不该再被写一遍**（重复写 put 行不算错，但会让文件白长）。
     */
    @Test
    public void compactAbsorbsPendingAppends() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"pending\":1}\n"), false);
        WriteQueue.compact(WriteQueue.Kind.INDEX, new Fixed(bytes("{\"base\":0}\n")), false);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"base\":0}\n", read(WriteQueue.Kind.INDEX));
    }

    /**
     * **压缩不能吞掉"提交之后"的追加**：快照是提交那一刻拍的，快照之后的变更是新行，
     * 必须拼在快照后面一起写出去（4.2.8 审计发现的丢变更窗口：压缩任务在队列里等的时候，
     * 主线程又提交了一条 delta，旧实现只写快照、把那条 drain 掉扔了）。
     */
    @Test
    public void compactKeepsLinesAppendedAfterSubmit() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        WriteQueue.compact(WriteQueue.Kind.INDEX, new Fixed(bytes("{\"base\":0}\n")), true);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"late\":1}\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"base\":0}\n{\"late\":1}\n", read(WriteQueue.Kind.INDEX));
    }

    /**
     * 行尾没有换行时由 {@link WriteQueue#append} 补一个：否则新行会拼在上一条后面，
     * 一条坏行连带丢两条（NDJSON 的读端只跳过坏行，拼坏的那条会把两条一起吞掉）。
     */
    @Test
    public void appendAddsMissingTrailingNewline() throws Exception {
        clear(WriteQueue.Kind.DELETED);
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("{\"a\":1}"), true);
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("{\"b\":2}"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"a\":1}\n{\"b\":2}\n", read(WriteQueue.Kind.DELETED));
    }

    /**
     * 压缩编码失败也**不能带走增量行**：坏的是快照（重试同一份仍是坏的），而 `take` 取走的
     * 那批新行是好的——失败路径必须把它们放回累积器，重试时一起写出去。
     */
    @Test
    public void encodeFailureKeepsLinesAppendedAfterSubmit() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        final AtomicInteger attempts = new AtomicInteger();
        WriteQueue.compact(WriteQueue.Kind.INDEX, new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("boom");
                }
                return bytes("{\"base\":0}\n");
            }
        }, true);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"late\":1}\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"base\":0}\n{\"late\":1}\n", read(WriteQueue.Kind.INDEX));
    }

    /** 三种文件各自的槽：写一个不会把另一个的内容带出来。 */
    @Test
    public void kindsAreIndependent() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        clear(WriteQueue.Kind.DELETED);
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("index\n"), true);
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("deleted\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("index\n", read(WriteQueue.Kind.INDEX));
        assertEquals("deleted\n", read(WriteQueue.Kind.DELETED));
    }

    /** 编码炸了：这一份丢掉，但线程还活着——下一份必须照写。 */
    @Test
    public void encodeFailureDoesNotKillWriter() throws Exception {
        // 别的用例可能已经写过这一份：先清掉，断言"没被写出来"才有意义
        clear(WriteQueue.Kind.INDEX);
        WriteQueue.compact(WriteQueue.Kind.INDEX, new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                throw new IllegalStateException("boom");
            }
        }, true);
        WriteQueue.flushAndWait(5000L);
        assertFalse(WriteQueue.file(WriteQueue.Kind.INDEX).isFile());
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("after\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("after\n", read(WriteQueue.Kind.INDEX));
    }

    /**
     * 增量攒够了就该压缩、没攒够就不该：只追加不压缩，文件会无限长（同一 id 的每条历史都留着）。
     *
     * <p>以前这里只敢守"够大了要压"一个方向，注释写着"小增量不压会被别的用例污染"——
     * 根源是 {@code COMPACT_BYTES} / {@code APPENDED} 是跨用例静态状态。现在
     * {@link #isolate()} 每个用例前重置，两个方向都能钉死。
     */
    @Test
    public void shouldCompactAfterEnoughAppends() throws Exception {
        WriteQueue.compact(WriteQueue.Kind.INDEX, new Fixed(bytes("base\n")), true);
        WriteQueue.flushAndWait(5000L);
        WriteQueue.append(WriteQueue.Kind.INDEX, new byte[64], false);
        assertFalse("小于 64KiB 的增量不该触发压缩", WriteQueue.shouldCompact(WriteQueue.Kind.INDEX));
        WriteQueue.append(WriteQueue.Kind.INDEX, new byte[64 * 1024], false);
        assertTrue("超过 64KiB 的累计增量应当触发压缩", WriteQueue.shouldCompact(WriteQueue.Kind.INDEX));
    }

    /**
     * 目标写不进去时，**追加的字节不会丢**（4.3.8 / 审计 F3）。
     *
     * <p>以前"连续两次失败"之后字节留在累积器里、调度位却已经不 pending，`flushAndWait` 的判据
     * 看不见它——关服那一下这批变更就静默留在内存里。现在 `hasUnwrittenBytes()` 为真、`isIdle()`
     * 为假，关服 flush 会再试一次；盘恢复之后下一次追加连它一起写出去。
     */
    @Test
    public void droppedAppendsSurviveUntilDiskRecovers() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        File target = WriteQueue.file(WriteQueue.Kind.INDEX);
        target.getParentFile().mkdirs();
        assertTrue(target.mkdirs());          // 用目录占住路径：任何写都失败
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("a\n"), false);
        WriteQueue.flushAndWait(5000L);        // 失败 → 重试 → 再失败 → 放弃自动重试
        WriteQueue.flushAndWait(5000L);        // 关服那次：再试一次，仍失败 → gave up
        assertTrue(WriteQueue.hasUnwrittenBytes());
        assertFalse(WriteQueue.isIdle());
        // 盘"恢复"：删掉占位目录，再来一条新变更——旧的字节要连它一起写出去
        assertTrue(target.delete());
        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("c\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("a\nc\n", read(WriteQueue.Kind.INDEX));
        assertTrue(WriteQueue.isIdle());
    }

    /**
     * 压缩失败两次之后，**那份全量留在槽里**（审计 F5）。
     *
     * <p>`compact()` 提交时已经把累积器清空了，快照再丢，那批变更就只剩内存。这里验的是
     * "盘恢复之后，关服 flush 能凭槽里的快照把它写出去"。
     */
    @Test
    public void compactFailureKeepsSnapshotUntilDiskRecovers() throws Exception {
        clear(WriteQueue.Kind.HISTORY);
        File target = WriteQueue.file(WriteQueue.Kind.HISTORY);
        target.getParentFile().mkdirs();
        // 用一个**非空目录**占住 `.tmp` 路径：压缩要先写临时文件，这一步必然失败，而且
        // `replace` 清理临时文件时删不掉它（所以不会"失败一次就把障碍物自己清了"）。
        // 不能用"目标本身就是目录"那招：Windows 上 `Files.move(REPLACE_EXISTING)` 真能把
        // 空目录换成文件，压缩会"成功"，测的就不是失败路径了
        File obstacle = new File(target.getPath() + ".tmp");
        assertTrue(obstacle.mkdirs());
        File keep = new File(obstacle, "keep");
        Files.write(keep.toPath(), new byte[] {1});
        WriteQueue.compact(WriteQueue.Kind.HISTORY, new Fixed(bytes("snap\n")), true);
        WriteQueue.flushAndWait(5000L);
        WriteQueue.flushAndWait(5000L);
        assertTrue(WriteQueue.hasUnwrittenBytes());
        assertTrue(keep.delete());
        assertTrue(obstacle.delete());
        WriteQueue.flushAndWait(5000L);
        assertEquals("snap\n", read(WriteQueue.Kind.HISTORY));
        assertTrue(WriteQueue.isIdle());
    }

    /**
     * 写线程被中断退出后，**下一次提交要能重新拉起线程**（4.3.8 / 审计 F4）。
     *
     * <p>以前 `worker` 引用非空就不再新建：线程被中断之后落盘链永久停摆，`flushAndWait` 只能
     * 等超时，而日志里什么都没有。
     */
    @Test(timeout = 10000)
    public void writerRestartsAfterInterrupt() throws Exception {
        clear(WriteQueue.Kind.DELETED);
        // 类级写线程可能还活着（别的用例类拉起过）：先让它退干净，下面的注入工厂才一定生效
        Thread live = workerThread();
        if (live != null && live.isAlive()) {
            live.interrupt();
            live.join(2000L);
        }
        final CountDownLatch exited = new CountDownLatch(1);
        WriteQueue.setWorkerSpawnForTest(new WriteQueue.WorkerSpawn() {
            @Override
            public Thread create(final Runnable body, String name) {
                return new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            body.run();
                        } finally {
                            exited.countDown();
                        }
                    }
                }, name);
            }
        });
        try {
            WriteQueue.append(WriteQueue.Kind.DELETED, bytes("x\n"), true);
            WriteQueue.flushAndWait(5000L);
            Thread first = workerThread();
            assertNotNull("写线程应该已经起来了", first);
            first.interrupt();
            // 只等事件：线程体在返回前已把 worker 引用清掉，锁存器一响就是确定状态
            assertTrue("写线程应在中断后退出", exited.await(2L, TimeUnit.SECONDS));
            assertTrue("写线程应当已经退出并清掉引用", workerThread() != first);
            WriteQueue.append(WriteQueue.Kind.DELETED, bytes("y\n"), true);
            WriteQueue.flushAndWait(5000L);
            assertEquals("x\ny\n", read(WriteQueue.Kind.DELETED));
        } finally {
            WriteQueue.setWorkerSpawnForTest(null);
        }
    }

    /**
     * 迁移的 ndjson **整份写成功之后**才删旧格式文件。
     *
     * <p>这条守的是顺序：先删后写的话，压缩一旦失败就两份都没了；所以标记只能由"压缩成功"
     * 这一条路消费。
     */
    @Test
    public void legacyFileIsRemovedOnlyAfterCompactSucceeds() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.INDEX);
        legacy.getParentFile().mkdirs();
        Files.write(legacy.toPath(), bytes("{\"version\":1}\n"));
        assertTrue(legacy.isFile());
        WriteQueue.dropLegacyWhenWritten(WriteQueue.Kind.INDEX);
        WriteQueue.compact(WriteQueue.Kind.INDEX, new Fixed(bytes("{\"op\":\"v\",\"v\":1}\n")),
            true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"op\":\"v\",\"v\":1}\n", read(WriteQueue.Kind.INDEX));
        assertFalse("ndjson 已经写成功，旧文件不该再留着", legacy.isFile());
    }

    /**
     * 压缩失败时旧文件**必须还在**：它是最后一份完整数据（4.3.9）。
     *
     * <p>盘恢复之后的那次成功压缩才删得掉——顺带验"标记没被失败消费掉"。
     */
    @Test
    public void legacyFileSurvivesWhenCompactFails() throws Exception {
        clear(WriteQueue.Kind.HISTORY);
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.HISTORY);
        legacy.getParentFile().mkdirs();
        Files.write(legacy.toPath(), bytes("{\"version\":1}\n"));
        File target = WriteQueue.file(WriteQueue.Kind.HISTORY);
        // 非空目录占住 `.tmp`：压缩必失败，而且 replace 清理临时文件时删不掉这个障碍物
        File obstacle = new File(target.getPath() + ".tmp");
        assertTrue(obstacle.mkdirs());
        File keep = new File(obstacle, "keep");
        Files.write(keep.toPath(), new byte[] {1});
        WriteQueue.dropLegacyWhenWritten(WriteQueue.Kind.HISTORY);
        WriteQueue.compact(WriteQueue.Kind.HISTORY, new Fixed(bytes("snap\n")), true);
        WriteQueue.flushAndWait(5000L);
        WriteQueue.flushAndWait(5000L);
        assertTrue("压缩没写成功，旧文件是唯一一份完整数据，不能删", legacy.isFile());
        // 盘恢复：下一次成功压缩才删
        assertTrue(keep.delete());
        assertTrue(obstacle.delete());
        WriteQueue.flushAndWait(5000L);
        assertEquals("snap\n", read(WriteQueue.Kind.HISTORY));
        assertFalse(legacy.isFile());
    }

    /** ndjson 已是权威来源时，残留的旧文件立刻删（上一次迁移写完、进程先退了）。 */
    @Test
    public void staleLegacyIsRemovedImmediately() throws Exception {
        clear(WriteQueue.Kind.DELETED);
        File ndjson = WriteQueue.file(WriteQueue.Kind.DELETED);
        ndjson.getParentFile().mkdirs();
        Files.write(ndjson.toPath(), bytes("{\"op\":\"add\"}\n"));
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.DELETED);
        Files.write(legacy.toPath(), bytes("old\n"));
        WriteQueue.dropLegacyNow(WriteQueue.Kind.DELETED);
        assertFalse(legacy.isFile());
    }

    /**
     * ndjson 是空的、旧文件却有内容时**不删**：这是"ndjson 被截断"的样子，
     * 旧文件可能是唯一一份完整数据（4.3.9）。
     */
    @Test
    public void emptyNdjsonKeepsLegacyWithContent() throws Exception {
        clear(WriteQueue.Kind.DELETED);
        File ndjson = WriteQueue.file(WriteQueue.Kind.DELETED);
        ndjson.getParentFile().mkdirs();
        Files.write(ndjson.toPath(), new byte[0]);
        File legacy = WriteQueue.legacyFile(WriteQueue.Kind.DELETED);
        Files.write(legacy.toPath(), bytes("old\n"));
        WriteQueue.dropLegacyNow(WriteQueue.Kind.DELETED);
        assertTrue("ndjson 空而旧文件有内容：不能删", legacy.isFile());
        // 清理，免得影响别的用例
        assertTrue(legacy.delete());
    }

    /**
     * **索引被删之后，追加不往空文件里写碎行**。
     *
     * <p>V67 第 1 条的症状是"隔一段时间整个列表变成已删除"：运行中 `index.ndjson` 被删 / 被截断，
     * 下一次变更沿追加路径在 0 字节上重建了一个只包含后几行的文件——重启时 {@code CatalogIndex.load}
     * 读得出来（{@code ok=true}），于是绕过"索引丢了"的闸，只剩下那几条，其余条目静默丢失。
     *
     * <p>这里验三步：写前比大小 → 这次追加被退回（盘上仍然没有文件）→ 调用方拍全量之后恢复正常。
     */
    @Test
    public void appendRefusedWhenFileShrankBelowBaseline() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        WriteQueue.compact(WriteQueue.Kind.INDEX,
            new Fixed(bytes("{\"op\":\"v\",\"v\":1}\n{\"base\":1}\n")), true);
        WriteQueue.flushAndWait(5000L);
        WriteQueue.noteBaseline(WriteQueue.Kind.INDEX);
        assertFalse(WriteQueue.baselineLost(WriteQueue.Kind.INDEX));

        // 外部把索引删掉（就是 V67 那种做法）
        assertTrue(WriteQueue.file(WriteQueue.Kind.INDEX).delete());
        assertTrue(WriteQueue.baselineLost(WriteQueue.Kind.INDEX));

        WriteQueue.append(WriteQueue.Kind.INDEX, bytes("{\"late\":1}\n"), true);
        long startedAt = System.currentTimeMillis();
        // 给足 8 秒的等待上限：如果 flush 循环又把"必须整份重写"的槽拉回现在，这里会空转到超时
        WriteQueue.flushAndWait(8000L);
        long elapsed = System.currentTimeMillis() - startedAt;
        assertTrue("基线丢了就该立刻放弃冲洗这个槽，不能热循环到超时（实际 " + elapsed + "ms）",
            elapsed < 3000L);
        assertFalse("基线丢了就不能写碎文件：盘上不该冒出只有后几行的 index.ndjson",
            WriteQueue.file(WriteQueue.Kind.INDEX).isFile());
        assertTrue("写线程发现了基线丢失，要报给调用方", WriteQueue.rebuildNeeded(WriteQueue.Kind.INDEX));

        // 调用方（CatalogStore.flushDeferred）看到标记后拍一份全量：文件必须恢复成完整快照。
        // 不断言逐字内容——那批"发不出去"的 late 行会放回累积器（宁可重复一行也不丢），
        // 压缩写完之后它可能再接在快照后面（取舍：宁可重复一行也不丢）
        WriteQueue.compact(WriteQueue.Kind.INDEX,
            new Fixed(bytes("{\"op\":\"v\",\"v\":1}\n{\"base\":1}\n")), true);
        WriteQueue.flushAndWait(5000L);
        assertTrue(WriteQueue.file(WriteQueue.Kind.INDEX).isFile());
        String text = read(WriteQueue.Kind.INDEX);
        assertTrue("重写出来的必须是完整快照（带 v 行）", text.contains("\"op\":\"v\""));
        assertTrue(text.contains("\"base\":1"));
        assertFalse(WriteQueue.baselineLost(WriteQueue.Kind.INDEX));
        assertTrue(WriteQueue.isIdle());
    }

    /**
     * 换世界时旧世界的在途全量任务必须被代次拦下：不能等它编完把旧快照原子改名盖住新索引，
     * 也不能把它的基线 / 统计写回新世界；之后新世界的追加照常落盘。
     */
    @Test
    public void resetEpochDropsStaleInFlightCompact() throws Exception {
        clear(WriteQueue.Kind.HISTORY);
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        WriteQueue.compact(WriteQueue.Kind.HISTORY, new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                return bytes("stale-snapshot\n");
            }

            @Override
            public void encodeTo(OutputStream out) throws IOException {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                out.write(bytes("stale-snapshot\n"));
            }
        }, true);
        assertTrue("写线程应当开始编码旧快照", entered.await(5, TimeUnit.SECONDS));

        // 停服等不到 / 已超时：调用方（CatalogStore.reset）推进代次清空槽，然后新世界立刻追加
        WriteQueue.resetEpoch();
        WriteQueue.append(WriteQueue.Kind.HISTORY, bytes("new-world\n"), true);
        release.countDown();
        WriteQueue.flushAndWait(5000L);

        assertEquals("旧快照不能覆盖新世界的文件", "new-world\n",
            read(WriteQueue.Kind.HISTORY));
        assertTrue(WriteQueue.isIdle());
    }

    /** 槽里还没被取走的旧世界追加：resetEpoch 清掉后不会跟新世界的行拼进同一份文件。 */
    @Test
    public void resetEpochDropsQueuedAppend() throws Exception {
        clear(WriteQueue.Kind.DELETED);
        // 非紧急：静默 1 秒后才写，给 resetEpoch 留出确定的时间窗
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("old-world\n"), false);
        WriteQueue.resetEpoch();
        WriteQueue.append(WriteQueue.Kind.DELETED, bytes("new-world\n"), true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("new-world\n", read(WriteQueue.Kind.DELETED));
        assertTrue(WriteQueue.isIdle());
    }

    /**
     * 流式编码抛出的 {@link IOException}（盘满等）是 **IO 失败**，不是内容坏：
     * 要走 -1L 的重试路径、保住槽里的快照；不能包成 EncodeFailure 后两次就丢掉快照。
     */
    @Test
    public void encodeIoFailureIsRetriedAndKeepsSnapshot() throws Exception {
        clear(WriteQueue.Kind.INDEX);
        final AtomicInteger attempts = new AtomicInteger();
        WriteQueue.compact(WriteQueue.Kind.INDEX, new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                return bytes("{\"base\":0}\n");
            }

            @Override
            public void encodeTo(OutputStream out) throws IOException {
                if (attempts.incrementAndGet() <= 2) {
                    throw new IOException("disk full");
                }
                out.write(bytes("{\"base\":0}\n"));
            }
        }, true);
        WriteQueue.flushAndWait(5000L);
        assertEquals("{\"base\":0}\n", read(WriteQueue.Kind.INDEX));
        assertTrue("前两次 IO 失败之后应当还能重试成功（实际编码 " + attempts.get() + " 次）",
            attempts.get() >= 3);
    }

    /**
     * 代次判定与提交改名在同一个临界区：换世界落在编码结束之后时，旧世界的临时文件必须被丢弃、
     * 不能改名覆盖目标文件，临时文件也不留在盘上。
     */
    @Test
    public void resetEpochAfterEncodeNeverCommitsTempFile() throws Exception {
        clear(WriteQueue.Kind.HISTORY);
        final CountDownLatch encoded = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        WriteQueue.compact(WriteQueue.Kind.HISTORY, new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                return bytes("stale-snapshot\n");
            }

            @Override
            public void encodeTo(OutputStream out) throws IOException {
                encoded.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                out.write(bytes("stale-snapshot\n"));
            }
        }, true);
        assertTrue("写线程应当开始编码旧快照", encoded.await(5, TimeUnit.SECONDS));

        Field lockField = WriteQueue.class.getDeclaredField("LOCK");
        lockField.setAccessible(true);
        Object lock = lockField.get(null);
        synchronized (lock) {
            // 持锁推进代次（可重入）：写线程编码完也只能等这把锁，拿不到机会把旧快照改名过去
            WriteQueue.resetEpoch();
            release.countDown();
        }
        WriteQueue.append(WriteQueue.Kind.HISTORY, bytes("new-world\n"), true);
        WriteQueue.flushAndWait(5000L);

        assertEquals("旧快照不能覆盖新世界的文件", "new-world\n",
            read(WriteQueue.Kind.HISTORY));
        assertFalse("旧世界的临时文件必须清掉",
            new File(WriteQueue.file(WriteQueue.Kind.HISTORY).getPath() + ".tmp").isFile());
        assertTrue(WriteQueue.isIdle());
    }

    /**
     * G9-S4：追加任务在 checkEpoch 之后被卡住，期间换世界再放行——旧世界的行不能落进新世界的
     * 共享 ndjson；写完后发现代次不符要回滚到写前状态，新世界自己的追加照常落盘。
     */
    @Test
    public void resetEpochDuringBlockedAppendRollsBackOldLines() throws Exception {
        clear(WriteQueue.Kind.HISTORY);
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        WriteQueue.setAppendHookForTest(new WriteQueue.AppendHook() {
            @Override
            public void beforeAppend(WriteQueue.Kind kind, byte[] lines) {
                if (calls.getAndIncrement() == 0) {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
        WriteQueue.append(WriteQueue.Kind.HISTORY, bytes("old-world\n"), true);
        assertTrue("写线程应停在 checkEpoch 之后", entered.await(5, TimeUnit.SECONDS));

        WriteQueue.resetEpoch();
        WriteQueue.append(WriteQueue.Kind.HISTORY, bytes("new-world\n"), true);
        release.countDown();
        WriteQueue.flushAndWait(5000L);

        assertEquals("旧世界的追加必须回滚，不能污染新世界文件", "new-world\n",
            read(WriteQueue.Kind.HISTORY));
        assertTrue(WriteQueue.isIdle());
    }

    /**
     * G9-S8：追加写失败时若槽里已经有新的压缩快照，快照已包含这批内存变更，
     * 不能再把旧追加行放回累积器与快照叠加写出（否则 history 的 ev 重复）。
     */
    @Test
    public void newSnapshotDropsFailedAppendReplay() throws Exception {
        clear(WriteQueue.Kind.HISTORY);
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        WriteQueue.setAppendHookForTest(new WriteQueue.AppendHook() {
            @Override
            public void beforeAppend(WriteQueue.Kind kind, byte[] lines) throws IOException {
                if (calls.getAndIncrement() == 0) {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IOException("disk full");
                }
            }
        });
        WriteQueue.append(WriteQueue.Kind.HISTORY, bytes("ev1\n"), true);
        assertTrue("写线程应停在追加写入口", entered.await(5, TimeUnit.SECONDS));

        // 新快照拍的是当前内存状态：已经包含 ev1
        WriteQueue.compact(WriteQueue.Kind.HISTORY, new Fixed(bytes("ev1\nbase\n")), true);
        release.countDown();
        WriteQueue.flushAndWait(5000L);

        assertEquals("失败追加不能与快照叠加重复写 ev", "ev1\nbase\n",
            read(WriteQueue.Kind.HISTORY));
        assertTrue(WriteQueue.isIdle());
    }

    /** 写线程的引用（测试要"打断它"）。 */
    private static Thread workerThread() throws Exception {
        Field field = WriteQueue.class.getDeclaredField("worker");
        field.setAccessible(true);
        return (Thread) field.get(null);
    }

    private static WriteQueue.Snapshot counting(final AtomicInteger counter, final String text) {
        return new WriteQueue.Snapshot() {
            @Override
            public byte[] encode() {
                counter.incrementAndGet();
                return bytes(text);
            }
        };
    }

    /** 固定内容；`encode` 每次给的字节一样（不与可变状态打交道）。 */
    private static final class Fixed implements WriteQueue.Snapshot {
        private final byte[] data;

        Fixed(byte[] data) {
            this.data = data;
        }

        @Override
        public byte[] encode() {
            return data;
        }
    }
}
