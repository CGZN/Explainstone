package com.ginka.explainstone.server;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * NDJSON（一行一条 JSON）的读写设施：**追加写 + 坏行容错 + 原子替换**。
 *
 * <p><b>为什么不继续整份覆盖</b>：{@code index.ndjson} 在最坏情况下有几千条（几百 KB 到几 MB），
 * 而一次扫描、一次上传通常只改其中**一条**。整份重写的代价与"改了几条"无关，只与库的总规模有关：
 * 5000 首的服上改一首要写 1 MB，20–40 人服一天下来就是几十 GB 的写放大。改成追加之后，
 * 一次变更只写一条（几十到两百字节），与库的规模无关。
 *
 * <p><b>代价是文件会长</b>：同一个 id 被反复改写（补时长、改名、重新上传）会在文件里留下多条记录。
 * 所以必须配"定期压缩"——把当前状态全量写成新文件再原子替换，把历史记录一并扔掉。判据与时机在
 * {@code WriteQueue} 与 {@code CatalogStore.flushDeferred()}，这里只提供两个原语。
 *
 * <p><b>为什么一定要检查末尾换行</b>：上一进程可能在写最后一行时被强杀（或磁盘满），留下一条
 * 没有 {@code \n} 的半行。此时直接追加，新的第一行会**拼到那条半行后面**，把两条一起毁掉——
 * 一条坏行变成两条。所以 {@link #append} 在写之前先看末尾字节，不是 {@code \n} 就先补一个。
 * 补出来的那个换行让"半行"独立成行，读端按坏行跳过，只丢那一条。
 *
 * <p><b>读端不假设文件完整</b>：任何一行解析失败都只丢那一行（{@link #read} 只负责切行，
 * 解析在各 Index 类里做，异常各自吞掉并记账）。这是 NDJSON 相对单个大 JSON 的最大好处：
 * 大 JSON 破一个字节整份作废，行式文件破一行只丢一行。
 *
 * <p><b>但"丢哪一行"要紧</b>：末尾那一条半行是正常的崩溃残留（下一次追加前补的换行也是为它），
 * 文件中间的坏行则是"内容缺了一块"——索引要靠 {@link Lines#tailUnterminated} 把这两种分开，
 * 否则要么把常见的残留当成坏文件、要么让真损坏静默通过。
 */
final class Ndjson {

    /** 追加时补的那个换行。单独列出来，免得和业务字节混在一起看不清。 */
    private static final byte[] NEWLINE = new byte[] {'\n'};

    private Ndjson() {
    }

    /**
     * 读盘结果：切出来的行 + **末行是不是没有换行符**。
     *
     * <p>后者是判"这行坏了该不该紧张"的唯一依据：上一进程写最后一行时被强杀 / 磁盘写满，
     * 留下的正是"有内容、没有 {@code \n}"。文件**中间**的坏行不是这么来的（追加写只会毁末尾那一条），
     * 所以那是真的坏了，调用方要按"内容缺了一块"处理。
     */
    static final class Lines {
        final List<String> lines;
        final boolean tailUnterminated;

        Lines(List<String> lines, boolean tailUnterminated) {
            this.lines = lines;
            this.tailUnterminated = tailUnterminated;
        }
    }

    /**
     * 读全部行：按 {@code \n} 切、去掉行尾 {@code \r}、**跳过空行**。
     *
     * @return 行文本（不含换行符）与末行标志；文件不存在返回空结果；读取失败返回 {@code null}
     *         （调用方要区分"空文件"与"读不了"：前者是正常状态，后者不该被当成"没有数据"覆盖掉）
     */
    static Lines read(File file) {
        if (file == null || !file.isFile()) {
            return new Lines(new ArrayList<String>(), false);
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file.toPath());
        } catch (IOException e) {
            return null;
        }
        // 记事本一类编辑器会给 UTF-8 文件加 BOM。不剥掉的话第一行必然解析失败——而"第一行坏了"
        // 在别处是"文件中间有坏行"的信号，一个 BOM 就足以把整份索引变成不可信
        int begin = 0;
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB
            && (bytes[2] & 0xFF) == 0xBF) {
            begin = 3;
        }
        boolean terminated = bytes.length == 0 || bytes[bytes.length - 1] == '\n';
        List<String> lines = new ArrayList<String>();
        boolean tail = false;
        int start = begin;
        for (int i = begin; i <= bytes.length; i++) {
            if (i < bytes.length && bytes[i] != '\n') {
                continue;
            }
            int end = i;
            // 手工编辑过的文件可能是 CRLF：行尾那个 '\r' 不属于内容
            if (end > start && bytes[end - 1] == '\r') {
                end--;
            }
            if (end > start) {
                String line = new String(bytes, start, end - start, StandardCharsets.UTF_8);
                // 只有空白的行也算空行：手改过的文件常在行尾/行首留空格，
                // 把一行"  "当成一条记录会变成一条必然解析失败的坏行，白白刷日志
                if (!line.trim().isEmpty()) {
                    lines.add(line);
                    // 走到文件末尾、又没有换行收尾：这一条就是那个半行
                    if (i == bytes.length && !terminated) {
                        tail = true;
                    }
                }
            }
            start = i + 1;
        }
        return new Lines(lines, tail);
    }

    /** 只要行文本（不关心末行标志的调用方用这个）。 */
    static List<String> readLines(File file) {
        Lines read = read(file);
        return read == null ? null : read.lines;
    }

    /**
     * 追加若干行（{@code bytes} 必须以 {@code \n} 结尾）。
     *
     * <p>末尾不是换行就先补一个：理由见类注释（半行 + 新行会一起坏）。
     * 目录不存在会先建——第一次运行时 {@code config/explainstone/} 可能还没被别的路径创建。
     */
    static void append(File file, byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        createParent(file);
        byte[] payload = bytes;
        if (!endsWithNewline(file)) {
            payload = new byte[bytes.length + NEWLINE.length];
            System.arraycopy(NEWLINE, 0, payload, 0, NEWLINE.length);
            System.arraycopy(bytes, 0, payload, NEWLINE.length, bytes.length);
        }
        Files.write(file.toPath(), payload, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * 整份替换：先写 {@code .tmp} 再原子改名（网络盘/旧 FAT 上退化成普通覆盖）。
     *
     * <p>压缩走这条路：压缩期间崩掉，旧文件仍然完整，只是这一轮压缩白做。
     */
    static void replace(File file, byte[] bytes) throws IOException {
        createParent(file);
        File tmp = new File(file.getPath() + ".tmp");
        try {
            Files.write(tmp.toPath(), bytes);
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
    }

    /** 流式内容（写到临时文件）：大快照不用先在内存里拼出整份 byte[]。 */
    interface Writer {
        void writeTo(OutputStream out) throws IOException;
    }

    /**
     * 同 {@link #replace(File, byte[])}，但内容边编码边写进临时文件，写完再原子改名。
     *
     * <p>与字节版同样先写 `.tmp`：写一半失败（编码抛异常 / 盘满 / `Error`）会删掉临时文件，原文件不动。
     * 失败原因一律原样抛出，不吞异常；`Error`（如 OOM / 断言）也要清理，否则盘上会留下半份 `.tmp`。
     *
     * @return 临时文件（调用方随后经 {@link #commitTemp} 改名；改名失败时由它清理）
     */
    static File writeTemp(File file, Writer content) throws IOException {
        createParent(file);
        File tmp = new File(file.getPath() + ".tmp");
        boolean ok = false;
        try {
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp))) {
                content.writeTo(out);
            }
            ok = true;
            return tmp;
        } finally {
            if (!ok) {
                tmp.delete();
            }
        }
    }

    /**
     * 把 {@link #writeTemp} 写好的临时文件原子改名到目标位置（网络盘/旧 FAT 上退化成普通覆盖）。
     *
     * <p>拆成"写临时文件"与"提交改名"两步，是为了让调用方能在两者之间持有自己的锁：
     * 代次判定与改名必须在同一个临界区里，否则换世界恰好落在判定与改名之间时，
     * 旧世界的临时文件仍会盖住新世界的文件。
     *
     * @return 提交后的文件字节数（写线程拿它更新基线）
     */
    static long commitTemp(File tmp, File file) throws IOException {
        try {
            long total = tmp.length();
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return total;
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
    }

    /** 写临时文件再原子改名（{@link #writeTemp} + {@link #commitTemp} 的组合）。 */
    static long replace(File file, Writer content) throws IOException {
        return commitTemp(writeTemp(file, content), file);
    }

    /** 文件当前大小；不存在算 0（排障与压缩判据用）。 */
    static long sizeOf(File file) {
        return file != null && file.isFile() ? file.length() : 0L;
    }

    /**
     * 把文件截到指定大小（追加写跨世界回滚用，G9-S4）。
     *
     * <p>调用方在写线程锁内调用，且没有其它写者；文件不存在时什么都不做。
     */
    static void truncate(File file, long size) throws IOException {
        if (file == null || !file.isFile()) {
            return;
        }
        RandomAccessFile raf = new RandomAccessFile(file, "rw");
        try {
            raf.setLength(Math.max(0L, size));
        } finally {
            raf.close();
        }
    }

    /**
     * 末尾是不是换行。
     *
     * <p>空文件与不存在都算"是"——空文件直接从第一行开始写，前面不需要空行。
     */
    private static boolean endsWithNewline(File file) throws IOException {
        if (!file.isFile() || file.length() <= 0L) {
            return true;
        }
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            raf.seek(file.length() - 1L);
            return raf.read() == '\n';
        } finally {
            raf.close();
        }
    }

    private static void createParent(File file) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create dir: " + parent);
        }
    }
}
