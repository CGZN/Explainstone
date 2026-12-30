package com.ginka.explainstone.client;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.concurrent.RejectedExecutionException;

import com.ginka.explainstone.client.gui.GuiText;
import com.ginka.explainstone.logic.AdmissionRules;
import com.ginka.explainstone.logic.LocalAudioIndex;
import com.ginka.explainstone.net.ChunkPlan;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketUploadChunk;
import com.ginka.explainstone.net.PacketUploadDone;
import com.ginka.explainstone.util.Log;

/**
 * 客户端上传的发块、读块与 Ogg 预检流水：后台读派发、读结果归并、发包与收尾。
 *
 * <p>任务状态仍住在 {@link Uploader.Job}、队列与每 tick 时钟住在 {@link Uploader.State}；
 * 后台读提交口仍是 {@link Uploader#IO}，预检口仍是 {@link Uploader#PROBE}；回主线程仍经
 * {@link ClientThreads}。这里不持有独立状态。
 */
final class UploadTransfer {

    /** 后台最多预读几块（8×28KB≈224KB）：够主线程连续发几 tick，又不会把整个文件读进内存。 */
    static final int PREFETCH_CHUNKS = 8;

    private UploadTransfer() {
    }

    /**
     * 提交时异步看一眼是不是真 Ogg（与投放口 / 准入门槛同一口径）。
     *
     * <p>读 8KB（{@code logic/AdmissionRules}）放在后台线程，点击上传不在主线程做同步磁盘读；
     * 结论仍用同一句提示写回界面/聊天栏（{@code notify} 必须回主线程）。
     */
    static void checkOggAsync(final Uploader.Job target) {
        final File file = target.file;
        final String name = target.name;
        final long size = target.size;
        try {
            ClientThreads.execute(Uploader.PROBE, new Runnable() {
                @Override
                public void run() {
                    // 判据只有一条（logic/AdmissionRules）：只有"确定认不出"才提醒；
                    // "读不到"是判不了，不该冤枉玩家说这是坏文件
                    AdmissionRules.Decision decision = AdmissionRules.probe(file);
                    if (decision != AdmissionRules.Decision.REJECT) {
                        if (decision == AdmissionRules.Decision.UNDECIDED) {
                            Log.debug("upload probe undecided name=" + name + " size=" + size);
                        }
                        return;
                    }
                    Log.warn("upload warn not-ogg name=" + name + " size=" + size
                        + " (upload continues, the server will reject it)");
                    ClientThreads.postToMain(new Runnable() {
                        @Override
                        public void run() {
                            // 期间可能已取消 / 断线 / 换服：旧任务的提示不能落到新会话的界面上
                            if (!UploadQueue.isLive(target)) {
                                Log.debug("upload not-ogg hint dropped name=" + target.name);
                                return;
                            }
                            Uploader.notify(target.quiet,
                                GuiText.format("msg.explainstone.upload.not_ogg_hint", name));
                        }
                    });
                }
            });
        } catch (RejectedExecutionException ignored) {
            // 关停中：一句提示不值得阻塞退出
        }
    }

    /**
     * 发一块后台已读好的分片；返回 false = 这一轮该停下了（没块就绪 / 该转等收尾 / 出错）。
     *
     * <p>顺序与旧 {@code sendOne} 一致：先看是不是发完了（发 {@code DONE} 转等回执），再从队列取下一块。
     * 区别只在"块从哪来"——后台读好后排队，主线程不再自己做 seek/read。
     */
    static boolean sendReady(Uploader.Job current) {
        if (current.nextChunk >= current.chunkCount) {
            // 片发完了：显式收尾，等服务端复核 sha1 再登记
            current.phase = UploadPhases.WAIT_DONE;
            current.lastTick = Uploader.STATE.tick;
            ModNetwork.sendToServer(new PacketUploadDone(current.id));
            return false;
        }
        if (current.ready.isEmpty()) {
            return false;
        }
        Uploader.ReadChunk chunk = current.ready.pollFirst();
        if (chunk.error != null) {
            current.readFailed = true;
            Uploader.failWithIndex(current,
                GuiText.format("msg.explainstone.upload.read_failed", chunk.error),
                LocalAudioIndex.REASON_READ_FAILED);
            return false;
        }
        if (chunk.index != current.nextChunk) {
            // 同线程顺序读理论上不会乱序；真出现就停下，绝不把片发到错的位置
            current.readFailed = true;
            Uploader.failWithIndex(current, GuiText.format("msg.explainstone.upload.read_failed",
                "chunk " + chunk.index + " expected " + current.nextChunk),
                LocalAudioIndex.REASON_READ_FAILED);
            return false;
        }
        ModNetwork.sendToServer(new PacketUploadChunk(current.id, chunk.index, chunk.data));
        current.nextChunk++;
        current.lastTick = Uploader.STATE.tick;
        // "上传中"只在日志里报一次，而且只对"不止一片"的文件报：聊天栏里界面已经显示「上传中」，
        // 单片的歌三条消息连着出只是噪音（附录 F 的「聊天栏 vs 日志」）
        if (!current.announcedUploading && current.nextChunk > 0 && current.chunkCount > 1) {
            current.announcedUploading = true;
            Log.debug("upload chunking name=" + current.name
                + " chunks=" + current.chunkCount + " bytes=" + current.size);
        }
        return true;
    }

