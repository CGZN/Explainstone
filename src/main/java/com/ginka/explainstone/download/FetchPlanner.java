package com.ginka.explainstone.download;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.speaker.PlayMode;

/**
 * 纯逻辑取回需求规划器：把播放列表快照、当前播放上报、目录映射、可播集合与手动队列
 * 合成一条按优先级排好序的等待需求序列。
 *
 * <p>优先级固定为：手动 {@link Kind#MANUAL} 先按请求顺序；其次正在播放
 * {@link Kind#CURRENT}；其次顺序播放列表里从当前曲目往后数第 1、2、… 首
 * {@link Kind#UPCOMING}；单曲循环中当前之后、当前不会自动播到的列表曲目作为更低的
 * {@link Kind#LOW_PREFETCH}，排在所有顺序播放的即将播放曲目之后。同一曲目（同一
 * {@link TrackId}）在多个播放方块或曲目别名间只保留最优的一条。
 *
 * <p>这个类不碰 Minecraft、文件、网络或线程，所有输入都是不可变拷贝，输出可直接单测。
 */
public final class FetchPlanner {

    public enum Kind {
        /** 玩家手动要求取回。 */
        MANUAL,
        /** 正在播放的曲目（或没有快照时的当前曲目上报）。 */
        CURRENT,
        /** 顺序播放中即将播放到的曲目。 */
        UPCOMING,
        /** 单曲循环中当前之后、优先级低于所有顺序播放即将曲目的列表预取。 */
        LOW_PREFETCH
    }

    public enum State {
        PLAYING,
        PAUSED,
        STOPPED
    }

    /** 一个播放方块当前可见的播放列表视图（由客户端快照转换而来）。 */
    public static final class Playlist {

        private final List<String> tracks;
        private final int current;
        private final PlayMode mode;
        private final State state;
        private final long elapsedMs;
        private final long durationMs;

        public Playlist(List<String> tracks, int current, PlayMode mode, State state,
                        long elapsedMs, long durationMs) {
            this.tracks = tracks == null ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<String>(tracks));
            this.current = current;
            this.mode = mode == null ? PlayMode.SEQUENCE : mode;
            this.state = state == null ? State.STOPPED : state;
            this.elapsedMs = elapsedMs;
            this.durationMs = durationMs;
        }

        public List<String> tracks() {
            return tracks;
        }

        public int current() {
            return current;
        }

        public PlayMode mode() {
            return mode;
        }

        public State state() {
            return state;
        }

        public long elapsedMs() {
            return elapsedMs;
        }

