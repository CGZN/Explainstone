package com.ginka.explainstone.client;

import com.ginka.explainstone.client.gui.GuiText;
import com.ginka.explainstone.logic.LocalPlayability;

/**
 * 本机轴的文案映射：只把 {@link LocalPlayability} 的枚举翻成 lang 键，不持有状态。
 *
 * <p>键前缀统一 {@code msg.explainstone.local.}；{@code key} 方法纯映射（单测可直接核对
 * 每个枚举值都有对应 lang 键），{@code format} 方法才走 {@link GuiText}。
 */
public final class LocalStatusText {

    private static final String PREFIX = "msg.explainstone.local.";
    /** 合成摘要的分隔符：中英文通用，避免再为一句分隔符加一条文案键。 */
    private static final String SEPARATOR = " · ";

    private LocalStatusText() {
    }

    /** 可播性 → 兜底 lang 键（不依赖运行环境）。 */
    public static String playabilityKey(LocalPlayability.Playability playability) {
        if (playability == null) {
            return PREFIX + "no_track";
        }
        switch (playability) {
            case PLAYABLE:
                return PREFIX + "playable";
            case OPENING:
                return PREFIX + "opening";
            case FILE_MISSING:
                return PREFIX + "file_missing";
            case DOWNLOADING:
                return PREFIX + "downloading";
            case ABSENT:
                return PREFIX + "absent";
            case UNPLAYABLE:
                return PREFIX + "unplayable";
            case NO_TRACK:
            default:
                return PREFIX + "no_track";
        }
    }

    /** 失败原因 → 兜底 lang 键。 */
    public static String failureKey(LocalPlayability.Failure failure) {
        if (failure == null) {
            return PREFIX + "failure.internal";
        }
        switch (failure) {
            case UNSUPPORTED:
                return PREFIX + "failure.unsupported";
            case CORRUPT:
                return PREFIX + "failure.corrupt";
            case DEVICE_UNAVAILABLE:
                return PREFIX + "failure.device_unavailable";
            case IO:
                return PREFIX + "failure.io";
            case OPEN_TIMEOUT:
                return PREFIX + "failure.open_timeout";
            case QUEUE_TIMEOUT:
                return PREFIX + "failure.queue_timeout";
            case QUEUE_FULL:
                return PREFIX + "failure.queue_full";
            case EMPTY_PREPARE:
                return PREFIX + "failure.empty_prepare";
            case INTERNAL:
            default:
                return PREFIX + "failure.internal";
        }
    }

    /** 静音原因 → 兜底 lang 键。 */
    public static String silenceKey(LocalPlayability.Silence silence) {
        if (silence == null) {
            return PREFIX + "silence.none";
        }
        switch (silence) {
            case SUSPENDED_ESC:
                return PREFIX + "silence.suspended";
            case STARTING:
                return PREFIX + "silence.starting";
            case VOLUME_ZERO:
                return PREFIX + "silence.volume_zero";
            case OUT_OF_RANGE:
                return PREFIX + "silence.out_of_range";
            case FINISHED_WAITING_SERVER:
                return PREFIX + "silence.finished";
            case NONE:
            default:
                return PREFIX + "silence.none";
        }
    }

    /** 失败原因的本地化文案。 */
    public static String failure(LocalPlayability.Failure failure) {
        return GuiText.format(failureKey(failure));
    }

    /** 可播性的本地化文案。 */
    public static String playability(LocalPlayability.State state) {
        if (state == null) {
            return GuiText.format(playabilityKey(null));
        }
        String key = playabilityKey(state.playability);
        if (state.playability == LocalPlayability.Playability.UNPLAYABLE) {
            return GuiText.format(key, failure(state.failure));
        }
        if (state.playability == LocalPlayability.Playability.DOWNLOADING) {
            return GuiText.format(key, String.valueOf(state.downloadPercent));
        }
        return GuiText.format(key);
    }

    /** 静音原因的本地化文案。 */
    public static String silence(LocalPlayability.State state) {
        return GuiText.format(silenceKey(state == null ? null : state.silence));
    }

    /**
     * 合成摘要：静音原因不是 {@code NONE} 时拼成 {@code 可播性 · 静音原因}，
     * 否则只列可播性（静音原因 {@code NONE} 本身没有新信息）。
     */
    public static String summary(LocalPlayability.State state) {
        String play = playability(state);
        if (state == null || state.silence == null
                || state.silence == LocalPlayability.Silence.NONE) {
            return play;
        }
        return play + SEPARATOR + silence(state);
    }
}
