package com.ginka.explainstone.server;

import java.util.Locale;

import com.ginka.explainstone.logic.AdminAction;
import com.ginka.explainstone.logic.AdminResult;
import com.ginka.explainstone.util.Log;

/**
 * 管理动作的审计出口：**谁、在什么时候、想做什么、结果如何**。
 *
 * <p>为什么必须单独留痕，而不是混在普通 info 里：管理员能删整个投放口、能认领索引、能删条目。
 * 出事后第一个问题是"这是谁干的"，而普通日志会被扫描、上传、播放的记录埋掉。这里的每一行都以
 * {@code admin } 开头，一条 {@code grep "admin "} 就能拉出完整的管理操作史。
 *
 * <p>字段名保持 ASCII（见 {@link Log}），{@code detail} 里可以有人名与文件名——那是给人看的。
 * detail 会先清洗：换行与制表符会把一行日志拆成两行，控制字符能伪造日志格式。
 */
public final class AuditLog {

    /** detail 的上限；文件名加上附带说明，200 字符足够，太长只会撑坏日志。 */
    private static final int MAX_DETAIL = 200;

    private AuditLog() {
    }

    /**
     * 记一条。
     *
     * @param actor  执行者：玩家名，或 {@code console}（控制台 / 命令方块 / RCON 统一这么记）
     * @param action 动作；认不出来时可以是 {@code null}，用 {@code unknown} 占位
     * @param result 结局
     * @param detail 附注（目标、数量、拒绝原因），可为空
     */
    public static void record(String actor, AdminAction action, AdminResult result, String detail) {
        String line = "admin actor=" + clean(actor, 40)
            + " action=" + (action == null ? "unknown" : action.id())
            + " result=" + (result == null ? "unknown" : result.name().toLowerCase(Locale.ROOT))
            + " detail=" + clean(detail, MAX_DETAIL);
        // 拒绝了谁 / 失败了 → warn（与 Log 的级别口径一致：拒绝是"请求没做成"，要能一眼筛出来）；
        // 正常完成与"要再确认" → info
        if (result != null && result.isFailure()) {
            Log.warn(line);
        } else {
            Log.info(line);
        }
    }

    /** 去掉会破坏单行格式的字符，并把超长内容截断。 */
    private static String clean(String text, int limit) {
        if (text == null || text.isEmpty()) {
            return "-";
        }
        // 要截断时给省略号**留一位**：原来先写满 limit 再补 '…'，结果长度成了 limit+1
        boolean truncated = text.length() > limit;
        int cap = truncated ? Math.max(1, limit - 1) : limit;
        StringBuilder builder = new StringBuilder(Math.min(text.length(), cap));
        for (int i = 0; i < text.length() && builder.length() < cap; i++) {
            char c = text.charAt(i);
            builder.append(c < 0x20 || c == 0x7F ? ' ' : c);
        }
        if (truncated) {
            builder.append('…');
        }
        return builder.toString();
    }
}
