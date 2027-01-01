package com.ginka.explainstone.server;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketCatalogDigest;
import com.ginka.explainstone.net.PacketServerHello;
import com.ginka.explainstone.net.Protocol;
import com.ginka.explainstone.net.SpeakerActionFragmentHandler;
import com.ginka.explainstone.util.Log;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

/**
 * 服务端音频文件列表的**热更新驱动**：定时重扫，变了就喊一嗓子。
 *
 * <p>这条链的出口是"管理员把歌拷进去，两端都不用重启"——那件事只能靠轮询发现，因为文件系统不会
 * 通知我们。**周期重扫本身不再在 tick 线程上做目录 IO**：列举 `music/`、逐文件读属性、查看 `store/`
 * 有没有放错文件，都由后台单线程 `explainstone-scan`（{@link CatalogStore#requestRefreshAsync}）
 * 完成；tick 线程每个扫描节拍只提交任务，并在结果就绪时由 {@link CatalogStore#applyScanned}
 * 应用（内存里排队 / 审计；只有真出现不合格 / 超限文件时才在 tick 线程挪移或删除那几个文件）。
 * 上传收尾、认领、扫描路径页头解析等其余重 IO 也已搬进各自后台线程（见 PLAN E.4 6.2.12），
 * tick 线程只做内存回填与入队；分片下载的读盘交给后台 explainstone-audio-read，读线程按 tick 末
 * 排队的清理任务关句柄与清解析缓存（{@link AudioStore#endTick()}）。
 *
 * <p>重扫间隔按两端默认分档：**单人（集成服务端）1 秒、专用服 2 秒**；服主可在
 * `config/explainstone/settings.json` 的 `scanIntervalSeconds` 覆盖（0 / 缺项 = 上述默认，
 * 1–300 秒）。`scanIntervalSeconds` 只管扫描本身；**目录变化的广播与索引落盘不跟着它变慢**：
 * 索引落盘按固定 1 秒 / 2 秒的看家节拍走，广播在哈希队列跑空时当拍就喊、有文件还在登记时退回
 * 看家节拍（见 {@link #onServerTick}），否则调大扫描间隔会把"改完多久落盘 / 多久通知客户端"一起拖长。
 *
 * <p>**广播与重扫解耦**：登记一旦完成（哈希队列跑空）当拍就喊，不等重扫节拍；只有在一批文件还在
 * 陆续登记时才退回按节拍喊（否则客户端会被拉着反复拉整份列表）。见 {@link #onServerTick}。
 *
 * <p><b>广播只发版本号</b>（{@link PacketCatalogDigest#ANNOUNCE}）：真正落后的客户端自己来要全量，
 * 不落后的一个字节都不用收。
 *
 * <p>登录时补推一次：客户端进服那一刻还没发过任何请求，而"目录变化"可能发生在他登录之前。
 * 客户端侧还有 40 tick 的重试兜底，所以这个包丢了也不会永久卡住。
 */
@Mod.EventBusSubscriber(modid = Explainstone.MODID)
public final class CatalogTicker {

    /** 默认节拍（tick）：集成服务端 1 秒、专用服 2 秒。 */
    private static final int DEFAULT_TICKS_INTEGRATED = 20;
    private static final int DEFAULT_TICKS_DEDICATED = 40;

    /** 每秒的 tick 数：`scanIntervalSeconds` 换算成扫描间隔用。 */
    private static final int TICKS_PER_SECOND = 20;

    /** 自己数 tick，不去读 `MinecraftServer` 的计数器——那个字段的映射名在各版本里不一样。 */
    private static int tickCounter;

    private CatalogTicker() {
    }

    /**
     * 服务端关停：把重扫节拍归零。
     *
     * <p>不归零的后果很轻（下一个世界最多晚一个间隔扫第一次），但保留它会让"世界一加载就扫"
     * 这件事变得看运气——计数器停在间隔前一位时下一个世界第一个 tick 就扫，否则要等一整轮。
     * 归零后行为固定，排查时不用猜。
     */
    public static void reset() {
        tickCounter = 0;
        ChunkBudget.reset();
        AudioStore.reset();
    }

