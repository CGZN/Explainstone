package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

import com.ginka.explainstone.media.Codec;

/**
 * {@code rejected/} 那几行：接在投放口之后、原因能从"名字 + 体积"反推、**永远不可点**。
 *
 * <p>为什么值得单测：这一段的判据与投放口那边是**同源重算**（{@code DropStore} 挪文件时不落
 * "为什么被拒"的清单），算错不会崩，只会把玩家指到错的方向——比如把一份 10 MiB 的文件说成
 * "格式不对"，他会去转格式，而不是去压缩。
 */
public class RejectedRowsTest {

    private static LocalFile file(String name, long bytes) {
        return new LocalFile(new File(name), name, bytes, 0L, Codec.UNKNOWN);
    }

    private static LocalTrackStatus.Row row(String name, long bytes) {
        // 本类与 Row 同包，直接造一行「可上传」当投放口那侧的代表
        return new LocalTrackStatus.Row(name, bytes, LocalTrackStatus.State.READY, null);
    }

    @Test
    public void rejectedComesAfterTheDropRows() {
        List<LocalTrackStatus.Row> kept = new ArrayList<LocalTrackStatus.Row>();
        kept.add(row("a.ogg", 10L));
        kept.add(row("b.ogg", 20L));
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.withRejected(kept,
            Arrays.asList(file("c.mp3", 30L)), 0L);
        assertEquals(3, rows.size());
        assertEquals("a.ogg", rows.get(0).name);
        assertEquals("b.ogg", rows.get(1).name);
        // 接在最后：混排会让"哪几首能传"要靠颜色分辨
        assertEquals("c.mp3", rows.get(2).name);
        assertEquals(LocalTrackStatus.State.REJECTED, rows.get(2).state);
    }

    @Test
    public void reasonIsRecomputedFromNameAndSize() {
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.withRejected(null, Arrays.asList(
            file("song.mp3", 1024L),          // 格式不对
            file("empty.ogg", 0L),            // 空文件
            file("big.ogg", 40L * 1024 * 1024), // 超 32 MiB
            file("hash0000.ogg", 1024L)       // 都合格却在这里：下架后的残留
        ), 0L);
        assertEquals("not_ogg", rows.get(0).reason);
        assertEquals("empty", rows.get(1).reason);
        assertEquals("too_large", rows.get(2).reason);
        assertEquals("detached", rows.get(3).reason);
    }

    @Test
    public void perServerLimitIsTheOneUsed() {
        // 服主把单文件上限压到 8 MiB：10 MiB 这份放在投放口是「不可上传」，在拒收区就该说"超限"
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.withRejected(null,
            Collections.singletonList(file("ten.ogg", 10L * 1024 * 1024)), 8L * 1024 * 1024);
        assertEquals("too_large", rows.get(0).reason);
    }

    @Test
    public void rejectedRowsAreNeverActionable() {
        // 这一条是「全部上传」与点击的唯一闸：UploadBatch 只看 actionable()
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.withRejected(null, Arrays.asList(
            file("a.ogg", 1024L), file("b.mp3", 1024L)), 0L);
        for (LocalTrackStatus.Row row : rows) {
            assertFalse(row.actionable());
        }
    }

    @Test
    public void nameIsKeptExactlyAsOnDisk() {
        // 不 sanitize：这一行点到的作用是"让你在 rejected/ 里找得到它"，
        // 换成曲目名反而与文件夹里看到的名字对不上
        List<LocalTrackStatus.Row> rows = LocalTrackStatus.withRejected(null,
            Collections.singletonList(file("我的 歌 (1).mp3", 1024L)), 0L);
        assertEquals("我的 歌 (1).mp3", rows.get(0).name);
    }

    @Test
    public void emptyOrMissingRejectDirChangesNothing() {
        List<LocalTrackStatus.Row> kept = new ArrayList<LocalTrackStatus.Row>();
        kept.add(row("a.ogg", 10L));
        assertEquals(1, LocalTrackStatus.withRejected(kept, null, 0L).size());
        assertEquals(1, LocalTrackStatus.withRejected(kept,
            Collections.<LocalFile>emptyList(), 0L).size());
        assertTrue(LocalTrackStatus.withRejected(null,
            Collections.<LocalFile>emptyList(), 0L).isEmpty());
        // 三个入参都可以是 null：界面每 0.5 秒直接 addAll，抛一次空指针就是一帧黑屏
        assertTrue(LocalTrackStatus.withRejected(null, null, 0L).isEmpty());
    }
}
