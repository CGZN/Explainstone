package com.ginka.explainstone.logic;

/**
 * 本机可播性的纯逻辑模型：把"这台机器能不能播当前这首"与"此刻为什么没出声"
 * 分成两层，两个维度互不覆盖。
 *
 * <p><b>为什么要有它</b>：服务端权威只说"哪块方块在播哪一首"（{@code ClientSpeakerCache.Snapshot}）。
 * "这台机器有没有这份文件、打不开时是哪种原因、当前是被 Esc 挂起还是音量归零"只有客户端知道，
 * 不该与服务端在播状态挤在同一个枚举里（旧 {@code SpeakerPlayback.Audible} 把两侧状态混在一起，
 * 失败原因还只能塞自由文本）。
 *
 * <p>本类不 import {@code net.minecraft}，输入是调用方采集好的 {@link Facts}，输出是带归属
 * {@code (track, generation)} 的不可变 {@link State}，可以直接表驱动单测。
 */
public final class LocalPlayability {

    /**
     * 可播性：本设备对当前曲目的"文件与打开能力"结论。
     */
    public enum Playability {
        /** 还不知道当前曲目（快照未到 / 名单未拼出）。 */
        NO_TRACK,
        /** 文件在位，且没有失效的打开失败记录。 */
        PLAYABLE,
        /** 文件在位，后台打开任务正在进行。 */
        OPENING,
        /** 本设备没有文件，且当前没有在下载。 */
        FILE_MISSING,
        /** 本设备没有文件，下载正在进行（带百分比）。 */
        DOWNLOADING,
        /** 本设备没有文件，服务端也没有这首（下载已判缺席）。 */
        ABSENT,
        /** 文件在位，但最近一次打开失败（原因见 {@link #failure}）。 */
        UNPLAYABLE
    }

    /**
     * 不可播的原因（受限枚举）；只有 {@link Playability#UNPLAYABLE} 时非空。
     */
    public enum Failure {
        /** 认得出编码但这一版解不了（例如多声道 Opus）。 */
        UNSUPPORTED,
        /** 容器/流内容不成立，缓存文件值得怀疑。 */
        CORRUPT,
        /** 声卡 / OpenAL 一侧起不来。 */
        DEVICE_UNAVAILABLE,
        /** 读盘失败。 */
        IO,
        /** 后台打开执行的看门狗超时。 */
        OPEN_TIMEOUT,
        /** 后台打开排队等待超时。 */
        QUEUE_TIMEOUT,
        /** 后台打开队列已满（或执行器拒绝受理）。 */
        QUEUE_FULL,
        /** 后台准备完成却没有返回可用结果。 */
        EMPTY_PREPARE,
        /** 其他内部失败（运行时异常等）。 */
        INTERNAL
    }

    /**
     * 静音原因：在可播性之外，此刻本设备为什么没有出声。
     */
    public enum Silence {
        /** 本层没有静音原因：正在出声，或静音已由可播性层解释。 */
        NONE,
        /** 玩家开着暂停菜单（Esc），本设备挂起。 */
        SUSPENDED_ESC,
        /** 即将起播 / 声源还没就绪（正常准备期）。 */
        STARTING,
        /** 这一块的音量为 0。 */
        VOLUME_ZERO,
        /** 玩家不在这一块的可听范围内。 */
        OUT_OF_RANGE,
        /** 本文件已放完，等服务端换歌。 */
        FINISHED_WAITING_SERVER
    }

    /**
     * 两层合成结果 + 归属。不可变。
     */
    public static final class State {
        public final Playability playability;
        /** 仅 {@link Playability#UNPLAYABLE} 时非空。 */
        public final Failure failure;
        public final Silence silence;
        /** 归属：当前曲目名（可能为空）。 */
        public final String track;
        /** 归属：本机这一路流的代次（换曲 / 重建 / 重来会变）。 */
        public final long generation;
        /** 仅 {@link Playability#DOWNLOADING} 时有效，其余为 -1。 */
        public final int downloadPercent;

        State(Playability playability, Failure failure, Silence silence,
              String track, long generation, int downloadPercent) {
            this.playability = playability;
            this.failure = failure;
            this.silence = silence;
            this.track = track;
            this.generation = generation;
            this.downloadPercent = downloadPercent;
        }
    }

    /**
     * 调用方采集好的事实。默认值按"什么都不知道"设：没有曲目、没有文件、音量正常、不在范围外。
     */
    public static final class Facts {
        public String track;
        public long generation;
        public boolean filePresent;
        public boolean absentOnServer;
        /** 下载进度百分比；没在下载为 -1。 */
        public int downloadPercent = -1;
        /** 只传仍有效的失败（已按文件指纹过滤过）；没有为 null。 */
        public Failure failure;
        public boolean opening;
        public boolean suspendedEsc;
        public boolean outOfRange;
        public int volume = 1;
        /** 当前在播组是否就是当前曲目。 */
        public boolean groupMatches;
        public boolean hasAudio;
        public boolean awaitingStart;
        public boolean finished;
    }

    private LocalPlayability() {
    }

    /**
     * 判定两层结果。
     *
     * <p>可播性优先级：无曲目 → 文件不在（服务端也没有 &gt; 下载中 &gt; 本地没有）→ 失效失败 →
     * 后台打开中 → 可播放。
     *
     * <p>静音原因优先级：Esc 挂起 → 播完等服务端换歌 → 已建声源（准备期为正在起播，否则无）→
     * 音量 ≤ 0 → 超出范围 → 可播 / 打开中为正在起播 → 否则无（由可播性层解释）。
     */
    public static State resolve(Facts facts) {
        if (facts == null) {
            throw new IllegalArgumentException("facts 不能为空");
        }
        Playability playability;
        Failure failure = null;
        int percent = -1;
        if (facts.track == null || facts.track.isEmpty()) {
            playability = Playability.NO_TRACK;
        } else if (!facts.filePresent) {
            if (facts.absentOnServer) {
                playability = Playability.ABSENT;
            } else if (facts.downloadPercent >= 0) {
                playability = Playability.DOWNLOADING;
                percent = facts.downloadPercent;
            } else {
                playability = Playability.FILE_MISSING;
            }
        } else if (facts.failure != null) {
            playability = Playability.UNPLAYABLE;
            failure = facts.failure;
        } else if (facts.opening) {
            playability = Playability.OPENING;
        } else {
            playability = Playability.PLAYABLE;
        }

        Silence silence;
        if (facts.suspendedEsc) {
            silence = Silence.SUSPENDED_ESC;
        } else if (facts.track == null || facts.track.isEmpty()) {
            silence = Silence.NONE;
        } else if (facts.groupMatches && facts.finished) {
            silence = Silence.FINISHED_WAITING_SERVER;
        } else if (facts.groupMatches && facts.hasAudio) {
            silence = facts.awaitingStart ? Silence.STARTING : Silence.NONE;
        } else if (facts.volume <= 0) {
            silence = Silence.VOLUME_ZERO;
        } else if (facts.outOfRange) {
            silence = Silence.OUT_OF_RANGE;
        } else if (playability == Playability.PLAYABLE || playability == Playability.OPENING) {
            silence = Silence.STARTING;
        } else {
            silence = Silence.NONE;
        }
        return new State(playability, failure, silence, facts.track, facts.generation, percent);
    }
}
