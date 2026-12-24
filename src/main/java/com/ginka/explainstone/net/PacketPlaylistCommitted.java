package com.ginka.explainstone.net;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;


import com.ginka.explainstone.logic.TrackNames;

import io.netty.buffer.ByteBuf;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;

/**
 * 服务端 → 客户端：**你提交的列表已经落盘**（`Send` 回执）。
 *
 * <p>为什么需要它（PLAN 4.7）：客户端**不做乐观更新**——点了 `Send` 只把按钮变灰、
 * 状态行写"等待服务器确认"，收到这条回执才把草稿转正。没有回执，就可能出现
 * "我这儿显示已生效、服务端其实没收到"；回执比"下一次状态快照"更明确，因为它只回应
 * **这一次**提交，不会与别人的改动混淆。
 *
 * <p>带整份列表回来（而不是只带回执）：服务端已经按自己的规则清洗过（去重、限长、只认列表里
 * 有的名字），客户端直接采信这份结果即可，不必自己再算一遍"哪些被拒了"。
 */
public class PacketPlaylistCommitted implements IMessage {

    private long pos;
    private List<String> tracks = Collections.emptyList();
    /** 解析阶段判定为畸形（null = 正常）。畸形回执由客户端丢掉——空列表会被界面当成"草稿转正"。 */
    private String malformed;

    public PacketPlaylistCommitted() {
    }

    public PacketPlaylistCommitted(BlockPos pos, List<String> tracks) {
        this.pos = pos.toLong();
        this.tracks = tracks == null ? Collections.<String>emptyList() : new ArrayList<String>(tracks);
    }

    public BlockPos pos() {
        return BlockPos.fromLong(pos);
    }

    public List<String> tracks() {
        return tracks;
    }

    private static final int MAX_TRACKS = 512;
    private static final int MAX_NAME_BYTES = 64 * 1024;

    public String malformed() {
        return malformed;
    }

    /**
     * 这份回执在线上的字节数（pos 8 + count 4 + 每条 4 字节长度前缀与 UTF-8 正文）。
     * 服务端发之前用它向 {@code ChunkBudget.allowListResponse} 扣响应字节额度。
     */
    public static int wireBytes(List<String> names) {
        long total = 12L;
        if (names != null) {
            for (String name : names) {
                if (name != null) {
                    total += 4L + name.getBytes(StandardCharsets.UTF_8).length;
                }
            }
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    @Override
    public void fromBytes(ByteBuf buffer) {
        // 回执是 S→C，客户端造不出来；但线上一份截断的包不该让读端越界（Netty 线程抛异常 = 断线）
        if (buffer.readableBytes() < 12) {
            malformed = "字段不足（" + buffer.readableBytes() + " 字节）";
            tracks = Collections.emptyList();
            return;
        }
        pos = buffer.readLong();
        int count = buffer.readInt();
        if (count < 0 || count > MAX_TRACKS) {
            malformed = "条数 " + count;
            tracks = Collections.emptyList();
            return;
        }
        List<String> names = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) {
            if (!buffer.isReadable(4)) {
                // 截断的回执不能当成"合法空列表"：界面会把空列表当作草稿转正
                malformed = "第 " + i + " 条没有长度前缀";
                tracks = Collections.emptyList();
                return;
            }
            int length = buffer.readInt();
            if (length < 0 || length > MAX_NAME_BYTES || !buffer.isReadable(length)) {
                malformed = "第 " + i + " 条名字长度 " + length;
                tracks = Collections.emptyList();
                return;
            }
            byte[] bytes = new byte[length];
            buffer.readBytes(bytes);
            String name = new String(bytes, StandardCharsets.UTF_8);
            if (!name.equals(TrackNames.sanitize(name))) {
                // 控制字符 / § / 超长 / 非 .ogg 的曲名不能进界面与聊天（G9-I7）
                malformed = "第 " + i + " 条名字不合法";
                tracks = Collections.emptyList();
                return;
            }
            names.add(name);
        }
        tracks = names;
    }

    @Override
    public void toBytes(ByteBuf buffer) {
        buffer.writeLong(pos);
        buffer.writeInt(tracks.size());
        for (String name : tracks) {
            byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
            buffer.writeInt(bytes.length);
            buffer.writeBytes(bytes);
        }
    }
}
