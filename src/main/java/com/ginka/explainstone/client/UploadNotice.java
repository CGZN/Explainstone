package com.ginka.explainstone.client;

/**
 * 上传页的**提示信息栏**：一条最新的话，等界面来取。
 *
 * <p>为什么要单独一个信箱，而不是直接往聊天栏发：界面点出来的上传，**成与败都不该进聊天栏**。
 * 一次点十首就是十行"文件太大 / 配额不足"，把别人的话、服务端的回执全顶出屏幕；而这些结论
 * 本来就该出现在上传页上——玩家正看着那一页，眼睛在页面上，不在聊天框里。
 *
 * <p>只有**命令**（{@code /es upload}）还往聊天栏回话：那是玩家主动敲的，答在哪儿是他提问的地方。
 *
 * <p>线程：只在客户端主线程写与读（{@code Uploader} 的失败路径都在主线程，哈希线程要把结果
 * 交回主线程才调它）。
 */
public final class UploadNotice {


    /** 最新提示与版本号：随界面来取 / 清空。 */
    private static final class State {
        int sequence;
        String text;
    }

    private static final State STATE = new State();

    private UploadNotice() {
    }

    /** 记一条最新提示；界面在下一帧取走。 */
    public static void post(String message) {
        if (message == null || message.isEmpty()) {
            return;
        }
        STATE.text = message;
        STATE.sequence++;
    }

    /** 版本号：界面比对它就知道"有没有新话"，不必每帧比字符串。 */
    public static int sequence() {
        return STATE.sequence;
    }

    /** 最新一条；没有就 {@code null}。 */
    public static String text() {
        return STATE.text;
    }

    /**
     * 清掉上一条提示。
     *
     * <p>调用点是 {@code Uploader.startQuiet}（新的一次尝试开始前），**不是界面关闭时**：界面关掉后
     * 再打开仍会看到上一次的结论（信箱设计），直到下一次上传开始或显式调用本方法才清。
     */
    public static void clear() {
        STATE.text = null;
        STATE.sequence++;
    }
}
