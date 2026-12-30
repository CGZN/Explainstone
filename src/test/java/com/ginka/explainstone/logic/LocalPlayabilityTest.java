package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * {@link LocalPlayability} 的表驱动覆盖：
 * <ul>
 *   <li>可播性各值与判定优先级（无曲目 / 缺席 / 下载中 / 本地缺失 / 打不开 / 打开中 / 可播放）；</li>
 *   <li>失败原因全部枚举值都能原样落进结果；</li>
 *   <li>静音原因优先级（Esc &gt; 播完 &gt; 已建声源 &gt; 音量 0 &gt; 超范围 &gt; 起播）；</li>
 *   <li>两层独立（可播性失败时仍可单独给出静音原因）与归属 {@code (track, generation)}。</li>
 * </ul>
 */
public class LocalPlayabilityTest {

    private static LocalPlayability.Facts facts(String track) {
        LocalPlayability.Facts f = new LocalPlayability.Facts();
        f.track = track;
        f.filePresent = true;
        f.generation = 7L;
        return f;
    }

    @Test
    public void playabilityLayerCoversEveryAvailability() {
        LocalPlayability.State noTrack = LocalPlayability.resolve(facts(null));
        assertEquals(LocalPlayability.Playability.NO_TRACK, noTrack.playability);
        assertNull(noTrack.failure);
        assertEquals(LocalPlayability.Silence.NONE, noTrack.silence);

        LocalPlayability.Facts missing = facts("a.ogg");
        missing.filePresent = false;
        assertEquals(LocalPlayability.Playability.FILE_MISSING,
            LocalPlayability.resolve(missing).playability);

        LocalPlayability.Facts downloading = facts("a.ogg");
        downloading.filePresent = false;
        downloading.downloadPercent = 42;
        LocalPlayability.State dl = LocalPlayability.resolve(downloading);
        assertEquals(LocalPlayability.Playability.DOWNLOADING, dl.playability);
        assertEquals(42, dl.downloadPercent);

        LocalPlayability.Facts absent = facts("a.ogg");
        absent.filePresent = false;
        absent.downloadPercent = 42;
        absent.absentOnServer = true;
        LocalPlayability.State abs = LocalPlayability.resolve(absent);
        assertEquals("服务端也没有优先于下载中", LocalPlayability.Playability.ABSENT, abs.playability);
        assertEquals(-1, abs.downloadPercent);

        LocalPlayability.Facts unplayable = facts("a.ogg");
        unplayable.failure = LocalPlayability.Failure.CORRUPT;
        LocalPlayability.State bad = LocalPlayability.resolve(unplayable);
        assertEquals(LocalPlayability.Playability.UNPLAYABLE, bad.playability);
        assertEquals(LocalPlayability.Failure.CORRUPT, bad.failure);

        LocalPlayability.Facts opening = facts("a.ogg");
        opening.opening = true;
        assertEquals(LocalPlayability.Playability.OPENING,
            LocalPlayability.resolve(opening).playability);

        assertEquals(LocalPlayability.Playability.PLAYABLE,
            LocalPlayability.resolve(facts("a.ogg")).playability);
    }

    @Test
    public void everyFailureValueFlowsThroughUnplayable() {
        for (LocalPlayability.Failure failure : LocalPlayability.Failure.values()) {
            LocalPlayability.Facts f = facts("a.ogg");
            f.failure = failure;
            LocalPlayability.State state = LocalPlayability.resolve(f);
            assertEquals("失败枚举要原样保留：" + failure,
                LocalPlayability.Playability.UNPLAYABLE, state.playability);
            assertEquals(failure, state.failure);
        }
    }

    @Test
    public void failureIsIgnoredWhenFileIsNotPresent() {
        LocalPlayability.Facts f = facts("a.ogg");
        f.filePresent = false;
        f.failure = LocalPlayability.Failure.IO;
        LocalPlayability.State state = LocalPlayability.resolve(f);
        assertEquals("文件不在就是本地缺失，不报旧失败",
            LocalPlayability.Playability.FILE_MISSING, state.playability);
        assertNull(state.failure);
    }

