package com.ginka.explainstone.media;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 客户端把分批到达的条目拼回一整份列表（列表分批接收的状态机）。纯逻辑，不引用 netty / Minecraft。
 *
 * <p>条目类型就是 {@link TrackEntry}（id + 名字 + 体积 + 时长）：线上传的和索引里存的是同一种东西，
 * 不再有"扫描结果"与"曲目"两套模型（协议带 id）。
 *
 * <p><b>为什么要单独成类</b>：这段逻辑的失败是静默的——拼错一个偏移就会得到"少一条"或
 * "重复一条"的列表，界面上看起来只是"少了一首歌"；空列表 {@code total=0} 也很容易被当成畸形包。
 * 所以它独立成类，用单测钉死四种情形：正常拼完、中间丢批、拼到一半换版本、空列表。
 *
 * <p>规则：
 * <ul>
 *   <li>只接受**从 0 开始连续**的批（`offset == 已收条数`）；对不上就整份作废，等调用方重新要；</li>
 *   <li>版本一变，旧数据立刻丢弃——半份旧列表比没有列表更难查；</li>
 *   <li>收满 `total` 条才交给调用方，**绝不返回半份**。</li>
 * </ul>
 */
public final class CatalogAssembler {

    /**
     * 一份目录最多几条：4096 条按每条名字最长 128 字符 + id + 数字字段估算不到 2 MiB，
     * 足以容纳正常曲库，又能在恶意服务端分批灌入时把客户端堆内存封顶（G9-I2）。
     */
    public static final int MAX_ENTRIES = 4096;

    private int version = -1;
    private int total;
    private final List<TrackEntry> entries = new ArrayList<TrackEntry>();

    public void reset() {
        version = -1;
        total = 0;
        entries.clear();
    }

    /** 当前正在拼的版本；-1 = 空闲。 */
    public int version() {
        return version;
    }

    /** 已收条数（排障/日志用）。 */
    public int received() {
        return entries.size();
    }

    /**
     * 收一批。
     *
     * @return 凑齐后的**完整列表**（可能为空列表）；{@code null} = 还没齐，调用方继续等
     */
    public List<TrackEntry> accept(int version, int total, int offset,
                                          List<TrackEntry> batch) {
        if (total < 0) {
            return null;
        }
        if (total > MAX_ENTRIES || offset < 0 || offset > MAX_ENTRIES) {
            // 超限整份作废：清掉正在拼的旧数据，等调用方从 0 重新要
            reset();
            return null;
        }
        if (offset == 0) {
            // **从 0 开始的一批一定是"一份新列表"**：版本、总数、已有条目全部重置。
            // 不重置总数会出这种事：丢批后重新要来的那份 total 变了，
            // 但状态机还记着旧 total，于是永远"差几条"，界面一直是空列表。
            this.version = version;
            this.total = total;
            entries.clear();
        } else if (version != this.version || offset != entries.size()) {
            // 半路对不上（换版本 / 中间丢了一批）：整份作废，等调用方从 0 重新要
            this.version = version;
            this.total = total;
            entries.clear();
            return null;
        }
        if (batch != null) {
            if (batch.size() > MAX_ENTRIES - entries.size()) {
                // 累计条数超限：整份作废，不能让超发批次把列表撑爆
                reset();
                return null;
            }
            entries.addAll(batch);
        }
        // **超发也接受**（{@code batchLargerThanTotalStillCompletes} 钉着这条）：total 是服务端
        // 发这一版时算的，批次按 24KB 预算切，正常不会多给；万一多了几条，按 {@code offset}
        // 拼接的后续批次仍然对得上，代价只是本地名单比 total 长几首——比"整份作废、从头再要"
        // （多等一轮往返、界面空一下）小得多。
        if (entries.size() < this.total) {
            return null;
        }
        List<TrackEntry> complete = Collections.unmodifiableList(
            new ArrayList<TrackEntry>(entries));
        reset();
        return complete;
    }
}
