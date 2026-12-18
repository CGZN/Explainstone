package com.ginka.explainstone.client;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;

import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 客户端后台作业的统一调度口子与"回主线程投递"入口。
 *
 * <p>此前 {@code FileFetcher} / {@code PlaybackDriver} / {@code Uploader} 各自新开静态单线程池、
 * 各自写回主线程逻辑：{@code Minecraft} 实例为空时任务被静默丢掉（上传哈希回调连判空都没有）。
 * 收在这里之后：
 * <ul>
 *   <li>{@link #postToMain(Runnable)} 是唯一入口：能调度就交给 {@code Minecraft.addScheduledTask}；
 *       实例为空时先排进 {@link #PENDING_MAIN}，等实例恢复后由 {@link #flushPending()} 按原顺序补投
 *       （不静默丢任务；队列有上界，超出时记一行 WARN 再丢弃最旧的）；</li>
 *   <li>{@link #execute(ExecutorService, Runnable)} 是任务提交口子：默认交给各自线程池，单测可经
 *       {@code setSchedulerForTest} 换成手动队列 / 立即执行，不必靠真实线程与轮询 wait；</li>
 *   <li>{@link #reset()} 在换服 / 回主菜单时清掉 {@link #PENDING_MAIN} 里尚未投出的旧世界回调（由 {@code ClientSetup} 的 tick 调用；已交给 {@code Minecraft.addScheduledTask} 的任务清不到，见附录 G.9）。</li>
 * </ul>
 */
@SideOnly(Side.CLIENT)
public final class ClientThreads {

    /** 后台任务提交口子（单测注入）：默认 {@code null} = 直接交给传入的线程池。 */
    interface Scheduler {
        void execute(ExecutorService fallback, Runnable task);
    }

    /** 主线程投递口子（单测注入）：返回是否真的投出去了；{@code false} = 暂时投不了、先排队。 */
    interface MainPoster {
        boolean post(Runnable task);
    }

    /** 排队中的主线程任务上限：防止 Minecraft 实例长期为空时无限增长。 */
    static final int MAX_PENDING_MAIN = 256;

    private static final Object POST_LOCK = new Object();

    private static final Queue<Runnable> PENDING_MAIN = new ConcurrentLinkedQueue<Runnable>();

    private static volatile Scheduler scheduler;
    private static volatile MainPoster mainPoster;

    private static final MainPoster DEFAULT_POSTER = new MainPoster() {
        @Override
        public boolean post(Runnable task) {
            Minecraft minecraft = Minecraft.getMinecraft();
            if (minecraft == null) {
                return false;
            }
            minecraft.addScheduledTask(task);
            return true;
        }
    };

    private ClientThreads() {
    }

    static void setSchedulerForTest(Scheduler value) {
        scheduler = value;
    }

    static void setMainPosterForTest(MainPoster value) {
        mainPoster = value;
    }

    /** 单测清理：恢复真实线程池 / 真实主线程投递并清空排队任务。 */
    static void clearForTest() {
        scheduler = null;
        mainPoster = null;
        PENDING_MAIN.clear();
    }

    /** 提交一个后台任务：单测可经注入的 {@link Scheduler} 接管（同步执行 / 手动队列）。 */
    static void execute(ExecutorService fallback, Runnable task) {
        Scheduler hook = scheduler;
        if (hook != null) {
            hook.execute(fallback, task);
        } else {
            fallback.execute(task);
        }
    }

    /**
     * 把任务投回客户端主线程。
     *
     * <p>先在锁内把此前排队的任务按原顺序补投，再投新任务；仍然投不出去就排进
     * {@link #PENDING_MAIN}（不静默丢），等 {@link #flushPending()} 或下一次投递再补。
     */
    static void postToMain(Runnable task) {
        if (task == null) {
            return;
        }
        synchronized (POST_LOCK) {
            MainPoster poster = mainPoster != null ? mainPoster : DEFAULT_POSTER;
            drain(poster);
            if (!PENDING_MAIN.isEmpty()) {
                PENDING_MAIN.add(task);
                trimOverflow();
                return;
            }
            if (!poster.post(task)) {
                PENDING_MAIN.add(task);
                trimOverflow();
            }
        }
    }

    /** 客户端每 tick 调一次（{@code ClientSetup}）：Minecraft 实例可用时把排队的任务按顺序投出去。 */
    public static void flushPending() {
        synchronized (POST_LOCK) {
            drain(mainPoster != null ? mainPoster : DEFAULT_POSTER);
        }
    }

    private static void drain(MainPoster poster) {
        while (!PENDING_MAIN.isEmpty()) {
            Runnable head = PENDING_MAIN.peek();
            if (head == null) {
                PENDING_MAIN.poll();
                continue;
            }
            if (!poster.post(head)) {
                return;
            }
            PENDING_MAIN.poll();
        }
    }

    private static void trimOverflow() {
        while (PENDING_MAIN.size() > MAX_PENDING_MAIN) {
            PENDING_MAIN.poll();
            Log.warn("client main queue overflow: dropped oldest task (max=" + MAX_PENDING_MAIN + ")");
        }
    }

    /** 换服 / 回主菜单：清掉 {@link #PENDING_MAIN} 里尚未投出的旧世界回调（已交给 Minecraft 调度或正在执行的不清）。 */
    public static void reset() {
        synchronized (POST_LOCK) {
            int dropped = PENDING_MAIN.size();
            PENDING_MAIN.clear();
            if (dropped > 0) {
                Log.debug("client main queue cleared on session reset dropped=" + dropped);
            }
        }
    }

    /** 当前排队中的主线程任务数（单测断言用）。 */
    static int pendingMainCount() {
        return PENDING_MAIN.size();
    }
}
