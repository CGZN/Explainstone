package com.ginka.explainstone.server.command;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import com.ginka.explainstone.logic.AdminAction;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.server.AdminService;
import com.ginka.explainstone.server.CatalogStore;

import net.minecraft.command.CommandException;
import net.minecraft.command.ICommand;
import net.minecraft.command.ICommandSender;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;

/**
 * 服务端的 {@code /explainstone}：给**控制台、RCON、命令方块**用的管理入口。
 *
 * <p><b>为什么装了模组的玩家用不到它</b>：客户端也注册了同名命令，聊天栏里的 {@code /explainstone}
 * 会先被客户端拦住（{@code ClientCommandHandler}），根本不会发到服务端。玩家侧走
 * {@code /es server …}，由 {@code PacketAdminAction} 送到同一个 {@link AdminService}。两条入口
 * **共用裁决与执行**，这里只负责把参数翻译成动作。
 *
 * <p>权限不在本类判：{@link AdminService} 把动作词翻成动作，再按它自己的门槛问
 * {@code ICommandSender.canUseCommand}，
 * 控制台恒为 4 级、命令方块按它自己的等级。所以 {@link #checkPermission} 一律返回 true——真正的
 * 拦截在动作层，"命令可见但执行被拒"比"命令直接消失"更容易让服主看懂发生了什么。
 */
public class CommandExplainstoneServer implements ICommand {

    private static final String USAGE =
        "/explainstone <whoami|usage|purge|rescan|adopt|del <name|sha1>>";

    @Override
    public String getName() {
        return "explainstone";
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return USAGE;
    }

    @Override
    public List<String> getAliases() {
        return Collections.singletonList("es");
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args)
        throws CommandException {
        int index = 0;
        // 允许 `/explainstone server purge`：与玩家侧的写法一致，省得同一件事记两种语法
        if (args.length > 0 && ("server".equalsIgnoreCase(args[0])
            || "admin".equalsIgnoreCase(args[0]))) {
            index = 1;
        }
        if (args.length <= index) {
            sender.sendMessage(new TextComponentString(USAGE));
            return;
        }
        // 动作名之后的词**拼成一个参数**：曲目名里可以有空格（`TrackNames` 只挡路径分隔符与控制字符），
        // 按空格拆开会把 `my song.ogg` 截成 `my`，于是 delete 永远说"列表里没有这首"
        String rest = args.length > index + 1
            ? String.join(" ", Arrays.copyOfRange(args, index + 1, args.length))
            : "";
        AdminService.run(sender, args[index], rest.isEmpty() ? new String[0] : new String[]{rest});
    }

    @Override
    public boolean checkPermission(MinecraftServer server, ICommandSender sender) {
        return true;
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender,
                                          String[] args, BlockPos pos) {
        if (args.length == 1) {
            // 动作名与枚举共用一张表（原来这里手写一份、第二层再手写另一份，两边已经漂过：
            // 第一层缺 admin、第二层多 delete）。这里只额外补两个"入口词"。
            List<String> out = new ArrayList<String>(AdminAction.completions());
            out.add("server");
            out.add("admin");
            return out;
        }
        int actionIndex = 0;
        String first = args[0].toLowerCase(Locale.ROOT);
        if ("server".equals(first) || "admin".equals(first)) {
            actionIndex = 1;
        }
        if (args.length == actionIndex + 1) {
            return AdminAction.completions();
        }
        // delete 的下一个词是曲目名：给出列表里的名字（服务端才是权威，这里只是省打字）
        if (args.length == actionIndex + 2 && isDelete(args[actionIndex])) {
            List<String> names = new ArrayList<String>();
            for (TrackEntry entry : CatalogStore.entries()) {
                names.add(entry.name());
            }
            Collections.sort(names, String.CASE_INSENSITIVE_ORDER);
            return names;
        }
        return Collections.emptyList();
    }

    @Override
    public boolean isUsernameIndex(String[] args, int index) {
        return false;
    }

    /** {@code del} 与 {@code delete} 是同一个动作（{@link com.ginka.explainstone.logic.AdminAction#byId} 也这么认）。 */
    private static boolean isDelete(String word) {
        return "delete".equalsIgnoreCase(word) || "del".equalsIgnoreCase(word);
    }

    @Override
    public int compareTo(ICommand other) {
        return getName().compareTo(other.getName());
    }
}
