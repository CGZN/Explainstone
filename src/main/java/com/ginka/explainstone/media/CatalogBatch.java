package com.ginka.explainstone.media;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 把一整个音频文件列表切成若干批（列表分批的协议侧算术）。纯函数，不引用 netty / Minecraft。
 *
 * <p><b>为什么必须有这一步</b>：一包塞几百条会让一次广播变成几百 KB 的突发流量，客户端还要
 * 一次性反序列化；而 1.12.2 的帧一旦超过上限是**整帧丢弃**、不报错，表现是"客户端列表少了
 * 一截"。按预算切小、由客户端按 {@code offset} 拼回去，丢哪批就重来哪批而不是整份作废。
 * 切分规则因此必须能单测（首尾相接、不重不漏、每批至少一条）。
 *
 * <p><b>两条不变量</b>（测试就盯着这两条）：
 * <ol>
 *   <li>所有批次首尾相接、不重不漏，合起来正好是 {@code [0, count)}；</li>
 *   <li>每批至少含一条——即使单条就超预算也必须单独发出去，**绝不能因为装不下而丢**。</li>
 * </ol>
 */
public final class CatalogBatch {

    private CatalogBatch() {
    }

    /**
     * @param costs        每条在包里的字节开销，按发送顺序
     * @param maxPayload   单包载荷预算（字节）
     * @param maxPerPacket 单包条目数上限（防超长包）
     * @return 每批的 `{offset, end}`（end 不含）；空输入返回空表，由调用方单独发"空列表"
     */
    public static List<int[]> plan(long[] costs, long maxPayload, int maxPerPacket) {
        if (costs == null || costs.length == 0) {
            return Collections.emptyList();
        }
        long limit = maxPayload <= 0L ? Long.MAX_VALUE : maxPayload;
        int perPacket = maxPerPacket <= 0 ? Integer.MAX_VALUE : maxPerPacket;
        List<int[]> batches = new ArrayList<int[]>();
        int offset = 0;
        while (offset < costs.length) {
            long budget = 0L;
            int end = offset;
            while (end < costs.length && end - offset < perPacket) {
                long cost = Math.max(0L, costs[end]);
                if (end > offset && budget + cost > limit) {
                    break;
                }
                budget += cost;
                end++;
            }
            batches.add(new int[] {offset, end});
            offset = end;
        }
        return batches;
    }
}