    @Test
    public void silenceLayerPrecedence() {
        LocalPlayability.Facts esc = facts("a.ogg");
        esc.failure = LocalPlayability.Failure.CORRUPT;
        esc.suspendedEsc = true;
        esc.finished = true;
        esc.volume = 0;
        LocalPlayability.State s = LocalPlayability.resolve(esc);
        assertEquals("Esc 挂起最先", LocalPlayability.Silence.SUSPENDED_ESC, s.silence);
        assertEquals("可播性层不受静音原因影响",
            LocalPlayability.Playability.UNPLAYABLE, s.playability);

        LocalPlayability.Facts finished = facts("a.ogg");
        finished.groupMatches = true;
        finished.hasAudio = true;
        finished.finished = true;
        assertEquals(LocalPlayability.Silence.FINISHED_WAITING_SERVER,
            LocalPlayability.resolve(finished).silence);

        LocalPlayability.Facts startingAudio = facts("a.ogg");
        startingAudio.groupMatches = true;
        startingAudio.hasAudio = true;
        startingAudio.awaitingStart = true;
        assertEquals(LocalPlayability.Silence.STARTING,
            LocalPlayability.resolve(startingAudio).silence);

        LocalPlayability.Facts audible = facts("a.ogg");
        audible.groupMatches = true;
        audible.hasAudio = true;
        assertEquals(LocalPlayability.Silence.NONE, LocalPlayability.resolve(audible).silence);

        LocalPlayability.Facts quiet = facts("a.ogg");
        quiet.volume = 0;
        quiet.outOfRange = true;
        assertEquals(LocalPlayability.Silence.VOLUME_ZERO,
            LocalPlayability.resolve(quiet).silence);

        LocalPlayability.Facts far = facts("a.ogg");
        far.outOfRange = true;
        assertEquals(LocalPlayability.Silence.OUT_OF_RANGE,
            LocalPlayability.resolve(far).silence);

        LocalPlayability.Facts ready = facts("a.ogg");
        assertEquals(LocalPlayability.Silence.STARTING,
            LocalPlayability.resolve(ready).silence);

        LocalPlayability.Facts opening = facts("a.ogg");
        opening.opening = true;
        assertEquals(LocalPlayability.Silence.STARTING,
            LocalPlayability.resolve(opening).silence);

        LocalPlayability.Facts noTrack = facts(null);
        assertEquals(LocalPlayability.Silence.NONE,
            LocalPlayability.resolve(noTrack).silence);
    }

    @Test
    public void layersAreIndependentAndCarryOwnership() {
        LocalPlayability.Facts unplayableFar = facts("song.ogg");
        unplayableFar.generation = 99L;
        unplayableFar.failure = LocalPlayability.Failure.OPEN_TIMEOUT;
        unplayableFar.outOfRange = true;
        LocalPlayability.State state = LocalPlayability.resolve(unplayableFar);
        assertEquals(LocalPlayability.Playability.UNPLAYABLE, state.playability);
        assertEquals(LocalPlayability.Failure.OPEN_TIMEOUT, state.failure);
        assertEquals("可播性失败不掩盖独立的静音原因",
            LocalPlayability.Silence.OUT_OF_RANGE, state.silence);
        assertEquals("归属曲目", "song.ogg", state.track);
        assertEquals("归属代次", 99L, state.generation);
    }

    @Test
    public void unplayableWithoutOtherSilenceHasNoSilenceReason() {
        LocalPlayability.Facts f = facts("a.ogg");
        f.failure = LocalPlayability.Failure.UNSUPPORTED;
        LocalPlayability.State state = LocalPlayability.resolve(f);
        assertEquals(LocalPlayability.Playability.UNPLAYABLE, state.playability);
        assertEquals("静音由可播性层解释", LocalPlayability.Silence.NONE, state.silence);
    }
}