    /** 给后台派读任务，保持"待发 + 在途"不超过 {@link #PREFETCH_CHUNKS} 块。 */
    static void pumpReads(final Uploader.Job current) {
        if (current.readerReleased || current.readFailed) {
            return;
        }
        while (current.ready.size() + current.buffered.size() + current.readsInFlight
            < PREFETCH_CHUNKS && current.readNext < current.chunkCount) {
            final int index = current.readNext++;
            final int length = ChunkPlan.chunkLength(index, current.size, ChunkPlan.CHUNK_BYTES);
            current.readsInFlight++;
            try {
                ClientThreads.execute(Uploader.IO, new Runnable() {
                    @Override
                    public void run() {
                        readChunk(current, index, length);
                    }
                });
            } catch (RejectedExecutionException e) {
                current.readsInFlight--;
                current.readNext--;
                current.readFailed = true;
                Uploader.failWithIndex(current,
                    GuiText.format("msg.explainstone.upload.read_failed",
                        String.valueOf(e.getMessage())),
                    LocalAudioIndex.REASON_READ_FAILED);
                return;
            }
        }
    }

    /** 只在 {@code explainstone-upload-io} 线程跑：打开句柄（懒打开）、定位、读一块，然后交回主线程。 */
    static void readChunk(final Uploader.Job target, final int index, final int length) {
        if (target.readerReleased) {
            return;
        }
        byte[] data = null;
        String error = null;
        try {
            if (target.ioIn == null) {
                target.ioIn = new RandomAccessFile(target.file, "r");
            }
            target.ioIn.seek(ChunkPlan.chunkStart(index, ChunkPlan.CHUNK_BYTES));
            data = new byte[length];
            target.ioIn.readFully(data);
        } catch (IOException e) {
            error = String.valueOf(e.getMessage());
        } catch (Throwable t) {
            // 任何失败都必须交回一份结果：不交的话 readsInFlight 永不归零、预读窗口卡死
            error = String.valueOf(t);
        }
        // 一律入队由主线程取走：不依赖 Minecraft 实例是否存在
        Uploader.STATE.READ_RESULTS.add(
            new Uploader.ReadResult(target, new Uploader.ReadChunk(index, data, error)));
    }

    /** 主线程收下一块读结果：按索引排进待发队列；出错就整任务失败（走同一失败出口）。 */
    static void onChunkRead(Uploader.Job target, Uploader.ReadChunk result) {
        if (Uploader.STATE.job != target || target.readerReleased) {
            return;
        }
        target.readsInFlight--;
        if (target.readFailed) {
            return;
        }
        target.lastTick = Uploader.STATE.tick;
        if (result.error != null) {
            target.readFailed = true;
            target.ready.clear();
            target.buffered.clear();
            Uploader.failWithIndex(target,
                GuiText.format("msg.explainstone.upload.read_failed", result.error),
                LocalAudioIndex.REASON_READ_FAILED);
            return;
        }
        if (result.index == target.nextResult) {
            target.ready.addLast(result);
            target.nextResult++;
            while (true) {
                Uploader.ReadChunk waiting =
                    target.buffered.remove(Integer.valueOf(target.nextResult));
                if (waiting == null) {
                    break;
                }
                target.ready.addLast(waiting);
                target.nextResult++;
            }
        } else {
            target.buffered.put(Integer.valueOf(result.index), result);
        }
        pumpReads(target);
    }
}
