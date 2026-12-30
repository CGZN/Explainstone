package com.ginka.explainstone.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.util.math.BlockPos;

/**
 * **Esc 挂起集合**：玩家开着暂停菜单时，本设备不发声的那些方块（决策 AC）。
 *
 * <p>它只描述"这一端现在不该出声"，**不改变任何服务端状态**——服务端照常播、别人照常听。
 * 恢复时集合被 {@code SpeakerPlayback} 取走：原声源直接续播（多人补上菜单停留时长），
 * 同时逐个向服务端要一次新快照（进度 + 当前曲目）；Esc 期间别人换了歌或被暂停时，
 * 新快照到达后按正常规则切换或停声。
 *
 * <p>换世界 / 断线时清空（{@link com.ginka.explainstone.client.SpeakerPlayback#stopAll()} 调用）。
 */
public final class ClientSuspension {

    private static final Set<BlockPos> SUSPENDED = ConcurrentHashMap.newKeySet();

    private ClientSuspension() {
    }

    /** 挂起这一块（Esc 期间本设备不出声）。 */
    public static void suspend(BlockPos pos) {
        if (pos != null) {
            SUSPENDED.add(pos.toImmutable());
        }
    }

    public static boolean isSuspended(BlockPos pos) {
        return pos != null && SUSPENDED.contains(pos.toImmutable());
    }

    /**
     * 取走并清空：恢复时调用，返回"这一轮被挂起过"的方块。
     *
     * <p>取走而不是只读，是为了让调用方一眼看出"这次恢复要补几块方的快照"，
     * 同时避免同一批方块在下次 Esc 时被重复计入。
     */
    public static List<BlockPos> drain() {
        List<BlockPos> out = new ArrayList<BlockPos>(SUSPENDED);
        SUSPENDED.clear();
        return out;
    }

    public static int size() {
        return SUSPENDED.size();
    }

    public static void clear() {
        SUSPENDED.clear();
    }
}
