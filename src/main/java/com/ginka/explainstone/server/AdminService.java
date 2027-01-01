package com.ginka.explainstone.server;

import com.ginka.explainstone.logic.AdminAction;
import com.ginka.explainstone.logic.AdminResult;
import com.ginka.explainstone.logic.TrackRef;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.MessageKey;

import java.util.List;
import java.util.Locale;

import net.minecraft.command.ICommandSender;
import net.minecraft.util.text.TextComponentTranslation;

/**
 * 管理动作的**唯一裁决与执行入口**。
 *
 * <p>命令（控制台 / RCON）与网络包（客户端的 {@code /es server …}）都只做两件事：把参数翻译成
 * {@link AdminAction}，然后调这里。**权限判定、二次确认、审计、回话全在这一处**——分开写的话，
 * "命令能删、包不能删"或者"包不问确认"这类漏洞迟早出现，而且只在某一条入口上出现。
 *
 * <p>回话统一用 {@link TextComponentTranslation}：服务端不知道客户端用什么语言，把 key 与参数发过去，
 * 由客户端自己翻译。所以这里的任何提示都**不要拼中文**。
 */
public final class AdminService {

    private AdminService() {
    }

    /**
     * 执行一个管理动作。
     *
     * @param sender   来源：玩家、控制台、命令方块或 RCON
     * @param actionId 动作标识（线上与命令行里那个人读的词）；认不出就是"未知动作"
     * @param args     动作自己的参数（{@code delete <名字>} 里的名字）；没有就传 {@code null} 或空数组。
     *                 **不要在这里放"权限"**：等级永远按 sender 现查
     */
    public static void run(ICommandSender sender, String actionId, String[] args) {
        String actor = Permissions.label(sender);
        // 翻译成动作也在这一处：命令行与网络包都只交"人们写的那个词"，
        // 免得两边各写一份 byId 之后，"包能删、命令删不了"这种分叉没人发现
        AdminAction action = AdminAction.byId(actionId);
        if (action == null) {
            // 带上认不出的那个词：只说"没有这个动作"而不说是什么，等于让人自己猜
            reply(sender, "msg.explainstone.admin.unknown_action",
                actionId == null ? "" : actionId);
            AuditLog.record(actor, null, AdminResult.UNKNOWN_ACTION, "id=" + actionId);
            return;
        }

        int level = Permissions.level(sender);
        if (level < action.minLevel()) {
            // **参数顺序**：文案是「等级 %2$s 及以上，你当前的等级是 %1$s」。把 action.id() 塞进
            // %1$s 的话，非 OP 敲 purge 会看到"你当前的等级是 purge"——一个能让玩家以为
            // "我是不是哪里打错了"的句子。
            reply(sender, "msg.explainstone.admin.denied", level, action.minLevel());
            AuditLog.record(actor, action, AdminResult.DENIED,
                "level=" + level + " need=" + action.minLevel());
            return;
        }

        try {
            switch (action) {
                case WHOAMI:
                    whoami(sender, level);
                    AuditLog.record(actor, action, AdminResult.OK, "level=" + level);
                    return;
                case DROP_USAGE:
                    usage(sender, actor);
                    return;
                case PURGE_DROP:
                    purgeDrop(sender, actor, action);
                    return;
                case DELETE_TRACK:
                    deleteOne(sender, actor, action, args);
                    return;
                case RESCAN:
                    rescan(sender, actor, action);
                    return;
                case ADOPT:
                    adopt(sender, actor, action);
                    return;
                default:
                    // 枚举加了新动作却忘了在这里接：当成"做不到"，别静默成功
                    reply(sender, "msg.explainstone.admin.not_implemented", action.id());
                    AuditLog.record(actor, action, AdminResult.FAILED, "not-implemented");
            }
        } catch (RuntimeException e) {
            reply(sender, "msg.explainstone.admin.failed");
            AuditLog.record(actor, action, AdminResult.FAILED, e.toString());
        }
    }

    private static void whoami(ICommandSender sender, int level) {
        reply(sender, level >= Permissions.OP_LEVEL
            ? "msg.explainstone.admin.whoami.op"
            : "msg.explainstone.admin.whoami.plain", level);
    }