    /**
     * 重扫投放口之间的 tick 数。
     *
     * @param dedicated         是否专用服（决定自动档的默认间隔）
     * @param configuredSeconds `settings.json` 的 `scanIntervalSeconds`；0 = 自动
     */
    static int scanIntervalTicks(boolean dedicated, int configuredSeconds) {
        if (configuredSeconds > 0) {
            return configuredSeconds * TICKS_PER_SECOND;
        }
        return dedicated ? DEFAULT_TICKS_DEDICATED : DEFAULT_TICKS_INTEGRATED;
    }

    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        runWithEnd(new Runnable() {
            @Override
            public void run() {
                tickBody();
            }
        }, new Runnable() {
            @Override
            public void run() {
                // 收尾：关掉这一 tick 复用的分片读句柄并清掉同 tick 的解析缓存（下一 tick 重新按需打开）
                AudioStore.endTick();
            }
        });
    }

    /** 每个服务端 tick 的子系统步骤：逐项隔离异常，任何一项失败都不能带走其余步骤（G9-S10）。 */
    private static void tickBody() {
        // 分片收发的每玩家额度按 tick 归零：**放在取 server 之前**，任何提前 return 都不影响它，
        // 否则某一拍漏了归零，之后所有分片请求都会被算进"同一个 tick"，全被额度挡掉
        runStep("chunkBudget", new Runnable() {
            @Override
            public void run() {
                ChunkBudget.tick();
            }
        });
        // 后台读到的设置（settings.json）在这里应用：必须在下面算 scanInterval 之前，
        // 否则新间隔要等下一拍才生效；常驻路径只是查一眼空队列
        runStep("applySettings", new Runnable() {
            @Override
            public void run() {
                ServerSettings.applyLoaded();
            }
        });
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null) {
            return;
        }
        final boolean dedicated = server.isDedicatedServer();
        // 哈希摊在 tick 里（决策 AG）：这里只做"收上一轮结果 + 按 hashThreads 投出新任务"，
        // 真正的读文件发生在后台线程；每 tick 的投出量由 threadLimit 决定（专用服 1 路、集成服可多路），
        // 不是固定一个文件。主线程这边只有几次 isFile()
        runStep("pumpHashQueue", new Runnable() {
            @Override
            public void run() {
                CatalogStore.pumpHashQueue(!dedicated);
            }
        });
        // 后台补拷贝交回的结果（时长改正 / 已下架曲目的孤儿实体清理）：不碰 IO，只改内存与入队写盘
        runStep("applyRestoredEntities", new Runnable() {
            @Override
            public void run() {
                CatalogStore.applyRestoredEntities();
            }
        });
        // 后台时长解析交回的结果（重启后首次 REPORT_DURATION 的缓存未命中）：回填缓存并改正索引
        runStep("applyDurationSyncs", new Runnable() {
            @Override
            public void run() {
                CatalogStore.applyDurationSyncs();
            }
        });
        // 后台认领（store/ 或 cache/）交回的结果：主线程只做内存登记与删缓存，重 IO 已交给 explainstone-adopt
        runStep("applyAdoptions", new Runnable() {
            @Override
            public void run() {
                CatalogStore.applyAdoptions();
            }
        });
        // 后台下架（/es delete）交回的结果：主线程摘条目、记日志并回调（文件删除已交给 explainstone-delete）
        runStep("applyDeletes", new Runnable() {
            @Override
            public void run() {
                CatalogStore.applyDeletes();
            }
        });
        // 后台扫描交回的结果（每 tick 查一次空队列；就绪时在类锁内做纯内存的登记排队/审计）
        runStep("applyScanned", new Runnable() {
            @Override
            public void run() {
                CatalogStore.applyScanned();
            }
        });
        // 后台 codec 探测交回的结果（旧索引缺 codec 字段的条目）：改正编码并记脏回写
        runStep("applyCodecProbes", new Runnable() {
            @Override
            public void run() {
                CatalogStore.applyCodecProbes();
            }
        });
        // 后台清空交回的结果（/es clear）：主线程作废占用缓存并回话
        runStep("applyPurgeResults", new Runnable() {
            @Override
            public void run() {
                DropStore.applyPurgeResults();
            }
        });
        // 上传会话的过期清理也走每 tick——它只判断"多久没片了"，不做 IO
        runStep("uploadTick", new Runnable() {
            @Override
            public void run() {
                UploadStore.tick();
            }
        });
        // 删除账本的下发：内部只在第 200 拍（10 秒）比一次版本，变了才推
        runStep("deletedSync", new Runnable() {
            @Override
            public void run() {
                DeletedSync.tick();
            }
        });
        tickCounter++;
        final int housekeepingInterval = dedicated ? DEFAULT_TICKS_DEDICATED : DEFAULT_TICKS_INTEGRATED;
        final boolean housekeepingBeat = tickCounter % housekeepingInterval == 0;
        // 扫描间隔可配（settings.json 的 scanIntervalSeconds）；看家节拍固定，不跟着变慢
        final int scanInterval = scanIntervalTicks(dedicated, ServerSettings.scanIntervalSeconds());
        final boolean scanBeat = tickCounter % scanInterval == 0;
        // 目录变了就喊，**不等重扫节拍**：哈希队列一跑空（这批文件都登记完了）就当拍广播，
        // 单曲"扫描那一拍 + 2 tick"就能通知到客户端。
        // 队列还没空时退回按看家节拍喊：一批十几首同时落进来，若每登记一首就广播，客户端会被拉着
        // 反复拉整份列表；按节拍则最多 1–2 秒见一次进度。
        runStep("announce", new Runnable() {
            @Override
            public void run() {
                if ((housekeepingBeat || CatalogStore.hashQueueIdle()) && CatalogStore.takeDirty()) {
                    announce(server);
                }
            }
        });
        // 扫投放口：目录列举与每文件属性读取都在后台 explainstone-scan 线程做，这里只提交任务；
        // 结果在下一拍的 applyScanned 里应用，tick 线程不等盘
        runStep("scanRequest", new Runnable() {
            @Override
            public void run() {
                if (scanBeat) {
                    CatalogStore.requestRefreshAsync();
                }
            }
        });
        // 扫描路径这一拍里可能登记了十几首（每首都只标记了"要写盘"）：这里把攒下的脏 id
        // **编成增量行**交出去；文件长了该压缩时才拍一份全量快照。序列化 + 写 + 改名
        // 都在 explainstone-writer 上，并且再叠 1–2 秒 debounce（内容一直变也不会被饿死，见 WriteSchedule）
        runStep("flushDeferred", new Runnable() {
            @Override
            public void run() {
                if (housekeepingBeat) {
                    CatalogStore.flushDeferred();
                }
            }
        });
    }

    /**
     * 单测入口：执行 body 后无论成败都在 finally 里执行 onEnd（与 onServerTick 同构，G9-S10）。
     */
    static void runWithEnd(Runnable body, Runnable onEnd) {
        try {
            body.run();
        } catch (RuntimeException e) {
            Log.warn("server tick failed", e);
        } finally {
            runStep("audioEndTick", onEnd);
        }
    }

    /** 跑一个子系统步骤：RuntimeException 只记一行，不能带走同 tick 的其余步骤（G9-S10）。 */
    static void runStep(String name, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            Log.warn("server tick step failed step=" + name, e);
        }
    }

    /** 喊一嗓子"目录有新版本"，只发版本号；落后的客户端自己来要全量。 */
    private static void announce(MinecraftServer server) {
        for (EntityPlayerMP player : server.getPlayerList().getPlayers()) {
            PacketCatalogDigest.announce(player);
        }
    }

    @SubscribeEvent
    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.player instanceof EntityPlayerMP)) {
            return;
        }
        EntityPlayerMP player = (EntityPlayerMP) event.player;
        // 先握手（协议版本 + OP 位 + 会话 id），再报目录版本。
        // 顺序有意义：客户端拿到 ServerHello 才知道自己是管理员（界面据此决定画不画管理员区），
        // 也才知道可以要删除账本（门槛保证对端认识 27/28，不协商能力位，见 PacketServerHello 的类注释）
        ModNetwork.sendTo(player, new PacketServerHello(Protocol.PROTOCOL_VERSION,
            Permissions.level(player), Protocol.SESSION_NONE));
        CatalogStore.requestEnsureScannedAsync();
        PacketCatalogDigest.announce(player);
        // 玩家进入时也扫一次 `store/` 的孤儿（残片 / 没被引用的实体 → `rejected/`）。
        // 用登录这种"人员变动"的时刻而不是每个扫描节拍；`StoreFiles.sweep` 只按名字筛引用，
        // 几千个正常实体不逐个 stat，只有孤儿候选才碰盘。
        CatalogStore.sweepOrphansAsync("login");
        // 删除账本仍不在这里主动塞：客户端的 ClientSession 收到握手就发 id 28 来要一份，
        // 那一次就是"当场拿到"，服务端这里多推一份只是重复
    }

    /** 下线：进行中的上传直接作废（他的客户端已经发不出片，留着只会等超时）。 */
    @SubscribeEvent
    public static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.player != null) {
            UploadStore.cancel(event.player.getUniqueID());
        }
        if (event.player instanceof EntityPlayerMP) {
            // 分片额度跟着连接走：下次进服从满额度开始，不带着上一局的计数
            ChunkBudget.forget(event.player.getUniqueID());
            // 未收齐的动作分片（G15-1）也随会话作废，不让下一位同 UUID 的玩家接到旧半截
            SpeakerActionFragmentHandler.forget(event.player.getUniqueID());
            // 下线时清一次 `store/` 的孤儿。放在 cancel 之后：他正在传的那份 `.part`
            // 已经被删或至少不在写了，清扫不会撞上一个还开着的句柄
            CatalogStore.sweepOrphansAsync("logout");
        }
    }
}
