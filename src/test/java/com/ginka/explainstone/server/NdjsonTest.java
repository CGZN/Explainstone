package com.ginka.explainstone.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * {@link Ndjson}：行式文件的读写原语。
 *
 * <p>这里最要紧的一条是 {@link #appendRepairsHalfWrittenLastLine()}：上一进程在写最后一行时
 * 被强杀，留下一条没有换行的半行。此时直接追加，新的第一行会拼到半行后面，**两条一起坏**。
 * 补一个换行就能让坏行独立成行、被读端跳过，只丢那一条。
 */
public class NdjsonTest {

    private static File dir;

    @BeforeClass
    public static void setUp() throws Exception {
        dir = Files.createTempDirectory("explainstone-ndjson").toFile();
    }

    @AfterClass
    public static void tearDown() {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        dir.delete();
    }

    private static File temp(String name) {
        return new File(dir, name);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    /** 空行跳过、CRLF 的行尾 {@code \r} 去掉、末尾没有换行的最后一行也要读出来。 */
    @Test
    public void readLinesSkipsBlankAndStripsCr() throws Exception {
        File file = temp("read-lines.ndjson");
        Files.write(file.toPath(), bytes("a\r\n\nb\n  \nc"));
        List<String> lines = Ndjson.readLines(file);
        assertEquals(3, lines.size());
        assertEquals("a", lines.get(0));
        assertEquals("b", lines.get(1));
        assertEquals("c", lines.get(2));
    }

    /** 文件不存在：返回空列表（调用方按"全新安装"处理），不报错。 */
    @Test
    public void readLinesMissingFileIsEmpty() {
        List<String> lines = Ndjson.readLines(temp("does-not-exist.ndjson"));
        assertTrue(lines.isEmpty());
    }

    /**
     * 末行有没有换行收尾要能看出来：索引靠它区分"崩溃留下的半行"与"文件中间真的坏了"。
     */
    @Test
    public void readReportsUnterminatedTail() throws Exception {
        File tail = temp("tail.ndjson");
        Files.write(tail.toPath(), bytes("a\nb"));
        Ndjson.Lines read = Ndjson.read(tail);
        assertTrue(read.tailUnterminated);
        assertEquals(2, read.lines.size());

        File closed = temp("closed.ndjson");
        Files.write(closed.toPath(), bytes("a\nb\n"));
        assertFalse(Ndjson.read(closed).tailUnterminated);

        // 末尾只有空白：那一行根本没被当成记录，也就不算半行
        File blank = temp("blank-tail.ndjson");
        Files.write(blank.toPath(), bytes("a\n   "));
        Ndjson.Lines blankRead = Ndjson.read(blank);
        assertEquals(1, blankRead.lines.size());
        assertFalse(blankRead.tailUnterminated);
    }

    /**
     * 记事本一类编辑器加的 UTF-8 BOM 要剥掉：留着它第一行必然解析失败，而"第一行坏了"在索引那边
     * 是"内容缺了一块"的信号——一个 BOM 就足以让整份索引禁写。
     */
    @Test
    public void readStripsUtf8Bom() throws Exception {
        File file = temp("bom.ndjson");
        byte[] bom = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] text = bytes("{\"op\":\"v\"}\n");
        byte[] all = new byte[bom.length + text.length];
        System.arraycopy(bom, 0, all, 0, bom.length);
        System.arraycopy(text, 0, all, bom.length, text.length);
        Files.write(file.toPath(), all);
        List<String> lines = Ndjson.readLines(file);
        assertEquals(1, lines.size());
        assertEquals("{\"op\":\"v\"}", lines.get(0));
    }

    /**
     * **半行修复**：文件末尾没有换行时，追加前必须先补一个。
     *
     * <p>不补的话，新行会贴在半行后面：{@code half + new} 变成一条坏行，本来只该丢一条，
     * 结果丢两条。
     */
    @Test
    public void appendRepairsHalfWrittenLastLine() throws Exception {
        File file = temp("half.ndjson");
        // 模拟"上一进程写到一半被强杀"：最后一行没有换行
        Files.write(file.toPath(), bytes("good\nhalf"));
        Ndjson.append(file, bytes("next\n"));
        assertEquals("good\nhalf\nnext\n", read(file));
        List<String> lines = Ndjson.readLines(file);
        assertEquals(3, lines.size());
        assertEquals("half", lines.get(1));
        assertEquals("next", lines.get(2));
    }

    /** 普通追加：接到已有内容后面，不动已有行。 */
    @Test
    public void appendKeepsExistingContent() throws Exception {
        File file = temp("append.ndjson");
        Ndjson.append(file, bytes("one\n"));
        Ndjson.append(file, bytes("two\n"));
        assertEquals("one\ntwo\n", read(file));
    }

    /** 目录不存在时自己建（第一次运行时 `config/explainstone/` 可能还没被创建）。 */
    @Test
    public void appendCreatesParentDirectory() throws Exception {
        File file = new File(new File(dir, "nested"), "x.ndjson");
        Ndjson.append(file, bytes("x\n"));
        assertEquals("x\n", read(file));
    }

    /** 替换：整份覆盖，旧的字节一个都不留。 */
    @Test
    public void replaceOverwritesEverything() throws Exception {
        File file = temp("replace.ndjson");
        Ndjson.append(file, bytes("old-1\nold-2\n"));
        Ndjson.replace(file, bytes("new\n"));
        assertEquals("new\n", read(file));
        // 临时文件不该留下：留下的 `.tmp` 会被下一次替换当成垃圾（而且看起来像文件坏了）
        assertTrue(!new File(file.getPath() + ".tmp").exists());
    }

    /** 空字节的追加是空操作：不该把文件创建出来（否则第一次"没有变更"也会留个空文件）。 */
    @Test
    public void appendEmptyDoesNothing() throws Exception {
        File file = temp("empty.ndjson");
        Ndjson.append(file, new byte[0]);
        assertTrue(!file.exists());
    }

    /**
     * `writeTemp` 失败清理要覆盖 `Error`：只捕获 `IOException` / `RuntimeException` 时，
     * 编码过程抛出的 `Error` 会在盘上留下半份 `.tmp` 且原异常照常上抛。
     */
    @Test
    public void writeTempCleansTempOnError() throws Exception {
        File file = temp("write-temp-error.ndjson");
        Files.write(file.toPath(), bytes("old\n"));
        final Error boom = new Error("boom");
        Error caught = null;
        try {
            Ndjson.writeTemp(file, new Ndjson.Writer() {
                @Override
                public void writeTo(OutputStream out) throws IOException {
                    out.write(bytes("partial"));
                    throw boom;
                }
            });
        } catch (Error e) {
            caught = e;
        }
        assertSame(boom, caught);
        assertFalse(new File(file.getPath() + ".tmp").exists());
        assertEquals("old\n", read(file));
    }
}
