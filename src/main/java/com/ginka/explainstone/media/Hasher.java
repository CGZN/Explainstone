package com.ginka.explainstone.media;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 算音频文件的 `<sha1>`（内容寻址 id）。纯 `java.io` / `java.security`，不引用 Minecraft。
 *
 * <p><b>为什么 id 是内容哈希</b>（决策 O/V）：文件名会被改、同名文件内容会被换、换台机器可能重名。
 * 内容哈希让"同一首歌"在任何机器、任何名字下都是同一个 id，去重与缓存校验都变成一句话。
 *
 * <p><b>为什么必须分块流式算</b>：一首 5MB 的歌整读进内存只为算哈希，峰值内存就等于整首歌。
 * 这里固定 64KB 缓冲，内存占用与文件大小无关。
 *
 * <p>调用方（`CatalogStore`）负责**控制频率**：一次只算一个文件，别在 tick 里连算几十首。
 */
public final class Hasher {

    /** 读盘缓冲：64KB 是顺序读的甜点，再大对哈希没帮助。 */
    private static final int BUFFER_BYTES = 64 * 1024;

    private Hasher() {
    }

    /** 新建一个 SHA-1 摘要器：给"边收边算"的场景用（客户端下载时不重读一遍整文件）。 */
    public static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            // Java 8 一定带 SHA-1；真没有也只能当致命错误，不能悄悄退化成"没有 id"
            throw new IllegalStateException("JVM 不支持 SHA-1", e);
        }
    }

    /** 收尾：把摘要器变成 id。调用后摘要器被重置（与 {@link MessageDigest#digest()} 一致）。 */
    public static TrackId finish(MessageDigest digest) {
        return TrackId.fromDigest(digest.digest());
    }

    /**
     * **一遍读完，同时算 sha1 并写出副本**：服务端登记新曲目时用这条。
     *
     * <p>为什么要有：登记一首新歌原本是"整读一遍算哈希、再整读一遍复制"，同一个文件读两次。
     * 合并成一次之后只剩"读一遍 + 写一遍"，少掉的那一趟在大曲库（超出页缓存）与冷缓存时最明显；
     * 文件刚被拷进投放口时第二遍本来就走页缓存，省下的是内存带宽而不是磁盘——所以这条的收益
     * 取决于缓存命中，别指望它把导入时间砍半。
     *
     * <p>**目标文件由调用方给**（临时名），落成正式名要等哈希算完才知道叫什么，见
     * {@code StoreFiles#settle}。写失败时把 {@code target} 删掉再抛：半截文件留在
     * `store/` 里会被下一次孤儿清扫当成真身。
     *
     * @return 内容的 sha1；{@code target} 里是完整副本
     * @throws IOException 读源文件或写目标文件失败（目标已被删掉）
     */
    public static TrackId sha1OfWhileCopying(File source, File target) throws IOException {
        MessageDigest digest = newDigest();
        byte[] buffer = new byte[BUFFER_BYTES];
        boolean written = false;
        try {
            InputStream in = new FileInputStream(source);
            try {
                OutputStream out = new FileOutputStream(target);
                try {
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        digest.update(buffer, 0, read);
                        out.write(buffer, 0, read);
                    }
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            written = true;
            return finish(digest);
        } finally {
            if (!written) {
                // 半截副本没有价值，留着只会让下一次清扫把它当"孤儿真身"挪进 rejected/
                target.delete();
            }
        }
    }

    /** 哈希计算的取消检查：每读一块（64KB）问一次，取消后尽快停手，不再白读慢盘（G9-C5）。 */
    public interface Cancellation {
        boolean isCancelled();
    }

    /**
     * @return 文件的 sha1（40 位小写十六进制）
     * @throws IOException 文件读不了（不存在、被占用、权限）
     */
    public static TrackId sha1Of(File file) throws IOException {
        return sha1Of(file, null);
    }

    /**
     * 同 {@link #sha1Of(File)}，但支持取消：每读完一块检查一次 {@code cancellation}，
     * 已取消就抛 {@link IOException}（调用方按"任务已作废"静默丢弃，不当作读盘失败报错）。
     */
    public static TrackId sha1Of(File file, Cancellation cancellation) throws IOException {
        MessageDigest digest = newDigest();
        byte[] buffer = new byte[BUFFER_BYTES];
        InputStream in = new FileInputStream(file);
        try {
            int read;
            while ((read = in.read(buffer)) > 0) {
                if (cancellation != null && cancellation.isCancelled()) {
                    throw new IOException("hash cancelled");
                }
                digest.update(buffer, 0, read);
            }
            if (cancellation != null && cancellation.isCancelled()) {
                throw new IOException("hash cancelled");
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // 只读流，关不掉不影响哈希结果
            }
        }
        return finish(digest);
    }
}
