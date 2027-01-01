package com.ginka.explainstone.server;

import com.ginka.explainstone.net.PacketSpeakerAction;
import com.ginka.explainstone.net.SpeakerActionFragmentHandler;
import com.ginka.explainstone.util.Log;

/**
 * 服务端关停时把本模组所有 {@code static} 状态清掉（{@code FMLServerStoppingEvent} 的落点）。
 *
 * <p><b>为什么必须清</b>：mod 的类只加载一次，而 {@link CatalogStore}、{@link UploadStore} 这类
 * 类把整份运行时状态放在 {@code static} 字段里（1.12.2 没有 per-server 的实例化入口，Forge 也不
 * 提供"世界卸载"的钩子）。单人游戏退出存档再进另一个存档时，**进程、类、静态字段全都还是那一份**：
 * 目录索引指向上一个存档的 {@code config/explainstone/}，`loaded` 仍是 true，于是新世界既不读自己的
 * `index.ndjson`、也不打那行 `catalog dir=`，列表里挂着一堆当前世界根本不存在的歌；上传会话还握着
 * 已失效的 `.part` 句柄（Windows 上会让下一次上传直接 IO_ERROR）。
 *
 * <p><b>清哪些、为什么是这些</b>：
 * <ul>
 *   <li>{@link UploadStore#reset()} —— 先断文件句柄（它持着 {@code .part} 的 {@code FileOutputStream}）；</li>
 *   <li>{@link CatalogStore#reset()} —— 索引、名字/来源表、mtime 表、待哈希队列、删除账本；</li>
 *   <li>{@link ServerSettings#reset()} —— 投放口与拒收区上限的缓存（换存档后要重新读配置）；</li>
 *   <li>{@link DropStore#reset()} —— 拒收区上限的检查节拍；</li>
 *   <li>{@link TimelineTicker#reset()} —— "这条提示已经打过"的标记；</li>
 *   <li>{@link CatalogTicker#reset()} —— 重扫节拍计数器。</li>
 * </ul>
 *
 * <p><b>不清哪些</b>：磁盘上的东西一概不动（`index.ndjson`、`store/`、`music/`、`deleted.ndjson` 都是
 * 持久数据，下一次加载还会读回来）；方块实体里的播放状态也不动——它跟着世界存档走，世界卸载时
 * 由 Minecraft 自己写盘，这里插手只会把"没保存的进度"抹掉。
 *
 * <p>顺序有意义：先作废上传（会碰 `store/` 目录下的 `.part`），再清目录索引。反过来的话
 * {@code CatalogStore} 已经 `loaded=false`，上传收尾时的 {@code audioDir()} 又会把目录重新加载一遍
 * ——关停过程中平白多一次全目录扫描。
 */
public final class ServerState {

    private ServerState() {
    }

    /** 由 {@code Explainstone#serverStopping} 调用；任何一段失败都不影响后面几段。 */
    public static void reset() {
        // 推进代次前先把待写盘的内容落完：写队列任务携带取走时的代次，先推进会把停服前
        // 最后一批"立即落盘"的索引变更当成旧代次任务丢掉（决策 DN 口径与 CatalogPersistence.reset 一致）
        try {
            CatalogPersistence.flushPendingWrites();
        } catch (RuntimeException e) {
            Log.error("server reset: flush pending writes failed", e);
        }
        // 统一会话代次（决策 DN）：先推进再清理任何子系统，旧代次的后台任务随后一律作废
        ServerSessionEpoch.advance();
        try {
            UploadStore.reset();
        } catch (RuntimeException e) {
            Log.error("server reset: upload store failed", e);
        }
        try {
            CatalogStore.reset();
        } catch (RuntimeException e) {
            Log.error("server reset: catalog store failed", e);
        }
        // 后面几段也各自包一层：它们和上面两段一样会在关停路径上跑，
        // 一段抛异常就跳过剩下的清理（上一个世界读到的上限、节拍就会一直生效到进程结束）。
        resetQuietly("drop limit", new Runnable() {
            @Override
            public void run() {
                // 投放口上限是"每份配置一份"的缓存：换存档 / 换服之后要重新读盘
                ServerSettings.reset();
            }
        });
        resetQuietly("drop store", new Runnable() {
            @Override
            public void run() {
                // 拒收区上限的检查节拍（它会一直数到 150 才查一次）
                DropStore.reset();
            }
        });
        resetQuietly("timeline ticker", new Runnable() {
            @Override
            public void run() {
                TimelineTicker.reset();
            }
        });
        resetQuietly("catalog ticker", new Runnable() {
            @Override
            public void run() {
                CatalogTicker.reset();
            }
        });
        resetQuietly("deleted sync", new Runnable() {
            @Override
            public void run() {
                DeletedSync.reset();
            }
        });
        resetQuietly("heavy action throttle", new Runnable() {
            @Override
            public void run() {
                // 上一个世界点过重扫 / 认领的 10 秒冷却，不该拦新存档里的同一操作
                PacketSpeakerAction.resetHeavyActionThrottle();
            }
        });
        resetQuietly("speaker action fragments", new Runnable() {
            @Override
            public void run() {
                // 上一个世界没收齐的动作分片（G15-1）不能带进新存档
                SpeakerActionFragmentHandler.reset();
            }
        });
        Log.info("server state reset (stopping)");
    }

    /** 每一段各自收异常：一段失败不该让后面的清理整段跳过。 */
    private static void resetQuietly(String what, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            Log.error("server reset: " + what + " failed", e);
        }
    }
}
