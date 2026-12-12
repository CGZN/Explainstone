package com.ginka.explainstone.logic;

import java.io.File;

import com.ginka.explainstone.media.TrackId;

/**
 * **本设备曲库的取文件规则**：按内容 id 找一份能播的字节。
 *
 * <p>两档，顺序固定：
 * <ol>
 *   <li>{@code cache/<sha1>.ogg}——从别的服取回来的那份（多人主路径；落地前校验过 sha1）；</li>
 *   <li>{@code store/<sha1>.ogg}——内容实体库。**单人存档里两端共用同一个 {@code config/}**，
 *       这就是服务端维护的那份实体：客户端直读，不再往 {@code cache/} 抄第二份。</li>
 * </ol>
 *
 * <p><b>投放口 {@code music/} 不在这条路上</b>：那里面是**名字**，不是内容身份。按名字播等于
 * "磁盘上那份是什么就播什么"——同名换了内容就播错，而且不会自愈；反过来原件删了、{@code store/}
 * 里明明还有，却要重新取一遍。名字只用于发现与登记，播放一律按 id。
 *
 * <p>判"有"只要"存在且非空"：两个目录里的文件名就是内容哈希，落地时已经校验过；
 * 每次播放都重算 sha1 是不可接受的（一首 30 MB 的歌能把一帧卡住）。
 */
public final class LibraryFiles {

    private LibraryFiles() {
    }

    /** 曲库文件名：{@code <sha1>.ogg}（两个目录同一规矩）。目录或 id 为空返回 null。 */
    public static File child(File dir, TrackId id) {
        if (dir == null || id == null) {
            return null;
        }
        return new File(dir, id.hex() + ".ogg");
    }

    /**
     * 找一个能播的文件：缓存（取回来的副本）优先，其次内容实体；都没有返回 null。
     *
     * <p>为什么缓存优先：多人下它是**按 id 校验过**的副本，而 {@code store/} 在同一台机器上
     * 可能是单人存档的实体库（客户端只读、不该替它做体检）。单人下 {@code cache/} 通常是空的，
     * 自然落到 {@code store/}。
     */
    public static File resolve(File cacheDir, File storeDir, TrackId id) {
        if (id == null) {
            return null;
        }
        File cached = child(cacheDir, id);
        if (usable(cached)) {
            return cached;
        }
        File entity = child(storeDir, id);
        if (usable(entity)) {
            return entity;
        }
        return null;
    }

    /** 能播的最小条件：存在且非空（见类注释）。 */
    private static boolean usable(File file) {
        return file != null && file.isFile() && file.length() > 0L;
    }
}
