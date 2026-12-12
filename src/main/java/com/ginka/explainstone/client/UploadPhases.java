package com.ginka.explainstone.client;

/**
 * 上传流水线的**六个相位**，以及每个相位在这一 tick 该做什么。
 *
 * <p>{@code Uploader.tick()} 原来是一串"相位等于几就做什么"的 if；这里把那串 if 变成一张
 * {@link Step} 表，好处是**"哪些相位不算卡死"第一次能被单测钉住**——这条判据很容易被
 * "顺手加个超时"改坏，而改坏的表现是"传到第 10 秒自己放弃"（32 MiB 的歌要 14 秒），
 * 只有真传过大文件才会撞上。
 *
 * <p>相位顺序（箭头是正常路径，其它都是异常）：
 * <pre>
 *   CHECKING ──哈希+账本过──> READY ──占通道──> WAIT_ACCEPT ──ACCEPT──> SENDING ──发完──> WAIT_DONE ──DONE──> 收尾
 *                                  │                  │
 *                                  └─删过，问玩家─> WAIT_CONFIRM
 * </pre>
 *
 * <p><b>这张表只描述"该做什么"，不执行任何东西</b>：真正的发包、读文件、收尾仍在
 * {@code Uploader}。所以它不会成为"第二套真相"——{@code Uploader.tick()} 直接按表分派。
 */
public final class UploadPhases {

    /** 刚点下去 / 刚开始：后台线程算哈希、比账本。 */
    public static final int CHECKING = 0;
    /** 哈希算完了、账本比对也过了，**可以问服务端收不收**（可能还在排队，等轮到它才问）。 */
    public static final int READY = 1;
    /** 等玩家回答"删过的这首还要不要传"（可能是队里那一首，不一定是正在传的那首）。 */
    public static final int WAIT_CONFIRM = 2;
    public static final int WAIT_ACCEPT = 3;
    public static final int SENDING = 4;
    public static final int WAIT_DONE = 5;

    /** 这一 tick 该做的事。 */
    public enum Step {
        /** 等哈希：只判"卡死没有"，不重复发起。 */
        WAIT_HASH,
        /** 检查完了：问服务端收不收（理论上前一步已经问过，这里是兜底）。 */
        ASK_ACCEPT,
        /** 等玩家回答确认框：**不判卡死**，时限由 {@code CONFIRM_TICKS} 单独管。 */
        NONE,
        /** 发片阶段：**不算"卡住"**，进度由本端推进，服务端每片都不回话。 */
        PUMP,
        /** 等回话（受理 / 收尾）：按"空闲太久"判卡死。 */
        WAIT_REPLY
    }

    private UploadPhases() {
    }

    /**
     * 相位 → 这一步做什么。
     *
     * <p>**未知相位按"等回话"兜底**：与拆之前那串 if 的最后一段一致（那里也是"剩下的都按空闲判死"），
     * 这样即使哪天多一个相位，行为是"能被超时收掉"，而不是永远挂着。
     */
    public static Step stepOf(int phase) {
        switch (phase) {
            case CHECKING:
                return Step.WAIT_HASH;
            case READY:
                return Step.ASK_ACCEPT;
            case WAIT_CONFIRM:
                return Step.NONE;
            case SENDING:
                return Step.PUMP;
            case WAIT_ACCEPT:
            case WAIT_DONE:
            default:
                return Step.WAIT_REPLY;
        }
    }

    /**
     * 这一步受不受"空闲超时"约束。
     *
     * <p>只有等哈希与等回话受约束。**发片（{@link Step#PUMP}）与等人回答（{@link Step#NONE}）不受**：
     * 前者每 tick 都在主动发、进度由本端推进；后者是给人读的时间。
     */
    public static boolean hasIdleTimeout(Step step) {
        return step == Step.WAIT_HASH || step == Step.WAIT_REPLY;
    }

    /**
     * 这条回话是不是**上一首**的（迟到的）。
     *
     * <p>{@code token == 0} 是"老服务端不回声 token"，一律当真——它没有区分能力，只能按"就是这一首"处理。
     * 迟到的 {@code DONE} 若被当真，会把一首**一片都没发**的歌记成"传成功"；迟到的 {@code NAME_TAKEN}
     * 会拿上一首的理由把这一首判死。所以判据必须在这里，而不是散在调用点。
     */
    public static boolean isStaleReply(int replyToken, int currentToken) {
        return replyToken != 0 && replyToken != currentToken;
    }
}
