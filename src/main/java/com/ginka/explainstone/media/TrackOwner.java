package com.ginka.explainstone.media;

/**
 * 一条曲目的**来源记录**：谁上传的、什么时候。
 *
 * <p>为什么需要它：配额按人算（每人 200MB / 50 首），"这个条目是谁的"必须跟着 {@code index.ndjson}
 * 一起过重启，否则重启后所有人又都"没上传过东西"，配额等于不存在。
 *
 * <p>为什么同时存名字与 UUID：**配额按 UUID 统计**（改名不该让额度翻倍），
 * **日志与运维按名字看**（人读 UUID 没意义）。名字只是快照，玩家改名后这里不会跟着变，
 * 所以它只用于展示，不做任何判定。
 *
 * <p>纯数据，不引用 Minecraft。
 */
public final class TrackOwner {

    /** 玩家名（展示用；上传之后可能改过名）。管理员手放的文件为 {@link #NONE}。 */
    public static final String NONE = "";
    /** 本模组不知道来源（投放口扫描登记的老条目）的 UUID。 */
    public static final String NO_UUID = "";

    private final String name;
    private final String uuid;
    private final long addedAt;

    public TrackOwner(String name, String uuid, long addedAt) {
        this.name = name == null ? NONE : name;
        this.uuid = uuid == null ? NO_UUID : uuid;
        this.addedAt = Math.max(0L, addedAt);
    }

    /** 投放口扫描登记的（没有上传者）。 */
    public static TrackOwner untracked() {
        return new TrackOwner(NONE, NO_UUID, 0L);
    }

    public String name() {
        return name;
    }

    public String uuid() {
        return uuid;
    }

    /** 毫秒时间戳；0 = 不知道。 */
    public long addedAt() {
        return addedAt;
    }


    /** 归属判定：只认 UUID——名字会改，UUID 不会。 */
    public boolean belongsTo(String playerUuid) {
        return playerUuid != null && !playerUuid.isEmpty() && playerUuid.equals(uuid);
    }
}
