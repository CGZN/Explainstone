package com.ginka.explainstone.client;

import java.io.File;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import com.ginka.explainstone.client.gui.GuiText;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * 「全部缓存」：把服务端列表里的每一首都弄成本设备上**校验过**的一份。
 *
 * <p>三步，按顺序走：
 * <ol>
 *   <li><b>先补缺</b>：本设备没有文件的曲目，逐个 {@link FileFetcher#request}（一次只推一首——
 *       {@code FileFetcher} 只有一个下载槽，自己跟自己抢会互相把对方判超时）；</li>
 *   <li><b>再体检**：队列里的每一首都要过一遍 {@link CacheVerifier#audit}——算 sha1 比 id，
 *       对不上就删掉重下。已经在 {@code cache/} 里的文件靠这一步找出来，坏的重下；</li>
 *   <li><b>新下载的也体检**：{@code FileFetcher} 本来就边收边算摘要（决策 AH），这里再加一道
 *       完整校验；同一首最多试 {@link #MAX_ATTEMPTS} 次——服务端那份本身就坏时，
 *       无限重试只是空转。</li>
 * </ol>
 *
 * <p><b>为什么不校验 {@code music/} 里的文件</b>：那是玩家自己放进来的，文件名不是 sha1，
 * 没有"应该是哪份内容"可比对。
 *
 * <p>线程：全部在客户端主线程（{@link FileFetcher} 与 {@link CacheVerifier} 的回调都切回来了）。
 */
@SideOnly(Side.CLIENT)
public final class CacheAll {

    /** 同一首最多尝试几次（下载 / 重下都算一次）。 */
    private static final int MAX_ATTEMPTS = 3;
    /** 下载卡住多久算失败（tick）：30 秒没有任何进度就换下一首。 */
    private static final int DOWNLOAD_STALL_TICKS = 20 * 30;
    /** 校验卡住多久算失败（tick）：10 秒（正常一首 30MB 约 0.2 秒）。 */
    private static final int VERIFY_TIMEOUT_TICKS = 20 * 10;

    /** 待下载（本设备没有文件）。 */
    private static final Deque<String> TO_DOWNLOAD = new ArrayDeque<String>();
    /** 待体检（本设备有文件，出处未知是否对得上）。 */
    private static final Deque<String> TO_VERIFY = new ArrayDeque<String>();
    /** 每首试过几次。 */
    private static final Map<String, Integer> ATTEMPTS = new HashMap<String, Integer>();
    /** 已经成功下载过的（同一首重下不重复计数）。 */
    private static final Set<String> DOWNLOADED = new HashSet<String>();

    private static boolean active;
    /** 正在处理的那一首；{@code null} 表示空闲。 */
    private static String current;
    /** 当前阶段是在等校验（true）还是等下载（false）。 */
    private static boolean verifying;
    private static long stageStart;
    private static long lastPercent;
    private static long now;

    private static int downloaded;
    private static int verifiedCount;
    private static int failed;

    private CacheAll() {
    }

    public static boolean isActive() {
        return active;
    }

    /**
     * 开始（已经在跑时等价于重扫一遍）。重复调用无害：队列重建，已确认过的文件直接跳过。
     */
    public static void start() {
        if (!ClientCatalog.isKnown()) {
            chat("gui.explainstone.cache_all.not_ready");
            return;
        }
        reset();
        active = true;
        stageStart = now;

        for (String name : ClientCatalog.names()) {
            TrackId id = ClientCatalog.idOf(name);
            if (id == null) {
                continue;
            }
            File file = TrackLibrary.fileOf(name);
            if (file == null) {
                TO_DOWNLOAD.add(name);
            } else if (isInCache(file)) {
                TO_VERIFY.add(name);
            }
        }
        if (TO_DOWNLOAD.isEmpty() && TO_VERIFY.isEmpty()) {
            finish();
            return;
        }
        chat("gui.explainstone.cache_all.started", TO_DOWNLOAD.size(), TO_VERIFY.size());
    }

    /** 客户端每 tick 调一次。 */
    public static void tick() {
        now++;
        if (!active) {
            return;
        }
        if (Minecraft.getMinecraft().world == null || Minecraft.getMinecraft().player == null) {
            // 断线/换世界：这张队列已经没有意义，静默结束（重连后玩家可以再点一次）
            reset();
            return;
        }
        if (current != null) {
            advance();
            if (current != null) {
                return;
            }
        }
        if (!TO_DOWNLOAD.isEmpty()) {
            if (FileFetcher.isBusy()) {
                return;
            }
            beginDownload(TO_DOWNLOAD.poll());
            return;
        }
        if (!TO_VERIFY.isEmpty()) {
            if (FileFetcher.isBusy()) {
                // 有重下在跑：先让它跑完，否则校验的是马上要被替换的文件
                return;
            }
            beginVerify(TO_VERIFY.poll());
            return;
        }
        finish();
    }

    /** 推进一步：下载等文件出现，校验等回调（回调里会清 {@link #current}）。 */
    private static void advance() {
        if (verifying) {
            if (now - stageStart > VERIFY_TIMEOUT_TICKS) {
                // 真卡住了（读盘/线程异常）：这一首既不算成功也不算失败，重排一次；
                // 不能只 failed++ 就把名字丢掉：那样统计上是"失败"，实际是"没做"。
                Log.warn("全部缓存：校验超时 name=" + current);
                String stalled = current;
                current = null;
                verifying = false;
                retryOrFail(stalled);
            }
            return;
        }
        if (TrackLibrary.fileOf(current) != null) {
            if (DOWNLOADED.add(current)) {
                downloaded++;
            }
            // 新下载的也要体检（类注释第 3 条）
            TO_VERIFY.add(current);
            current = null;
            return;
        }
        long percent = FileFetcher.progressPercent(current);
        if (percent != lastPercent) {
            lastPercent = percent;
            stageStart = now;
            return;
        }
        if (now - stageStart > DOWNLOAD_STALL_TICKS) {
            Log.warn("全部缓存：下载卡住 name=" + current);
            String name = current;
            current = null;
            retryOrFail(name);
        }
    }

    private static void beginDownload(String name) {
        if (name == null) {
            return;
        }
        FileFetcher.request(name);
        if (!FileFetcher.isActive(name)) {
            // 服务端没有 / 名字解析不出 id / 还在"服务端没有"的冷却里：这一首这一轮就算了
            Log.debug("全部缓存：要不到 name=" + name);
            retryOrFail(name);
            return;
        }
        current = name;
        verifying = false;
        lastPercent = -1L;
        stageStart = now;
    }

    private static void beginVerify(String name) {
        if (name == null) {
            return;
        }
        File file = TrackLibrary.fileOf(name);
        if (file == null || !file.exists()) {
            // 校验前发现文件没了（刚被删 / 重下没完成）：退回下载队列
            TO_DOWNLOAD.add(name);
            return;
        }
        if (!isInCache(file)) {
            // 本地 music/ 里的原件：不校验
            return;
        }
        current = name;
        verifying = true;
        stageStart = now;
        CacheVerifier.audit(name, file, new CacheVerifier.Result() {
            @Override
            public void onVerified(boolean ok) {
                onAudited(ok);
            }

            @Override
            public void onUnreadable(String reason) {
                skipUnreadable(name, reason);
            }
        });
    }

    /** 一次体检的结果（主线程）。 */
    private static void onAudited(boolean ok) {
        String name = current;
        current = null;
        verifying = false;
        if (name == null) {
            return;
        }
        if (ok) {
            verifiedCount++;
            return;
        }
        // 对不上：CacheVerifier 已经删了文件并触发重下；排队等它下完再验一次
        retryOrFail(name);
    }

    /**
     * 读不了这一份（被占用 / 权限 / 刚被别处改写）：**不当作失败，也不重下**。
     *
     * <p>原来它走 {@link #retryOrFail}：文件还在、内容也未必坏，可三次之后就被记成"放弃"，
     * 玩家什么都没坏——只是杀软恰好在扫那个文件。
     */
    private static void skipUnreadable(String name, String reason) {
        current = null;
        verifying = false;
        if (name != null) {
            Log.warn("全部缓存：读不了，跳过 name=" + name + "（" + reason + "）");
        }
    }

    /** 还能再试就排回下载队列，否则记失败。 */
    private static void retryOrFail(String name) {
        if (name == null) {
            return;
        }
        int used = attempts(name) + 1;
        ATTEMPTS.put(name, Integer.valueOf(used));
        if (used >= MAX_ATTEMPTS) {
            failed++;
            Log.warn("全部缓存：放弃 name=" + name + "（已试 " + used + " 次）");
            return;
        }
        TO_DOWNLOAD.add(name);
    }

    private static int attempts(String name) {
        Integer value = ATTEMPTS.get(name);
        return value == null ? 0 : value.intValue();
    }

    private static boolean isInCache(File file) {
        File cacheDir = TrackLibrary.cacheDir();
        File parent = file.getParentFile();
        return cacheDir != null && parent != null && parent.equals(cacheDir);
    }

    private static void finish() {
        active = false;
        current = null;
        verifying = false;
        chat("gui.explainstone.cache_all.done", downloaded, verifiedCount, failed);
    }

    private static void chat(String key, Object... args) {
        EntityPlayer player = Minecraft.getMinecraft().player;
        if (player != null) {
            // 这几条走聊天，不经过界面的 setStatus；键仍按单 / 多人分叉，口径与界面一致
            player.sendMessage(new TextComponentTranslation(GuiText.key(key), args));
        }
    }

    /** 断线 / 换世界 / `/es reload` 时作废（不清 {@code cache/}，只是不再推进）。 */
    public static void reset() {
        active = false;
        current = null;
        verifying = false;
        TO_DOWNLOAD.clear();
        TO_VERIFY.clear();
        ATTEMPTS.clear();
        DOWNLOADED.clear();
        downloaded = 0;
        verifiedCount = 0;
        failed = 0;
    }
}