        public long durationMs() {
            return durationMs;
        }
    }

    /** 一条等待取回的需求；同一 id 在一个结果列表里最多出现一次。 */
    public static final class Demand {

        private final TrackId id;
        private final String name;
        private final Kind kind;
        private final int distance;
        private final boolean playing;
        private final long waitMs;

        private Demand(TrackId id, String name, Kind kind, int distance, boolean playing, long waitMs) {
            if (id == null) {
                throw new IllegalArgumentException("id 不能为空");
            }
            this.id = id;
            this.name = name == null || name.isEmpty() ? id.hex() : name;
            this.kind = kind;
            this.distance = distance;
            this.playing = playing;
            this.waitMs = waitMs;
        }

        /** 构造一条手动需求；手动需求不依赖目录映射，只要 id 可用。 */
        public static Demand manual(TrackId id, String name) {
            return new Demand(id, name, Kind.MANUAL, 0, true, 0L);
        }

        public TrackId id() {
            return id;
        }

        public String name() {
            return name;
        }

        public Kind kind() {
            return kind;
        }

        /** 从当前曲目往后数的距离；当前曲目为 0。 */
        public int distance() {
            return distance;
        }

        /** 是否来自正在播放（而不是已暂停）的方块。 */
        public boolean playing() {
            return playing;
        }

        /** 已知的当前曲目剩余毫秒；未知为 {@link Long#MAX_VALUE}，只用于同距离排序。 */
        public long waitMs() {
            return waitMs;
        }

        @Override
        public String toString() {
            return "Demand{" + kind + ", name=" + name + ", id=" + id.shortHex()
                + ", distance=" + distance + ", waitMs=" + waitMs + "}";
        }
    }

    /** 一次规划的全部外部输入；构造时做防御性拷贝。 */
    public static final class Input {

        private final List<Playlist> playlists;
        private final List<String> currentTracks;
        private final Map<String, TrackId> catalog;
        private final Set<TrackId> available;

        public Input(List<Playlist> playlists, java.util.Collection<String> currentTracks,
                     Map<String, TrackId> catalog, Set<TrackId> available) {
            this.playlists = playlists == null ? Collections.<Playlist>emptyList()
                : Collections.unmodifiableList(new ArrayList<Playlist>(playlists));
            this.currentTracks = currentTracks == null ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<String>(currentTracks));
            this.catalog = catalog == null ? Collections.<String, TrackId>emptyMap()
                : Collections.unmodifiableMap(new HashMap<String, TrackId>(catalog));
            Set<TrackId> copy = new HashSet<TrackId>();
            if (available != null) {
                copy.addAll(available);
            }
            this.available = Collections.unmodifiableSet(copy);
        }

        public List<Playlist> playlists() {
            return playlists;
        }

        public List<String> currentTracks() {
            return currentTracks;
        }

        public Map<String, TrackId> catalog() {
            return catalog;
        }

        public Set<TrackId> available() {
            return available;
        }
    }

    private static final Comparator<Demand> ORDER = new Comparator<Demand>() {
        @Override
        public int compare(Demand a, Demand b) {
            int byKind = kindRank(a.kind) - kindRank(b.kind);
            if (byKind != 0) {
                return byKind;
            }
            int byDistance = a.distance < b.distance ? -1 : (a.distance > b.distance ? 1 : 0);
            if (byDistance != 0) {
                return byDistance;
            }
            if (a.playing != b.playing) {
                return a.playing ? -1 : 1;
            }
            if (a.waitMs != b.waitMs) {
                return a.waitMs < b.waitMs ? -1 : 1;
            }
            int byName = a.name.compareTo(b.name);
            if (byName != 0) {
                return byName;
            }
            return a.id.hex().compareTo(b.id.hex());
        }
    };

    private FetchPlanner() {
    }

    /**
     * 产出等待取回的有序需求。
     *
     * @param input       播放列表快照、当前播放上报、目录映射与可播集合
     * @param manualQueue 手动需求（按请求顺序；同 id 重复项会被合并，可播项会被跳过）
     * @return 手动在前、其余按优先级排序的不可变列表
     */
    public static List<Demand> plan(Input input, List<Demand> manualQueue) {
        if (input == null) {
            throw new IllegalArgumentException("input 不能为空");
        }
        Set<TrackId> available = input.available();
        LinkedHashMap<TrackId, Demand> manual = new LinkedHashMap<TrackId, Demand>();
        if (manualQueue != null) {
            for (Demand demand : manualQueue) {
                if (demand == null || demand.id() == null || available.contains(demand.id())) {
                    continue;
                }
                if (!manual.containsKey(demand.id())) {
                    manual.put(demand.id(), Demand.manual(demand.id(), demand.name()));
                }
            }
        }

        Map<TrackId, Demand> best = new HashMap<TrackId, Demand>();
        for (String name : input.currentTracks()) {
            if (name == null || name.isEmpty()) {
                continue;
            }
            TrackId id = input.catalog().get(name);
            if (id == null || available.contains(id) || manual.containsKey(id)) {
                continue;
            }
            keepBest(best, new Demand(id, name, Kind.CURRENT, 0, true, 0L));
        }

        for (Playlist playlist : input.playlists()) {
            if (playlist == null || playlist.state() == State.STOPPED || playlist.tracks().isEmpty()) {
                continue;
            }
            int size = playlist.tracks().size();
            int current = Math.max(0, Math.min(playlist.current(), size - 1));
            boolean playing = playlist.state() == State.PLAYING;
            long waitMs = remainingMs(playlist);
            for (int i = current; i < size; i++) {
                String name = playlist.tracks().get(i);
                if (name == null || name.isEmpty()) {
                    continue;
                }
                TrackId id = input.catalog().get(name);
                if (id == null || available.contains(id) || manual.containsKey(id)) {
                    continue;
                }
                int distance = i - current;
                Kind kind;
                if (distance == 0) {
                    kind = Kind.CURRENT;
                } else if (playlist.mode() == PlayMode.REPEAT_ONE) {
                    kind = Kind.LOW_PREFETCH;
                } else {
                    kind = Kind.UPCOMING;
                }
                keepBest(best, new Demand(id, name, kind, distance, playing, waitMs));
            }
        }

        List<Demand> automatic = new ArrayList<Demand>(best.values());
        Collections.sort(automatic, ORDER);
        List<Demand> result = new ArrayList<Demand>(manual.size() + automatic.size());
        result.addAll(manual.values());
        result.addAll(automatic);
        return Collections.unmodifiableList(result);
    }

    private static void keepBest(Map<TrackId, Demand> best, Demand candidate) {
        Demand previous = best.get(candidate.id());
        if (previous == null || ORDER.compare(candidate, previous) < 0) {
            best.put(candidate.id(), candidate);
        }
    }

    private static long remainingMs(Playlist playlist) {
        if (playlist.durationMs() <= 0L || playlist.elapsedMs() < 0L) {
            return Long.MAX_VALUE;
        }
        if (playlist.elapsedMs() >= playlist.durationMs()) {
            return 0L;
        }
        return playlist.durationMs() - playlist.elapsedMs();
    }

    private static int kindRank(Kind kind) {
        switch (kind) {
            case CURRENT:
                return 0;
            case UPCOMING:
                return 1;
            case LOW_PREFETCH:
                return 2;
            default:
                return -1;
        }
    }
}