    /**
     * 投放口占用：**已用 / 上限 / 剩余**，单位 MiB（U5）。
     *
     * <p>上限是这一版才有的（U3），所以文案里一并给出——只说"用了多少"回答不了管理员真正的问题
     * "还能放多少"。任何玩家都能问：这条命令只读，不含任何服务端数据。
     */
    private static void usage(ICommandSender sender, String actor) {
        DropStore.Usage usage = DropStore.usage();
        reply(sender, "msg.explainstone.admin.usage",
            usage.files, usage.mib(), usage.limitMib(), usage.freeMib());
        // 拒收区单独一行：它是"我拷错的那几版去哪了"的答案，也是"盘为什么又小了"的答案
        DropStore.Usage rejected = DropStore.rejectUsage();
        reply(sender, "msg.explainstone.admin.usage_rejected",
            rejected.files, rejected.mib(), rejected.limitMib(), rejected.freeMib());
        // 曲库（store/）单独一行：它是唯一"删了就下架"的地方，不到爆盘没人会想起它
        long storeLimit = ServerSettings.storeBytes();
        int tracks = CatalogStore.trackCount();
        long storeUsed = CatalogStore.storeBytes();
        if (storeLimit > 0L) {
            reply(sender, "msg.explainstone.admin.usage_store",
                Integer.valueOf(tracks), mib(storeUsed), mib(storeLimit));
        } else {
            reply(sender, "msg.explainstone.admin.usage_store_unlimited",
                Integer.valueOf(tracks), mib(storeUsed));
        }
        // **只读查询不进审计**：这条对全部玩家开放，一个人来回查十次就是十行 `admin …`，
        // 会把真正的"谁删了什么"埋掉。留 debug 一行，排障时能对上，平时看不见。
        Log.debug("admin usage actor=" + actor + " files=" + usage.files
            + " bytes=" + usage.bytes + " limit=" + usage.limitBytes
            + " reject-files=" + rejected.files + " reject-bytes=" + rejected.bytes
            + " reject-limit=" + rejected.limitBytes
            + " store-tracks=" + tracks + " store-bytes=" + storeUsed
            + " store-limit=" + (storeLimit == 0L ? "unlimited" : storeLimit));
    }

    /**
     * 立刻重扫投放口与实体目录：等于是把下一次自动扫描（默认每 1–2 秒的扫描节拍）提前跑一次，外加一次实体审计。
     *
     * <p>回话里的数字都是"这一次看到的"：投放口文件数、新排队待哈希数、`store/` 缺 / 补 / 摘 /
     * 暂缓数。**不给"已登记 N 首"**——哈希按 tick 摊开，命令返回的那一刻还没算完，报一个会变的
     * 数字只会让人以为重扫丢了歌。
     */
    private static void rescan(final ICommandSender sender, final String actor, final AdminAction action) {
        // 重 IO 交给后台扫描，主线程只在回调里回话与记审计（B5）
        CatalogStore.rescanAsync(new java.util.function.Consumer<CatalogStore.RescanResult>() {
            @Override
            public void accept(CatalogStore.RescanResult result) {
                if (!result.ok) {
                    // 两种"不能扫"分开说：索引丢了要管理员拍板（adopt / 恢复备份），
                    // 读盘失败只要等 5 秒自动重试——把两者回成同一句话，人会照着错的那条去处置
                    reply(sender, result.indexMissing
                        ? "msg.explainstone.admin.rescan_index_missing"
                        : "msg.explainstone.admin.rescan_blocked");
                    AuditLog.record(actor, action, AdminResult.FAILED,
                        result.indexMissing ? "index-missing" : "baseline-unreadable");
                    return;
                }
                reply(sender, "msg.explainstone.admin.rescan",
                    String.valueOf(result.files), String.valueOf(result.queued),
                    String.valueOf(result.missing), String.valueOf(result.restored),
                    String.valueOf(result.dropped), String.valueOf(result.deferred));
                AuditLog.record(actor, action, AdminResult.OK,
                    "files=" + result.files + " queued=" + result.queued
                        + " missing=" + result.missing + " restored=" + result.restored
                        + " dropped=" + result.dropped + " deferred=" + result.deferred);
            }
        });
    }

