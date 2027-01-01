package com.ginka.explainstone.client;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.client.gui.GuiText;
import com.ginka.explainstone.net.ModNetwork;
import com.ginka.explainstone.net.PacketUploadQuery;
import com.ginka.explainstone.util.Log;

import net.minecraft.client.Minecraft;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.util.text.event.ClickEvent;

/**
 * 客户端上传的确认与删除提示流转：删除账本命中后的"先问再传"、确认队列队头与超时、
 * 问服务端收不收、命令通道的可点确认提示。
 *
 * <p>任务与确认队列仍住在 {@link Uploader.State}（{@code Uploader.STATE}）；
 * 取消 / 摘表 / 关句柄分别委托回 {@link Uploader} 与 {@link UploadQueue}，状态不复制。
 */
final class UploadConfirm {

    private UploadConfirm() {
    }

    /**
     * 确认框**真的弹出来了**（{@code ClientSetup} 在 {@code displayGuiScreen} 之前调）。
     *
     * <p>超时要从"上屏"那一刻算：队头可能已经等了一会儿（玩家开着背包 / 聊天，界面没弹），
     * 那段时间不该算进 60 秒——否则框还没出现就先被判超时了。因此同时把
     * {@link Uploader.Job#confirmShown} 置真；在它置真之前 {@link Uploader#tick()} 不判超时。
     */
    static void markConfirmShown() {
        Uploader.Job pending = Uploader.STATE.confirmQueue.peekFirst();
        if (pending != null) {
            pending.confirmShown = true;
            pending.lastTick = Uploader.STATE.tick;
        }
    }

    /** 把下一首（如果有）作为新的队头：它还没上屏，超时从现在起不生效，等弹框时重新计。 */
    static void armConfirmHead() {
        Uploader.Job next = Uploader.STATE.confirmQueue.peekFirst();
        if (next != null) {
            next.confirmShown = false;
            next.lastTick = Uploader.STATE.tick;
        }
    }

    /**
     * 回答确认框。{@code yes=false} 与超时走同一条路：**不传，队列继续**。
     *
     * <p>{@code token} 必须等于当前队头的任务号：超时 / 被摘 / 已答之后才到的回答
     * **静默丢弃**，不能记到下一首头上（否则玩家晚点一下"否"就把下一首取消了）。
     *
     * <p>回答"传"的那一刻就**乐观抹掉账本那一条**（由 {@link #requestAccept} 做）：服务端收下之后
     * 必定抹掉它，而等下一份推送（最多 10 秒）才更新的话，这段时间里再点同一首还会被问一遍。
     *
     * <p>只有客户端主线程调（对话框按钮 / ESC）。
     */
    static void answerConfirm(int token, boolean yes) {
        Uploader.Job pending = Uploader.STATE.confirmQueue.peekFirst();
        if (pending == null || pending.token != token) {
            return;
        }
        Uploader.STATE.confirmQueue.pollFirst();
        pending.confirmShown = false;
        armConfirmHead();
        if (!UploadQueue.isLive(pending)) {
            return;
        }
        if (yes) {
            pending.confirmed = true;
            pending.phase = UploadPhases.READY;
            // **点完「传回去」就抹**：队里那首也一样，不等轮到它发片（需求就是"点了就删"）
            UploadQueue.forgetDeleted(pending);
            // 排在队里的那首：轮到它时 activate() 会去问服务端；占着通道的那首：现在就问
            if (pending == Uploader.STATE.job) {
                requestAccept(pending);
            }
            return;
        }
        Uploader.cancel(pending, GuiText.format("msg.explainstone.upload.deleted_canceled",
            pending.name));
    }

    /**
     * "服务端删过这首"：**先问，再传**。
     *
     * <p>三条路各有各的问法，因为能打断人的方式不同：
     * <ul>
     *   <li>自动上传 → **静默跳过**：不弹框、不写状态行，连一句"已跳过"都不留。
     *       自动通道是"玩家拷了歌就走"的路径，他不在这条消息前面，提示只会变成噪音；
     *       要传回就自己去上传页手动点那一行，那里的提示本来就够。</li>
     *   <li>命令 → 聊天栏给出可点的"确认上传"（玩家正在聊天栏里，答案应该在同一个地方）；</li>
     *   <li>界面 → 弹一个确认框（玩家正看着这一页）。</li>
     * </ul>
     *
     * @param fromServer 服务端回的 {@code NEED_CONFIRM}（本地镜像过期了）；文案不同，但处理相同
     */
    static void askConfirm(Uploader.Job fresh, boolean fromServer) {
        if (!UploadQueue.isLive(fresh)) {
            return;
        }
        if (fresh.auto) {
            // 自动通道不替玩家做"复活"的决定（决策 AV），也不通知任何人：只留一行日志
            Uploader.cancelSilently(fresh, "deleted-auto");
            return;
        }
        if (!fresh.quiet) {
            // 命令通道：聊天栏给一条带按钮的话，然后把这次任务收掉（不占队列、不超时占位）
            replyDeletedPrompt(fresh.name);
            Uploader.detach(fresh);
            Uploader.closeQuietly(fresh);
            Log.info("upload needs confirm name=" + fresh.name
                + " id=" + (fresh.id == null ? "-" : fresh.id.shortHex())
                + " via=chat" + (fromServer ? " server" : ""));
            return;
        }
        // 界面通道：等玩家在确认框里回答（ClientSetup 每 tick 看 confirmName()）。
        // **队里的那首也进这张表**：问的是"你刚点的这首"，与它有没有轮到发片无关
        fresh.phase = UploadPhases.WAIT_CONFIRM;
        fresh.confirmShown = false;
        fresh.lastTick = Uploader.STATE.tick;
        Uploader.STATE.confirmQueue.addLast(fresh);
        Log.info("upload needs confirm name=" + fresh.name
            + " id=" + (fresh.id == null ? "-" : fresh.id.shortHex())
            + " via=dialog" + (fromServer ? " server" : ""));
    }

