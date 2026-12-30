package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

import org.junit.Test;

import com.ginka.explainstone.audio.AudioBackend;
import com.ginka.explainstone.audio.AudioException;
import com.ginka.explainstone.audio.AudioTrack;
import com.ginka.explainstone.audio.PcmSource;
import com.ginka.explainstone.logic.LocalPlayability;
import com.ginka.explainstone.logic.RetryBackoff;

import net.minecraft.util.math.BlockPos;

/**
 * {@link SourceGroup} 的两条"会被冲掉 / 会空转"的客户端状态：
 * <ul>
 *   <li>对账判了 {@code RESTART_AND_SKIP} 之后记下的起播目标，不能被下一 tick 的快照数字冲掉；</li>
 *   <li>打不开的文件要进冷却（逐次拉长），文件被换掉则立刻解除；
 *       否则一份不可播的文件会让客户端每 tick 重读整个文件。</li>
 * </ul>
 */
public class SourceGroupTest {

    private static BlockPos pos() {
        return new BlockPos(1, 64, 2);
    }

    @Test
    public void pendingSeekOverridesSnapshotClockUntilConsumed() {
        SourceGroup group = new SourceGroup(pos(), "song.ogg");
        assertEquals("没有对账目标时按快照时钟走", 1234L, group.effectiveElapsedMs(1234L, 1000L));

        group.requestSeek(5000L, 1000L);
        assertTrue(group.hasPendingSeek());
        assertEquals("对账目标优先于旧快照", 5000L, group.effectiveElapsedMs(1234L, 1000L));
        assertEquals("等了一百五十毫秒才建源：目标要跟着往前补", 5150L,
            group.effectiveElapsedMs(1234L, 1150L));

        group.consumePendingSeek();
        assertFalse("建源消费掉之后不再覆盖快照", group.hasPendingSeek());
        assertEquals(1234L, group.effectiveElapsedMs(1234L, 1160L));
    }

    /**
     * G9-C7：重来一次（单曲循环 / 自愈）必须从当前时刻的 0 起播，不能被快照里的旧进度覆盖；
     * 时长未知时若沿用旧进度，重开会直接落到曲末立即结束。
     */
    @Test
    public void restartSchedulesZeroSeekForNextTick() {
        SourceGroup group = new SourceGroup(pos(), "song.ogg");
        group.requestSeek(5000L, 1000L);
        group.restart(1000L);
        assertTrue("重来一次要留下 0 起播目标，不能被快照旧进度冲掉",
            group.hasPendingSeek());
        assertEquals("重建当时从 0 起播", 0L, group.effectiveElapsedMs(1234L, 1000L));
        assertEquals("目标照常随经过的毫秒往前补", 50L, group.effectiveElapsedMs(1234L, 1050L));
        group.consumePendingSeek();
        assertFalse("建源消费掉之后才回到快照时钟", group.hasPendingSeek());
    }

    @Test
    public void failedOpenCoolsDownWithBackoffAndNewFileClearsIt() throws Exception {
        File file = File.createTempFile("explainstone-backoff", ".ogg");
        try {
            SourceGroup group = new SourceGroup(pos(), "bad.ogg");
            group.file = file;

            long t0 = 1000L;
            assertFalse("没失败过不该在冷却", group.openCoolingDown(t0));
            group.noteOpenFailed(t0);
            long firstRetry = t0 + RetryBackoff.delayTicks(1) * 50L;
            assertTrue("刚失败后应在冷却里", group.openCoolingDown(t0 + 1));
            assertTrue(group.openCoolingDown(firstRetry - 1));
            assertFalse("第一次冷却到点应放行重试", group.openCoolingDown(firstRetry));

            group.noteOpenFailed(firstRetry);
            long secondRetry = firstRetry + RetryBackoff.delayTicks(2) * 50L;
            assertTrue("连续失败第二次冷却更长",
                group.openCoolingDown(firstRetry + RetryBackoff.delayTicks(1) * 50L + 1));
            assertFalse(group.openCoolingDown(secondRetry));

            // 文件被换掉（补全 / 重新下载）：指纹（大小、修改时间）变了，冷却立即失效
            FileOutputStream out = new FileOutputStream(file);
            try {
                out.write(new byte[] {1, 2, 3});
            } finally {
                out.close();
            }
            assertFalse("换过文件就不该再等冷却", group.openCoolingDown(firstRetry + 1));

            group.noteOpenSucceeded();
            assertFalse("成功一次就清掉冷却记录", group.openCoolingDown(t0));
        } finally {
            file.delete();
        }
    }