    /**
     * 认领 `store/` 里的实体：只在索引文件丢失、服务端禁写时才有事可做。
     *
     * <p>三种结果分开回话——"没有可认领的状态"（索引好好的 / 本来就是新装的服）与
     * "`store/` 读不出名单"（什么都别动）是完全不同的处境，回同一句会让人以为命令坏了。
     */
    private static void adopt(final ICommandSender sender, final String actor, final AdminAction action) {
        // 认领要判合规、删不合规、解析每份页头（可能几十上百首）：交给后台线程，回调在主线程回话与记审计
        CatalogStore.adoptStoreAsync(new java.util.function.Consumer<CatalogStore.AdoptResult>() {
            @Override
            public void accept(CatalogStore.AdoptResult result) {
                if (!result.ok) {
                    if (result.busy) {
                        reply(sender, "msg.explainstone.admin.adopt_busy");
                        AuditLog.record(actor, action, AdminResult.FAILED, "busy");
                    } else if (result.unreadable) {
                        reply(sender, "msg.explainstone.admin.adopt_failed");
                        AuditLog.record(actor, action, AdminResult.FAILED, "store-unreadable");
                    } else {
                        reply(sender, "msg.explainstone.admin.adopt_not_needed");
                        // 正常空跑不是失败（AUD-S3-5）：与 purge / delete 的无可做记同一档 NOTHING_TO_DO（info）
                        AuditLog.record(actor, action, AdminResult.NOTHING_TO_DO, "not-applicable");
                    }
                    return;
                }
                reply(sender, "msg.explainstone.admin.adopt", result.adopted, result.dropped,
                    result.cleared, result.named);
                AuditLog.record(actor, action, AdminResult.OK,
                    "adopted=" + result.adopted + " dropped=" + result.dropped
                        + " cleared=" + result.cleared + " named=" + result.named);
            }
        });
    }

    /**
     * 下架一首歌（U7）：删 {@code store/} 实体 + 投放口原件，再摘索引条目。
     *
     * <p>参数可以指向**名字**，也可以指向**内容**（完整 sha1 / 前 8 位起的前缀，可带 {@code .ogg}，
     * 见 {@link TrackRef}）：管理员手上常常是 {@code store/<sha1>.ogg} 这种文件名，逼他先回列表里
     * 找名字只是多一道手续。前缀对上多首时**不猜**——回出对上的那几首，让他多给几位。
     *
     * <p>对不上时回"列表里没有这首"，不模糊匹配：删错一首比多敲一次更糟。
     */
    private static void deleteOne(ICommandSender sender, String actor, AdminAction action,
                                  String[] args) {
        String raw = args == null || args.length == 0 ? null : args[0];
        String text = raw == null ? null : raw.trim();
        if (text == null || text.isEmpty()) {
            reply(sender, "msg.explainstone.admin.delete_usage");
            AuditLog.record(actor, action, AdminResult.BAD_ARG, "missing-name");
            return;
        }
        TrackRef ref = TrackRef.parse(text);
        TrackId id = null;
        String scope = ref == null ? "name:" + text : ref.describe();
        if (ref != null && ref.isId()) {
            List<TrackEntry> hits = CatalogStore.findByPrefix(ref.hexPrefix());
            if (hits.size() > 1) {
                reply(sender, "msg.explainstone.admin.deleted_ambiguous", ref.hexPrefix(),
                    preview(hits));
                AuditLog.record(actor, action, AdminResult.NOTHING_TO_DO,
                    "ambiguous=" + ref.hexPrefix() + " hits=" + hits.size());
                return;
            }
            if (hits.size() == 1) {
                id = hits.get(0).id();
            }
        }
        if (id == null) {
            // id 形状但一首也没对上时，退回按名字再查一遍：名字恰好是 8 位十六进制这种极端情形
            // 不能因此删不掉。`/es list` 里显示的是带 .ogg 的名字，省掉后缀也认。
            id = CatalogStore.idOf(text);
            if (id == null && !text.toLowerCase(Locale.ROOT).endsWith(".ogg")) {
                id = CatalogStore.idOf(text + ".ogg");
            }
        }
        if (id == null) {
            reply(sender, "msg.explainstone.admin.deleted_none", text);
            AuditLog.record(actor, action, AdminResult.NOTHING_TO_DO, scope);
            return;
        }
        final TrackId targetId = id;
        // 删除文件在后台线程做，回调在主线程回话与记审计（决策 DN：长 IO 不占 tick 线程）
        CatalogStore.deleteTrackAsync(targetId, actor,
            new java.util.function.Consumer<CatalogStore.DeleteResult>() {
                @Override
                public void accept(CatalogStore.DeleteResult result) {
                    if (!result.ok) {
                        reply(sender, "msg.explainstone.admin.delete_failed",
                            result.name == null ? text : result.name);
                        AuditLog.record(actor, action, AdminResult.FAILED,
                            scope + " id=" + targetId.shortHex()
                                + " drop=" + result.dropRemoved + " entity=" + result.entityRemoved);
                        return;
                    }
                    reply(sender, "msg.explainstone.admin.deleted", result.name, mib(result.bytes));
                    AuditLog.record(actor, action, AdminResult.OK,
                        scope + " name=" + result.name + " id=" + targetId.shortHex()
                            + " bytes=" + result.bytes);
                }
            });
    }