    /**
     * 问服务端收不收（带"我已确认"标记：服务端据此跳过账本拦截）。
     *
     * <p>玩家确认过的那一首在这里**乐观抹掉客户端账本那条**：服务端收下后必定抹掉它，而等下一份
     * 推送（最多 10 秒）才更新的话，这段时间里再点同一首还会被问一遍。抹早了也不怕——失败时
     * {@link Uploader#fail} 会重新要一份账本，服务端下一版推送也会整份覆盖。
     */
    static void requestAccept(Uploader.Job fresh) {
        if (Uploader.STATE.job != fresh) {
            return;
        }
        // 命令通道（`/es upload … confirm`）与服务端回 NEED_CONFIRM 之后的那条路也在这里抹；
        // 界面确认早已在回答那一刻抹过了（见 answerConfirm），这里再抹一次是幂等的
        UploadQueue.forgetDeleted(fresh);
        fresh.phase = UploadPhases.WAIT_ACCEPT;
        fresh.lastTick = Uploader.STATE.tick;
        ModNetwork.sendToServer(new PacketUploadQuery(fresh.id, fresh.name, fresh.size,
            fresh.confirmed, fresh.token));
        Log.debug("upload query name=" + fresh.name
            + " id=" + (fresh.id == null ? "-" : fresh.id.shortHex())
            + " bytes=" + fresh.size + " confirmed=" + fresh.confirmed
            + " token=" + fresh.token
            + " via=" + (fresh.auto ? "auto" : (fresh.quiet ? "gui" : "cmd")));
    }

    /**
     * 命令通道的确认提示：一句说明 + 一个可点的「确认上传」。
     *
     * <p>可点只在名字里没有空格时给：点击执行的是 `/es upload &lt;名字&gt; confirm`，
     * 名字带空格会被解析成另一个文件名。带空格时不给可点，但补一句可敲写法
     * （AUD-C1-3：带上完整名字与 confirm，玩家不用猜）。
     */
    static void replyDeletedPrompt(String name) {
        Minecraft minecraft = Minecraft.getMinecraft();
        if (minecraft.player == null) {
            return;
        }
        TextComponentString text = new TextComponentString(
            Explainstone.CHAT_PREFIX + GuiText.format("msg.explainstone.upload.deleted_confirm", name));
        if (name.indexOf(' ') < 0) {
            TextComponentString yes = new TextComponentString(
                GuiText.format("msg.explainstone.upload.deleted_confirm_yes"));
            yes.getStyle().setColor(TextFormatting.AQUA);
            yes.getStyle().setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND,
                "/es upload " + name + " confirm"));
            text.appendSibling(new TextComponentString(" "));
            text.appendSibling(yes);
        } else {
            text.appendSibling(new TextComponentString(" "
                + GuiText.format("msg.explainstone.upload.deleted_confirm_hint", name)));
        }
        minecraft.player.sendMessage(text);
    }

    /**
     * 队头的确认超时了吗：只看**已上屏**的队头；超时就把它摘下、让下一首重新计时，并把它返回。
     *
     * <p>摘下来与报文案分开（返回给 {@link Uploader#tick()} 去取消），这样"什么时候算超时"可以脱离
     * 界面文案单测——判据只有 {@link Uploader.Job#confirmShown} 与 {@code tick - lastTick}。
     */
    static Uploader.Job takeTimedOutConfirm() {
        Uploader.Job waiting = Uploader.STATE.confirmQueue.peekFirst();
        if (waiting == null || !waiting.confirmShown
            || Uploader.STATE.tick - waiting.lastTick <= Uploader.CONFIRM_TICKS) {
            return null;
        }
        Uploader.STATE.confirmQueue.pollFirst();
        waiting.confirmShown = false;
        armConfirmHead();
        return waiting;
    }
}