    /**
     * 打不开的失败要以受限枚举留在组上（绑定代次与文件指纹），成功 / 换文件 / 换代次都清掉。
     *
     * <p>界面上的"正在播放"说的是**服务端**在不在播；本设备为什么不出声是另一回事。
     * 原因丢了，这次失败就只剩日志里的一行 WARN，玩家在界面上看不出任何异样。
     */
    @Test
    public void failedOpenRecordsStructuredReasonAndInvalidatesIt() throws Exception {
        File file = File.createTempFile("explainstone-open-reason", ".ogg");
        try {
            SourceGroup group = new SourceGroup(pos(), "bad.ogg");
            group.file = file;
            assertNull("没失败过不该有原因", group.openFailure());

            PlaybackDriver.drive(new FailingBackend(), group, 1.0f, false, 1000L);
            assertEquals("失败原因要落在受限枚举上",
                LocalPlayability.Failure.UNSUPPORTED, group.openFailure());

            // 文件指纹变化（补全 / 重新下载）：旧失败立即失效
            FileOutputStream out = new FileOutputStream(file);
            try {
                out.write(new byte[] {1, 2, 3});
            } finally {
                out.close();
            }
            assertNull("换过文件后旧失败不再成立", group.openFailure());

            PlaybackDriver.drive(new FailingBackend(), group, 1.0f, false, 2000L);
            assertEquals(LocalPlayability.Failure.UNSUPPORTED, group.openFailure());
            group.noteOpenSucceeded();
            assertNull("打开成功后失败不再成立", group.openFailure());

            PlaybackDriver.drive(new FailingBackend(), group, 1.0f, false, 3000L);
            assertEquals(LocalPlayability.Failure.UNSUPPORTED, group.openFailure());
            long oldGeneration = group.generation;
            group.restart();
            assertTrue("重来一次要推进代次", group.generation > oldGeneration);
            assertNull("换代次后旧失败不再成立", group.openFailure());
        } finally {
            file.delete();
        }
    }

    /** 记录尝试次数的假后端：永远以"这一版不支持"失败。 */
    private static final class FailingBackend implements AudioBackend {
        int attempts;

        @Override
        public PcmSource openPcm(File file) throws IOException {
            attempts++;
            throw new AudioException(AudioException.Kind.UNSUPPORTED, "no");
        }

        @Override
        public AudioTrack openTrack(File file, long startMs) throws IOException {
            attempts++;
            throw new AudioException(AudioException.Kind.UNSUPPORTED, "no");
        }
    }

    @Test
    public void driverRetriesFailedFileOnlyAfterCooldown() throws Exception {
        File file = File.createTempFile("explainstone-driver", ".ogg");
        try {
            SourceGroup group = new SourceGroup(pos(), "bad.ogg");
            group.file = file;
            FailingBackend backend = new FailingBackend();

            long t0 = 1000L;
            PlaybackDriver.drive(backend, group, 1.0f, false, t0);
            assertEquals("第一次会尝试打开", 1, backend.attempts);
            // 接下来 5 秒（100 tick）不该再读这个文件
            for (int i = 1; i <= 100; i++) {
                PlaybackDriver.drive(backend, group, 1.0f, false, t0 + i * 50L);
            }
            assertEquals("冷却期内不该每 tick 重开整文件", 1, backend.attempts);

            long firstRetry = t0 + RetryBackoff.delayTicks(1) * 50L;
            PlaybackDriver.drive(backend, group, 1.0f, false, firstRetry - 1);
            assertEquals(1, backend.attempts);
            PlaybackDriver.drive(backend, group, 1.0f, false, firstRetry);
            assertEquals("第一次冷却到点后重试一次", 2, backend.attempts);

            long secondRetry = firstRetry + RetryBackoff.delayTicks(2) * 50L;
            PlaybackDriver.drive(backend, group, 1.0f, false, secondRetry - 1);
            assertEquals("第二次失败后冷却按退避拉长", 2, backend.attempts);
            PlaybackDriver.drive(backend, group, 1.0f, false, secondRetry);
            assertEquals(3, backend.attempts);
        } finally {
            file.delete();
        }
    }
}
