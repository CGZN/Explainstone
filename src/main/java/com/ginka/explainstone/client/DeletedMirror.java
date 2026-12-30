package com.ginka.explainstone.client;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import com.ginka.explainstone.logic.DeletedView;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketDeletedRequest;
import com.ginka.explainstone.util.Log;
import com.ginka.explainstone.util.Threads;

/**
 * 客户端对**删除账本**的唯一持有者：一份 10 秒更新的简表（只记 sha1）+ 按需去要。
 *
 * <p>它服务两件事：
 * <ol>
 *   <li><b>上传前先自己比对</b>：算完 sha1 立刻查这里，命中就先问玩家一句，别等传完再说"服务端删过"；</li>
 *   <li><b>上传页的行状态</b>：知道"这首删过"才谈得上在页面上提一句（不阻塞、不猜）。</li>
 * </ol>
 *
 * <p><b>它不是权威</b>：服务端在收片前还会再比一次账本（{@code UploadStore.onQuery}），
 * 这里命中只是"先问"，这里没命中而服务端命中时服务端会回 {@code NEED_CONFIRM}。
 * 两侧都对不上才是真的对不上。
 *
 * <p>**内容只有 sha1**：一条记录就是一个内容 id，没有名字、时间、原因——玩家这边只用它判"删没删过"。
 *
 * <p><b>谁在更新它</b>：服务端每 10 秒推一次（变了才推，推给在服的每个人）；客户端在收到登录握手、
 * 打开上传页、点某一行、点「重扫本地文件」、{@code /es reload} 时主动要一份。
 * 没有"握手确认支持"这一步：能连上的对端一定认识 id 27/28（门槛是
 * {@code [6.2.2,7.0.0)}），见 {@code DeletedSync} 的类注释。
 *
 * <p><b>为什么会有一条"不是服务端给的"</b>：玩家在确认框里点了「传回去」，就代表他决定把这份内容
 * 重新登记，服务端收到后必定抹掉账本那一条。等下一次推送（最多 10 秒）才更新的话，这段时间里
 * 再点同一首还会被问一遍——所以这里**当场抹掉**（{@link #forget}）。抹早了也不怕：上传失败时
 * {@code Uploader} 会重新要一份账本，服务端下一版推送也会整份覆盖回来。
 *
 * <p><b>线程</b>：
 * <ul>
 *   <li>{@link #accept} / {@link #forget} 在客户端主线程（包处理 / 点确认）；</li>
 *   <li>{@link #contains} 也在主线程（哈希收尾时比对）——{@link DeletedView} 是写时复制 + volatile，
 *       读路径不加锁，多一个线程来读也不会排队；</li>
 *   <li>{@link #request} 的发送**不在主线程**：扔进本类自己的单线程后台，主线程只写一个时间戳。
 *       这样即使一次请求刚好撞上网络卡顿，也不会卡住点击的那一帧。</li>
 * </ul>
 */
public final class DeletedMirror {

    /** 两次主动请求的最小间隔（毫秒）：点十行上传不该发十个包（服务端每 10 秒本来也会推）。 */
    private static final long ASK_INTERVAL_MS = 2000L;

    /** 删除账本镜像与主动请求节流：换服 / 断线时一起作废。 */
    private static final class State {
        final DeletedView view = new DeletedView();
        final Object lock = new Object();
        long lastAskMs = Long.MIN_VALUE;
    }

    private static final State STATE = new State();

    /** 请求发送的后台线程：一条就够（请求本身没有返回值，顺序也不重要）。 */
    private static final ExecutorService ASKER = Threads.single("explainstone-deleted-ask");

    private DeletedMirror() {
    }

    /** 收一份账本（整份替换）。 */
    public static void accept(int version, List<TrackId> ids) {
        if (!ClientSession.isKnown()) {
            // 还没握手：这份包可能是上一台服务器的迟到包（换服时 DeletedMirror 已 reset）
            return;
        }
        boolean changed = STATE.view.apply(version, ids);
        // 删除镜像每来一份都校准本地音频索引的当前服结论（命中记 deleted，不再命中回 unsent）；
        // local 作用域由 LocalMusicIndex 忽略 deleted，绝不写入
        LocalMusicIndex.onDeletedMirror(ids);
        if (changed) {
            // 字段名一律 ASCII（附录 C.34）：latest.log 是平台编码，中文 grep 不到
            Log.info("deleted list version=" + version + " ids=" + STATE.view.size() + " (client)");
        }
    }

    /**
     * **乐观更新**：玩家确认「传回去」时当场抹掉这一条（不等服务端下一份账本）。
     *
     * <p>只在确认那一刻调；自动上传、取消、超时都不该抹。
     *
     * @return 原来确实有这一条才 true（日志据此决定要不要打一行）
     */
    public static boolean forget(TrackId id) {
        if (id == null) {
            return false;
        }
        boolean removed = STATE.view.forget(id);
        if (removed) {
            Log.info("deleted forget id=" + id.shortHex() + " ids=" + STATE.view.size()
                + " (optimistic, client)");
        }
        return removed;
    }

    /** 这份内容服务端删过吗（按哈希，名字不参与）。 */
    public static boolean contains(TrackId id) {
        return STATE.view.contains(id);
    }

    /** 手上这份有几条；界面/排障用。 */
    public static int size() {
        return STATE.view.size();
    }

    /** 手上这份的版本；-1 = 还没收到过（与"空账本"不同）。 */
    public static int version() {
        return STATE.view.version();
    }

    /**
     * 让服务端再给一份账本。
     *
     * @param force {@code true} = 绕过节流（重扫、刚点上传这种"现在就要"）；
     *              {@code false} = 2 秒内已经问过就不再问
     */
    public static void request(boolean force) {
        if (!ClientSession.isKnown()) {
            // 还没握手：id 28 是 C→S，服务端只在主线程处理，但"进服之前"发也没人接
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (STATE.lock) {
            if (!force && STATE.lastAskMs != Long.MIN_VALUE && now - STATE.lastAskMs < ASK_INTERVAL_MS) {
                return;
            }
            STATE.lastAskMs = now;
        }
        try {
            ClientThreads.execute(ASKER, () -> {
                try {
                    ModNetwork.sendToServer(new PacketDeletedRequest());
                } catch (RuntimeException e) {
                    // 断线那一瞬没有连接：静默即可，下一次进服会重新要
                    Log.debug("deleted ask failed: " + e);
                }
            });
        } catch (RejectedExecutionException e) {
            // 关停中：不值得为一次请求报错
        }
    }

    /** 换服 / 断线：整份作废（A 服删过不代表 B 服删过）。 */
    public static void reset() {
        STATE.view.reset();
        synchronized (STATE.lock) {
            STATE.lastAskMs = Long.MIN_VALUE;
        }
    }
}
