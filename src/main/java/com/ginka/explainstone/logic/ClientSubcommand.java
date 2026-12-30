package com.ginka.explainstone.logic;

import java.util.ArrayList;
import java.util.List;

/**
 * 客户端 {@code /explainstone} 的子命令名表：**名字与别名只在这里定义一次**。
 *
 * <p>原来名字有两份：{@code CommandExplainstone.execute} 里的一串 {@code switch case}，
 * 与 {@code getTabCompletions} 里手写的 {@code Arrays.asList("target", "list", …)}。
 * 加一条命令时最容易忘的就是补全——表现是"命令能敲、Tab 补不出来"，而那要等玩家来抱怨。
 *
 * <p>这张表也顺手把三对别名收成一处：
 * <ul>
 *   <li>{@code del} / {@code remove}——"从列表里去掉一首"；</li>
 *   <li>{@code none} / {@code clear}——"全不选"；</li>
 *   <li>{@code server} / {@code admin}——管理动作（{@code /es server whoami}）。</li>
 * </ul>
 *
 * <p><b>只存名字</b>：执行仍在 {@code client.CommandExplainstone}（它认识玩家与世界）。
 * 这里放 {@code logic/} 是为了能被单测——一条命令最要紧的就是"敲下去能被认出来"。
 */
public enum ClientSubcommand {

    TARGET("target"),
    LIST("list"),
    ADD("add"),
    DEL("del", "remove"),
    NONE("none", "clear"),
    SHOW("show"),
    PLAY("play"),
    PAUSE("pause"),
    STOP("stop"),
    VOL("vol"),
    RANGE("range"),
    MODE("mode"),
    STATUS("status"),
    QUERY("query"),
    NEAR("near"),
    UPLOAD("upload"),
    FETCH("fetch"),
    RELOAD("reload"),
    ADOPTCACHE("adoptcache"),
    SERVER("server", "admin");

    private final String name;
    private final String[] aliases;

    ClientSubcommand(String name, String... aliases) {
        this.name = name;
        this.aliases = aliases;
    }

    /** 命令里敲的主名（英文、小写，**不要翻译**）。 */
    public String id() {
        return name;
    }

    /**
     * 按玩家敲的词找子命令；认不出返回 {@code null}（调用方据此回用法，不要静默当成功）。
     *
     * <p>大小写不敏感：{@code /es List} 也该是列表。
     */
    public static ClientSubcommand of(String raw) {
        if (raw == null) {
            return null;
        }
        for (ClientSubcommand sub : values()) {
            if (sub.name.equalsIgnoreCase(raw)) {
                return sub;
            }
            for (String alias : sub.aliases) {
                if (alias.equalsIgnoreCase(raw)) {
                    return sub;
                }
            }
        }
        return null;
    }

    /**
     * 补全用：**只给主名，不给别名**。
     *
     * <p>别名敲过一次就记得，列进 Tab 环只会让循环变长；补全的意义是"提示有哪些命令"，
     * 不是"列出所有写法"。
     */
    public static List<String> names() {
        List<String> out = new ArrayList<String>();
        for (ClientSubcommand sub : values()) {
            out.add(sub.name);
        }
        return out;
    }
}
