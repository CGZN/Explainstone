package com.ginka.explainstone.net;


import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.relauncher.Side;

/**
 * 判别器（id）与"这条包归谁处理"的唯一一张表。
 *
 * <p><b>为什么不散在 {@code ModNetwork} 里</b>：注册、入口分派、单测三处都要用到同一份 id。
 * 分三份写，迟早出现"注册用 24、测试用 25"这种只在对端才炸的错。这里一张表：
 * {@code ModNetwork} 照着注册，{@code PacketWireTest} 照着做往返与唯一性检查，
 * 加一条新包忘了登记就会被单测当场抓住。
 *
 * <p><b>id 一旦发布就不许改、不许复用</b>：老 jar 按 id 反序列化，改了等于把对方的包读成另一件事。
 * 退役的号留空（下表 {@code RETIRED}），不要拿回来干别的。
 *
 * <p><b>方向是表的一部分</b>：{@link Side#CLIENT} 表示 S→C（客户端收），{@link Side#SERVER} 表示 C→S。
 * 方向写错的典型症状是"包发出去了，对端一声不响"——FML 会把判别器当未知 id 丢掉。
 */
public final class PacketIds {

    /** C→S：界面上的所有操作。 */
    public static final int SPEAKER_ACTION = 0;
    /** S→C：方块状态快照。 */
    public static final int SPEAKER_STATE = 2;
    /** C→S：登录握手（协议版本 + 能力位）。 */
    public static final int CLIENT_HELLO = 3;
    /** S→C：登录握手回话（协议版本 + OP 位 + 会话 id）。 */
    public static final int SERVER_HELLO = 4;
    /** S→C：音频文件列表（整批 / 版本通告 / 未变）。 */
    public static final int CATALOG_DIGEST = 5;
    /** C→S：我手上是第几版列表。 */
    public static final int CATALOG_REQUEST = 6;
    /** C→S：上传三步之一——收不收。 */
    public static final int UPLOAD_QUERY = 9;
    /** C→S：上传三步之二——第 N 片。 */
    public static final int UPLOAD_CHUNK = 10;
    /** C→S：上传三步之三——收尾。 */
    public static final int UPLOAD_DONE = 11;
    /** C→S：按 id 要一片文件。 */
    public static final int FILE_REQUEST = 12;
    /** S→C：按 id 的文件的一片。 */
    public static final int FILE_CHUNK = 13;
    /** S→C：上传的唯一回话。 */
    public static final int UPLOAD_REPLY = 14;
    /** S→C：请打开这块方块的界面。 */
    public static final int OPEN_SPEAKER = 15;
    /** S→C：你提交的列表已落盘。 */
    public static final int PLAYLIST_COMMITTED = 16;
    /** C→S：5 秒对账——该在哪。 */
    public static final int SYNC_REQUEST = 20;
    /** S→C：5 秒对账——权威进度。 */
    public static final int SYNC_STATE = 21;
    /** S→C：整包拒收的报告。 */
    public static final int REJECTED = 23;
    /** S→C：方块曲目名单（按版本拉、分批）。 */
    public static final int SPEAKER_LIST = 24;
    /** C→S：管理动作。 */
    public static final int ADMIN_ACTION = 25;
    /** S→C：删除账本简表。 */
    public static final int DELETED_LIST = 27;
    /** C→S：再给我一份删除账本。 */
    public static final int DELETED_REQUEST = 28;

    /**
     * 已退役的号：**留空，不复用**。列在这里是为了让"这个号为什么不能用"有据可查。
     *
     * <p>复用会让"旧客户端 + 新服务端"的错配从崩溃变成灵异——同一个 id 在对端读成另一件事，
     * 而且不会报错。
     */
    public static final int[] RETIRED = {
        1,  // 旧界面的 PacketOpenSpeaker（15 是它现在的号）
        7,  // 按名字要文件（12 改成按 id）
        8,  // 按名字回文件（13 改成按 id）
        17, // 旧的重扫/审计触发
        18, // 空号
        19, // 原留给黑名单，未启用
        22, // 原留给 NearbySnapshot，未启用
        26, // 原留给"管理结果推回界面"，实际走聊天
    };

    /** 一条：id、消息类、方向。 */
    public static final class Entry {
        public final int id;
        public final Class<? extends IMessage> type;
        public final Side side;

        Entry(int id, Class<? extends IMessage> type, Side side) {
            this.id = id;
            this.type = type;
            this.side = side;
        }

        /** 日志与测试里的可读名字。 */
        public String name() {
            return type.getSimpleName();
        }
    }

    /** 全部在用条目，按 id 升序（{@code ModNetwork} 照着注册）。 */
    public static final Entry[] ENTRIES = {
        new Entry(SPEAKER_ACTION, PacketSpeakerAction.class, Side.SERVER),
        new Entry(SPEAKER_STATE, PacketSpeakerState.class, Side.CLIENT),
        new Entry(CLIENT_HELLO, PacketClientHello.class, Side.SERVER),
        new Entry(SERVER_HELLO, PacketServerHello.class, Side.CLIENT),
        new Entry(CATALOG_DIGEST, PacketCatalogDigest.class, Side.CLIENT),
        new Entry(CATALOG_REQUEST, PacketCatalogRequest.class, Side.SERVER),
        new Entry(UPLOAD_QUERY, PacketUploadQuery.class, Side.SERVER),
        new Entry(UPLOAD_CHUNK, PacketUploadChunk.class, Side.SERVER),
        new Entry(UPLOAD_DONE, PacketUploadDone.class, Side.SERVER),
        new Entry(FILE_REQUEST, PacketFileRequest.class, Side.SERVER),
        new Entry(FILE_CHUNK, PacketFileChunk.class, Side.CLIENT),
        new Entry(UPLOAD_REPLY, PacketUploadReply.class, Side.CLIENT),
        new Entry(OPEN_SPEAKER, PacketOpenSpeaker.class, Side.CLIENT),
        new Entry(PLAYLIST_COMMITTED, PacketPlaylistCommitted.class, Side.CLIENT),
        new Entry(SYNC_REQUEST, PacketSyncRequest.class, Side.SERVER),
        new Entry(SYNC_STATE, PacketSyncState.class, Side.CLIENT),
        new Entry(REJECTED, PacketRejected.class, Side.CLIENT),
        new Entry(SPEAKER_LIST, PacketSpeakerList.class, Side.CLIENT),
        new Entry(ADMIN_ACTION, PacketAdminAction.class, Side.SERVER),
        new Entry(DELETED_LIST, PacketDeletedList.class, Side.CLIENT),
        new Entry(DELETED_REQUEST, PacketDeletedRequest.class, Side.SERVER),
    };

    private PacketIds() {
    }
}
