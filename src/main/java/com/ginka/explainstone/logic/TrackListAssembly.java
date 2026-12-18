package com.ginka.explainstone.logic;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 分批到达的曲目名单怎么拼（纯逻辑，不碰 netty / Minecraft，单测直接覆盖）。
 *
 * <p>规则只有一条：**{@code offset} 必须正好接在已收到的尾部**。线上是 UDP 式的"可能丢、
 * 可能乱序"的世界——拼不上就整份作废、从头再要，不能"能塞就塞"：一份错位的名单会让
 * 当前曲目指向错的歌，比没有名单难查得多。
 *
 * <p>为什么单独成类：{@code ClientSpeakerCache} 在客户端、依赖世界与渲染，测试跑不起来；
 * 而"拼装"这件事本身一点也不需要 Minecraft。
 */
public final class TrackListAssembly {

    /** 一批的结果。 */
    public static final class Result {
        private final boolean accepted;
        private final boolean complete;
        private final List<String> names;

        private Result(boolean accepted, boolean complete, List<String> names) {
            this.accepted = accepted;
            this.complete = complete;
            this.names = names;
        }

        /** false 表示这一批拼不上（offset 错位 / 越过 total / 名字非法），调用方应清空重拉。 */
        public boolean accepted() {
            return accepted;
        }

        /** 已经收满 {@code total} 条，可以拿去用了。 */
        public boolean complete() {
            return complete;
        }

        /** 拼装后（或拒绝时原样）的名单；不接受时就是传进来那份。 */
        public List<String> names() {
            return names;
        }
    }

    private TrackListAssembly() {
    }

    /**
     * 接收一批。
     *
     * @param total   服务端说这份名单一共几条
     * @param offset  这一批的起点
     * @param batch   这一批的名字
     * @param already 已经收到的部分（调用方持有）
     */
    public static Result accept(int total, int offset, List<String> batch, List<String> already) {
        List<String> base = already == null ? Collections.<String>emptyList() : already;
        // total / 累计条数 / 名字长度 / 累计字节都必须有硬上限：线上来的 total 可能是 Integer.MAX_VALUE
        if (batch == null || total < 0 || total > TrackListLimits.MAX_TRACKS
            || offset < 0 || offset > total || offset != base.size()
            || base.size() > TrackListLimits.MAX_TRACKS
            || batch.size() > total - offset) {
            return new Result(false, false, base);
        }
        int nameBytes = 0;
        for (String existing : base) {
            if (existing == null || existing.length() > TrackNames.MAX_LENGTH
                || TrackNames.sanitize(existing) == null) {
                return new Result(false, false, base);
            }
            nameBytes += utf8Length(existing);
            if (nameBytes > TrackListLimits.MAX_LIST_BYTES) {
                return new Result(false, false, base);
            }
        }
        for (String name : batch) {
            // 服务端上传路径与读盘路径都校验过，但线上来的东西不能当可信：
            // 一个带分隔符/控制字符的名字进了界面，轻则显示错乱，重则被拼进路径
            if (name == null || name.length() > TrackNames.MAX_LENGTH
                || TrackNames.sanitize(name) == null
                || utf8Length(name) > TrackNames.MAX_UTF8_BYTES) {
                return new Result(false, false, base);
            }
            nameBytes += utf8Length(name);
            if (nameBytes > TrackListLimits.MAX_LIST_BYTES) {
                return new Result(false, false, base);
            }
        }
        List<String> merged = new ArrayList<String>(base.size() + batch.size());
        merged.addAll(base);
        merged.addAll(batch);
        return new Result(true, merged.size() >= total, merged);
    }

    private static int utf8Length(String name) {
        return name.getBytes(StandardCharsets.UTF_8).length;
    }
}