    /** 前缀对上多首时只列前三首：再多也读不完，关键是让人知道"不是唯一的"。 */
    private static String preview(List<TrackEntry> hits) {
        StringBuilder builder = new StringBuilder();
        int limit = Math.min(3, hits.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                builder.append("、");
            }
            TrackEntry entry = hits.get(i);
            builder.append(entry.name()).append("（").append(entry.id().shortHex()).append("）");
        }
        if (hits.size() > limit) {
            builder.append("… 共 ").append(hits.size()).append(" 首");
        }
        return builder.toString();
    }

    /** MiB 保留一位小数：下架一首 3.4 MiB 的歌显示成 "3" 会让人以为删错了东西。 */
    private static String mib(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / (1024.0 * 1024.0));
    }

    /**
     * 清空投放口**与拒收区**：**一次执行、不要短码**。
     *
     * <p>投放口删的是原件，拒收区删的是失败品（超限的、格式不对的），两处都不动列表与
     * {@code store/}，误触之后重新拷一份就能重建；真正的"下架"没有这么轻，所以这条路上没有
     * 二次确认，而是靠等级把它关在管理员以内。
     */
    private static void purgeDrop(final ICommandSender sender, final String actor, final AdminAction action) {
        // 删除在后台线程，结果回调在主线程；回调里的计数就是 clear 本体看到的数（不再先调 usage 全目录 stat）
        DropStore.purgeAsync(new java.util.function.Consumer<DropStore.PurgeResult>() {
            @Override
            public void accept(DropStore.PurgeResult result) {
                if (result.sawFiles <= 0 && result.sawRejectFiles <= 0) {
                    reply(sender, "msg.explainstone.admin.purged_none");
                    AuditLog.record(actor, action, AdminResult.NOTHING_TO_DO, "scope=drop+reject");
                    return;
                }
                // **文案分三个 key，不是为了好看**：`purged` 是 4.0.0 就有的单参数文案，跨版本必须保持
                // 一个占位符——挪用同一个 key 加第二个 `%2$s`，4.2.8 及更早客户端配新服时会拿到缺参数的
                // 句子。只有真的删了拒收区才用新 key，老客户端也就只有这一种情形不认识。
                if (result.clearedNothing()) {
                    // 有东西、一份都没删掉（被占用 / 权限）：**不能回"都是空的"**——那会让管理员以为清过了
                    reply(sender, "msg.explainstone.admin.purge_failed",
                        result.sawFiles, result.sawRejectFiles);
                } else if (result.rejectFiles > 0) {
                    reply(sender, "msg.explainstone.admin.purged_both", result.files, result.rejectFiles);
                } else {
                    reply(sender, "msg.explainstone.admin.purged", result.files);
                }
                AuditLog.record(actor, action, result.clearedNothing() ? AdminResult.FAILED : AdminResult.OK,
                    "scope=drop+reject removed=" + result.files + " reject=" + result.rejectFiles
                        + " bytes=" + result.bytes + " reject-bytes=" + result.rejectBytes
                        + " saw-drop=" + result.sawFiles + " saw-reject=" + result.sawRejectFiles);
            }
        });
    }

    private static void reply(ICommandSender sender, String key, Object... args) {
        if (sender == null) {
            return;
        }
        sender.sendMessage(new TextComponentTranslation(MessageKey.of(sender, key), args));
    }
}
