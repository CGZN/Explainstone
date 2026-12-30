package com.ginka.explainstone.server;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketUploadReply;
import com.ginka.explainstone.util.Log;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.FMLCommonHandler;

/**
 * 上传回执：回执码与字段映射、发送口子、按 UUID 找收件人、无会话提示节流。
 *
 * <p>状态只有注入的 {@link UploadStore.PlayerFinder} / {@link UploadStore.ReplySink} 与
 * "没有会话"提示表；会话、队列与在飞计数仍归 {@link UploadStore}。所有方法在主线程调用，
 * 不取 {@link UploadStore} 类锁、不做 IO。
 */
final class UploadReceipts {

    /** "没有会话"的包只回一次就够：不然断线重连时每条残片都会换来一句提示。 */
    private static final Map<UUID, Long> NO_SESSION_WARNED = new HashMap<UUID, Long>();

    private static final UploadStore.PlayerFinder DEFAULT_PLAYER_FINDER =
        new UploadStore.PlayerFinder() {
            @Override
            public EntityPlayerMP find(UUID uuid) {
                return findPlayer(uuid);
            }
        };

    private static volatile UploadStore.PlayerFinder playerFinder = DEFAULT_PLAYER_FINDER;

    private static final UploadStore.ReplySink DEFAULT_REPLY_SINK = new UploadStore.ReplySink() {
        @Override
        public void send(EntityPlayerMP player, PacketUploadReply reply, int token) {
            if (player != null) {
                ModNetwork.sendTo(player, reply.token(token));
            }
        }
    };

    private static volatile UploadStore.ReplySink replySink = DEFAULT_REPLY_SINK;

    private UploadReceipts() {
    }

    static void setPlayerFinderForTest(UploadStore.PlayerFinder finder) {
        playerFinder = finder == null ? DEFAULT_PLAYER_FINDER : finder;
    }

    static void setReplySinkForTest(UploadStore.ReplySink sink) {
        replySink = sink == null ? DEFAULT_REPLY_SINK : sink;
    }

    /** 按注入的 PlayerFinder 找收件人（生产默认走 findPlayer 的 FML 查找）。 */
    static EntityPlayerMP find(UUID uuid) {
        return playerFinder.find(uuid);
    }

    /** 主线程按 UUID 找在线玩家（回执收件人）。 */
    static EntityPlayerMP findPlayer(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        return server == null ? null : server.getPlayerList().getPlayerByUUID(uuid);
    }

    /**
     * 回一句，并把这个回执绑到某一次上传上。
     *
     * <p>token 显式传，不从会话里查：abort 与超时路径都是先把 Job 从表里摘掉再回话的。
     */
    static void send(EntityPlayerMP player, PacketUploadReply reply, int token) {
        replySink.send(player, reply, token);
    }

    /** 超时 / 被顶掉时按 UUID 找玩家回一句；找不到人时落回日志。 */
    static void replyRaw(UUID uuid, byte code, int token) {
        EntityPlayerMP player = playerFinder.find(uuid);
        if (player != null) {
            send(player, new PacketUploadReply(code), token);
            return;
        }
        Log.debug("upload session expired code=" + code + " token=" + token
            + " uuid=" + uuid + " (player offline)");
    }

    /** 没有会话时只回一次（同一玩家 5 秒内不重复），避免残片把聊天栏刷满。 */
    static void warnNoSession(UUID uuid, EntityPlayerMP player, String rawId, long tick) {
        Long last = NO_SESSION_WARNED.get(uuid);
        if (last != null && tick - last.longValue() < 100L) {
            return;
        }
        NO_SESSION_WARNED.put(uuid, Long.valueOf(tick));
        // 这里没有会话可查，也就没有关联标识：回 0，客户端按旧行为处理（就是它当前那一首）。
        send(player, new PacketUploadReply(PacketUploadReply.NO_SESSION, rawId), 0);
    }

    /** 玩家下线 / 重置时清掉提示节流表。 */
    static void forgetWarned(UUID uuid) {
        NO_SESSION_WARNED.remove(uuid);
    }

    static void clearWarned() {
        NO_SESSION_WARNED.clear();
    }

    /** 提示表超过阈值时按"上次提示早于 5 分钟"淘汰一遍。 */
    static void pruneWarned(long tick) {
        if (NO_SESSION_WARNED.size() > 512) {
            Iterator<Map.Entry<UUID, Long>> warned = NO_SESSION_WARNED.entrySet().iterator();
            while (warned.hasNext()) {
                if (tick - warned.next().getValue().longValue() > 6000L) {
                    warned.remove();
                }
            }
        }
    }

    // ------------------------------------------------------------------ 回执码与字段映射

    static PacketUploadReply plain(byte code) {
        return new PacketUploadReply(code);
    }

    static PacketUploadReply text(byte code, String text) {
        return new PacketUploadReply(code, text);
    }

    static PacketUploadReply pair(byte code, long first, long second) {
        return new PacketUploadReply(code, first, second);
    }

    static PacketUploadReply accept() {
        return plain(PacketUploadReply.ACCEPT);
    }

    static PacketUploadReply ioError() {
        return plain(PacketUploadReply.IO_ERROR);
    }

    static PacketUploadReply empty() {
        return plain(PacketUploadReply.EMPTY);
    }

    static PacketUploadReply hashMismatch() {
        return plain(PacketUploadReply.HASH_MISMATCH);
    }

    static PacketUploadReply badName(String value) {
        return text(PacketUploadReply.BAD_NAME, value);
    }

    static PacketUploadReply duplicate(String name) {
        return text(PacketUploadReply.DUPLICATE, name);
    }

    static PacketUploadReply duplicateOtherName(String name) {
        return text(PacketUploadReply.DUPLICATE_OTHER_NAME, name);
    }

    static PacketUploadReply nameTaken(String value) {
        return text(PacketUploadReply.NAME_TAKEN, value);
    }

    static PacketUploadReply needConfirm(String name) {
        return text(PacketUploadReply.NEED_CONFIRM, name);
    }

    static PacketUploadReply notOgg(String name) {
        return text(PacketUploadReply.NOT_OGG, name);
    }

    static PacketUploadReply aborted(String reason) {
        return text(PacketUploadReply.ABORTED, reason);
    }

    static PacketUploadReply noSession(String rawId) {
        return text(PacketUploadReply.NO_SESSION, rawId);
    }

    static PacketUploadReply tooLarge(long singleFileLimit) {
        return pair(PacketUploadReply.TOO_LARGE, singleFileLimit, 0L);
    }

    static PacketUploadReply storeFull(long usedAndPending, long limit) {
        return pair(PacketUploadReply.STORE_FULL, usedAndPending, limit);
    }

    static PacketUploadReply quotaBytes(long usedBytes, long limit) {
        return pair(PacketUploadReply.QUOTA_BYTES, usedBytes, limit);
    }

    static PacketUploadReply quotaTracks(long usedTracks, long limit) {
        return pair(PacketUploadReply.QUOTA_TRACKS, usedTracks, limit);
    }

    static PacketUploadReply shortReply(long received, long totalBytes) {
        return pair(PacketUploadReply.SHORT, received, totalBytes);
    }

    static PacketUploadReply done(String name, long totalBytes) {
        return new PacketUploadReply(PacketUploadReply.DONE, name, totalBytes, 0L);
    }
}
