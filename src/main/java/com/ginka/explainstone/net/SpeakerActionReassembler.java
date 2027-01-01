package com.ginka.explainstone.net;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

import com.ginka.explainstone.util.Log;

/**
 * 服务端把 {@link SpeakerActionFragment} 按玩家 / 传输号重组成完整动作包正文（纯逻辑，不碰 Minecraft）。
 *
 * <p><b>规则</b>：
 * <ul>
 *   <li>乱序到达按 index 落位，收齐 {@code chunkCount(totalLength)} 片才返回 {@link Outcome.Kind#COMPLETE}；</li>
 *   <li>缺片不会完成；超过 {@link #TIMEOUT_MS} 仍未收齐的传输在下次 {@link #accept} / {@link #sweepExpired}
 *       时整份丢弃并记一行 WARN（{@code why=timeout}）；</li>
 *   <li>同一传输里出现重复片号（{@code why=duplicate}）、总长对不上（{@code why=mismatch}）、
 *       分片字段自相矛盾（{@code why=geometry} 或 {@code why=malformed}）一律丢弃并记 WARN；</li>
 *   <li>每玩家最多 {@link #MAX_TRANSFERS_PER_PLAYER} 个在途传输、累计预留给 {@link #MAX_PENDING_BYTES_PER_PLAYER}
 *       字节，超出（{@code why=overflow}）或同时跟踪的玩家超过 {@link #MAX_PLAYERS}（{@code why=overflow-players}）
 *       丢弃并记 WARN。</li>
 * </ul>
 *
 * <p><b>线程与时钟</b>：生产路径在服务端主线程调用（{@link SpeakerActionFragmentHandler} 已切回主线程），
 * 方法仍 {@code synchronized} 兜底；超时判定用调用方传入的 {@code nowMs}（毫秒），测试不需要真实等待。
 *
 * <p><b>整包校验不在这里</b>：重组只保证字节完整；解码（{@code PacketSpeakerAction.fromBytes}）
 * 与整包校验 / 23 号拒收 / 操作额度仍在既有 {@code SpeakerActionDispatch.handle} 里，
 * 所以"改动任何状态前先整包校验、不合格回 23"的语义不变。
 */
public final class SpeakerActionReassembler {

    /** 一次分片传输最多允许存活的时间（毫秒）。 */
    public static final long TIMEOUT_MS = 30_000L;

    /** 每玩家同时在途的传输数上限。 */
    public static final int MAX_TRANSFERS_PER_PLAYER = 4;

    /** 每玩家在途传输预留的总字节上限（2 份满编动作包正文）。 */
    public static final int MAX_PENDING_BYTES_PER_PLAYER =
        SpeakerActionFragments.MAX_FRAGMENTED_PAYLOAD_BYTES * 2;

    /** 同时跟踪的玩家上限（兜住"摘漏了"的残留）。 */
    public static final int MAX_PLAYERS = 256;

    private final Map<UUID, PlayerPending> players = new HashMap<UUID, PlayerPending>();

    /** 单次收片的结果。 */
    public static final class Outcome {
        public enum Kind {
            /** 已收下，尚未收齐。 */
            PARTIAL,
            /** 收齐，{@link #payload()} 是完整动作包正文。 */
            COMPLETE,
            /** 丢弃（原因见 {@link #reason()}，WARN 日志已由重组器打出）。 */
            DROPPED
        }

        private static final Outcome PARTIAL = new Outcome(Kind.PARTIAL, null, null);

        private final Kind kind;
        private final byte[] payload;
        private final String reason;

        private Outcome(Kind kind, byte[] payload, String reason) {
            this.kind = kind;
            this.payload = payload;
            this.reason = reason;
        }

        static Outcome partial() {
            return PARTIAL;
        }

        static Outcome complete(byte[] payload) {
            return new Outcome(Kind.COMPLETE, payload, null);
        }

        static Outcome dropped(String reason) {
            return new Outcome(Kind.DROPPED, null, reason);
        }

        public Kind kind() {
            return kind;
        }

        public byte[] payload() {
            return payload;
        }

        public String reason() {
            return reason;
        }
    }

    /**
     * 收下一片。
     *
     * @param playerId   发包玩家的 UUID（会话键）
     * @param playerName 日志显示名（可为空串）
     * @param fragment   分片包（解析失败的也行，会被丢弃）
     * @param nowMs      当前时刻（毫秒；测试传假时钟）
     * @return 本次结果（见 {@link Outcome.Kind}）
     */
    public synchronized Outcome accept(UUID playerId, String playerName,
                                       SpeakerActionFragment fragment, long nowMs) {
        sweepExpiredInternal(nowMs);
        String name = playerName == null ? "" : playerName;
        if (playerId == null) {
            Log.warn("speaker action fragment dropped player=" + name + " why=no-player");
            return Outcome.dropped("no-player");
        }
        if (fragment == null) {
            Log.warn("speaker action fragment dropped player=" + name + " why=empty");
            return Outcome.dropped("empty");
        }
        if (fragment.malformed() != null) {
            Log.warn("speaker action fragment dropped player=" + name
                + " why=malformed detail=" + fragment.malformed());
            return Outcome.dropped("malformed");
        }
        int transferId = fragment.transferId();
        int total = fragment.totalLength();
        int index = fragment.index();
        byte[] data = fragment.data();
        if (!validGeometry(total, index, data)) {
            Log.warn("speaker action fragment dropped player=" + name
                + " why=geometry transfer=" + transferId + " total=" + total + " index=" + index);
            return Outcome.dropped("geometry");
        }
        int count = SpeakerActionFragments.chunkCount(total);
        PlayerPending pending = players.get(playerId);
        if (pending == null) {
            if (players.size() >= MAX_PLAYERS) {
                Log.warn("speaker action fragment dropped player=" + name
                    + " why=overflow-players pending=" + players.size());
                return Outcome.dropped("overflow");
            }
            pending = new PlayerPending(name);
            players.put(playerId, pending);
        } else {
            pending.name = name;
        }
        Transfer transfer = pending.transfers.get(Integer.valueOf(transferId));
        if (transfer == null) {
            if (pending.transfers.size() >= MAX_TRANSFERS_PER_PLAYER
                || pending.reservedBytes + (long) total > MAX_PENDING_BYTES_PER_PLAYER) {
                Log.warn("speaker action fragment dropped player=" + name
                    + " why=overflow transfer=" + transferId + " transfers=" + pending.transfers.size()
                    + " reserved=" + pending.reservedBytes + " total=" + total);
                return Outcome.dropped("overflow");
            }
            transfer = new Transfer(transferId, total, count, nowMs);
            pending.transfers.put(Integer.valueOf(transferId), transfer);
            pending.reservedBytes += total;
        } else {
            if (transfer.totalLength != total) {
                removeTransfer(playerId, pending, Integer.valueOf(transferId));
                Log.warn("speaker action fragment dropped player=" + name
                    + " why=mismatch transfer=" + transferId + " total=" + total
                    + " expected=" + transfer.totalLength);
                return Outcome.dropped("mismatch");
            }
            if (transfer.chunks[index] != null) {
                removeTransfer(playerId, pending, Integer.valueOf(transferId));
                Log.warn("speaker action fragment dropped player=" + name
                    + " why=duplicate transfer=" + transferId + " index=" + index);
                return Outcome.dropped("duplicate");
            }
        }
        transfer.chunks[index] = data;
        transfer.received++;
        if (transfer.received < transfer.chunkCount) {
            return Outcome.partial();
        }
        byte[] payload = new byte[transfer.totalLength];
        for (int i = 0; i < transfer.chunkCount; i++) {
            byte[] chunk = transfer.chunks[i];
            int start = (int) ChunkPlan.chunkStart(i, SpeakerActionFragments.CHUNK_BYTES);
            System.arraycopy(chunk, 0, payload, start, chunk.length);
        }
        removeTransfer(playerId, pending, Integer.valueOf(transferId));
        Log.debug("speaker action fragments complete player=" + name
            + " transfer=" + transferId + " bytes=" + payload.length);
        return Outcome.complete(payload);
    }

    /**
     * 清掉所有超过 {@link #TIMEOUT_MS} 未收齐的在途传输（每个记一行 WARN）。
     *
     * @return 本次丢弃的传输数
     */
    public synchronized int sweepExpired(long nowMs) {
        return sweepExpiredInternal(nowMs);
    }

    private int sweepExpiredInternal(long nowMs) {
        int expired = 0;
        Iterator<Map.Entry<UUID, PlayerPending>> playerIt = players.entrySet().iterator();
        while (playerIt.hasNext()) {
            Map.Entry<UUID, PlayerPending> entry = playerIt.next();
            PlayerPending pending = entry.getValue();
            Iterator<Map.Entry<Integer, Transfer>> it = pending.transfers.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Integer, Transfer> transferEntry = it.next();
                Transfer transfer = transferEntry.getValue();
                if (nowMs - transfer.createdAtMs > TIMEOUT_MS) {
                    Log.warn("speaker action fragment dropped player=" + pending.name
                        + " why=timeout playerId=" + entry.getKey()
                        + " transfer=" + transfer.transferId
                        + " got=" + transfer.received + "/" + transfer.chunkCount
                        + " bytes=" + transfer.totalLength);
                    pending.reservedBytes -= transfer.totalLength;
                    it.remove();
                    expired++;
                }
            }
            if (pending.transfers.isEmpty()) {
                playerIt.remove();
            }
        }
        return expired;
    }

    /** 下线 / 换存档：丢掉这个玩家所有未收齐的分片（不记日志）。 */
    public synchronized void forget(UUID playerId) {
        if (playerId != null) {
            players.remove(playerId);
        }
    }

    /** 单元测试 / 停服重置用：清空全部在途传输。 */
    public synchronized void reset() {
        players.clear();
    }

    private void removeTransfer(UUID playerId, PlayerPending pending, Integer transferId) {
        Transfer removed = pending.transfers.remove(transferId);
        if (removed != null) {
            pending.reservedBytes -= removed.totalLength;
        }
        if (pending.transfers.isEmpty()) {
            players.remove(playerId);
        }
    }

    private static boolean validGeometry(int totalLength, int index, byte[] data) {
        if (totalLength <= 0 || totalLength > SpeakerActionFragments.MAX_FRAGMENTED_PAYLOAD_BYTES) {
            return false;
        }
        int count = SpeakerActionFragments.chunkCount(totalLength);
        if (index < 0 || index >= count) {
            return false;
        }
        if (data == null) {
            return false;
        }
        int expected = ChunkPlan.chunkLength(index, totalLength, SpeakerActionFragments.CHUNK_BYTES);
        return data.length == expected;
    }

    private static final class PlayerPending {
        final Map<Integer, Transfer> transfers = new HashMap<Integer, Transfer>();
        int reservedBytes;
        String name;

        PlayerPending(String name) {
            this.name = name == null ? "" : name;
        }
    }

    private static final class Transfer {
        final int transferId;
        final int totalLength;
        final int chunkCount;
        final long createdAtMs;
        final byte[][] chunks;
        int received;

        Transfer(int transferId, int totalLength, int chunkCount, long createdAtMs) {
            this.transferId = transferId;
            this.totalLength = totalLength;
            this.chunkCount = chunkCount;
            this.createdAtMs = createdAtMs;
            this.chunks = new byte[chunkCount][];
        }
    }
}
