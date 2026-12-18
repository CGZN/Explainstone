package com.ginka.explainstone.server;

import java.util.List;

import com.ginka.explainstone.Explainstone;
import com.ginka.explainstone.block.SpeakerBlock;
import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.playback.PlaybackTimeline;
import com.ginka.explainstone.speaker.PlayMode;
import com.ginka.explainstone.tile.SpeakerTileEntity;
import com.ginka.explainstone.util.Log;

import net.minecraft.block.state.IBlockState;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

/**
 * 服务端时间轴：谁该换下一首，由这里说了算（决策 N）。
 *
 * <p>之前曲末是客户端判定的——每个客户端自己数组 tick，到点发 NEXT 给服务端。多人下两个
 * 玩家站在同一个音箱旁，就会各发一次，把列表推进两格。现在时间轴只有一份：方块实体存
 * 时间轴（状态机 + 锚点 + 已播基准 + 时长，见 PLAN §3.4 的 NBT 字段表），服务端按时钟推进；
 * 客户端只负责渲染。
 *
 * <p>每 10 tick 检查一次（0.5 秒精度）：足够让所有人"同时"曲终，又不必每 tick 遍历方块实体。
 * 用 {@code getTotalWorldTime()} 而不是 {@code getWorldTime()}——后者会被 {@code /time set} 改。
 *
 * <p><b>时长从哪来</b>：服务端优先从 `store/&lt;id&gt;.ogg` 的 Ogg 页头/granule 算
 * （{@code OggDuration}，写进 **`index.ndjson` 的 `durationMs`**，重启不丢）；文件读不出时
 * 索引保持 0 / 旧值，客户端上报只给**当前方块**的时间轴兜底（{@code tile.reportDuration}，
 * 首个有效值生效，不写全局索引）。同曲多块时，索引里有值时每拍按索引对齐。
 */
@Mod.EventBusSubscriber(modid = Explainstone.MODID)
public final class TimelineTicker {

    /** 检查间隔（tick）。 */
    private static final int INTERVAL = 10;
    /** "数据不一致"的提示只打一次，避免刷屏。true 表示还没提示过。 */
    private static boolean inconsistentNoticePending = true;

    private TimelineTicker() {
    }

    /**
     * 服务端关停：把"这条提示已经打过了"的标记放回去。
     *
     * <p>一个 `static` 小标记，但跨世界不带状态是规矩：上一个世界打过一次，换存档后
     * 真出现同样的不一致就再也看不到提示了——恰恰是新世界最需要看见它的时候。
     */
    public static void reset() {
        inconsistentNoticePending = true;
    }

    @SubscribeEvent
    public static void onWorldTick(TickEvent.WorldTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        World world = event.world;
        if (world == null || world.isRemote) {
            return;
        }
        long now = world.getTotalWorldTime();
        if (now % INTERVAL != 0L) {
            return;
        }

        // 按索引遍历原列表：**不复制整份 loadedTileEntityList**——大世界里每 10 tick 拷几千到几万条
        // 引用只是纯 GC 压力。这里推进时间轴只会改同一方块的 blockstate / NBT，不增删列表元素；
        // 万一别处同时改了列表，索引每轮重查 list.size()，漏/重一个下一拍再处理。
        List<TileEntity> loaded = world.loadedTileEntityList;
        for (int i = 0; i < loaded.size(); i++) {
            TileEntity raw = loaded.get(i);
            if (!(raw instanceof SpeakerTileEntity)) {
                continue;
            }
            // 列表里的实例可能是"已被替换的旧实体"（D.23）：以世界当前的那一个为准，
            // 否则会用旧实例判断曲末、把结果写到已经没人引用的对象上。
            TileEntity current = world.getTileEntity(raw.getPos());
            SpeakerTileEntity tile = current instanceof SpeakerTileEntity
                ? (SpeakerTileEntity) current : (SpeakerTileEntity) raw;
            IBlockState state = world.getBlockState(tile.getPos());
            if (!(state.getBlock() instanceof SpeakerBlock)) {
                continue;
            }
            if (!state.getValue(SpeakerBlock.PLAYING).booleanValue()) {
                continue;
            }
            // blockstate 说在播、状态机却说别的：这是不可能状态（旧存档的 playing=true / 手改 NBT）。
            // **把 playing 落回 false**，清掉"僵尸"——否则它会一直出声，但谁也控制不了它
            // （这种方块 /es pause 打了没反应，因为服务端光机就认为它没在播）。
            // 这不是兼容，是恢复不变量：playing 必须由状态机驱动。
            if (tile.state() != PlaybackState.PLAYING) {
                world.setBlockState(tile.getPos(),
                    state.withProperty(SpeakerBlock.PLAYING, Boolean.FALSE), 3);
                tile.broadcastState();
                if (inconsistentNoticePending) {
                    inconsistentNoticePending = false;
                    Log.warn("方块 " + tile.getPos()
                        + " 的 playing 与状态机不一致（state=" + tile.state()
                        + "），已把 playing 清成 false；重新点一次播放即可");
                }
                continue;
            }
            // 正在播的那一首已经从目录里消失（管理员下架 / 实体审计挪走 / adopt 顶替）：
            // 服务端在这里收口——停止播放、把 playing 落下、推一份 STOPPED 给所有听者。
            // 不这么做的表现是"界面已经显示『已不在目录』，声音却还在放"（V71 实测）。
            // **只在目录可信时判**：不可信时表是空的，拿它当"没有这首"会把在播的方块全停掉
            String playingName = tile.currentTrack();
            if (playingName == null) {
                // 在播但列表为空（曲名全被读端过滤掉，例如旧存档里只有 6.2.4 起被拒的
                // Windows 保留设备名）：没有可播的曲目，先收口成停止，别让这里的解引用崩掉整个 tick 循环
                Log.warn("播放状态却没有曲目（列表为空），停止播放 pos=" + tile.getPos());
                tile.stop(now);
                world.setBlockState(tile.getPos(),
                    state.withProperty(SpeakerBlock.PLAYING, Boolean.FALSE), 3);
                continue;
            }
            if (CatalogStore.isTrusted() && !CatalogStore.hasTrack(playingName)) {
                Log.warn("曲目已不在目录，停止播放 pos=" + tile.getPos()
                    + " name=" + playingName + " reason=catalog-missing");
                tile.stop(now);
                world.setBlockState(tile.getPos(),
                    state.withProperty(SpeakerBlock.PLAYING, Boolean.FALSE), 3);
                continue;
            }
            if (tile.anchorTick() <= 0L) {
                // 在播却没有锚点：与上面两个收口分支一致，把 playing 清掉并走 stop() 收口
                // （只清 blockstate 的话状态机还留在 PLAYING，广播出去的快照也是在播）
                world.setBlockState(tile.getPos(),
                    state.withProperty(SpeakerBlock.PLAYING, Boolean.FALSE), 3);
                tile.stop(now);
                continue;
            }
            if (now < tile.anchorTick()) {
                // 时钟被回拨：这一 tick 不做判定
                continue;
            }
            // 索引里有时长（服务端从文件页头解析的权威值）就按它对齐：同曲多块时其余方块
            // 不必各自等客户端上报（applyKnownDuration 相同就不写不广播）。
            // 索引读不出（0）时不动——本方块可能已由客户端首报兜底，保留那个值继续推进。
            int catalogTicks = CatalogStore.durationTicksOf(playingName);
            if (catalogTicks > 0
                && tile.durationMs() != catalogTicks * PlaybackTimeline.MILLIS_PER_TICK) {
                tile.applyKnownDuration(catalogTicks);
            }
            if (tile.durationMs() <= 0L) {
                // 索引与本方块都还没有时长：这一拍不判曲末，等客户端给本方块上报（或下一次索引解析）
                continue;
            }
            // 时间轴的唯一判据：已播 >= 时长（由 PlaybackTimeline 算，不手算 tick 差）
            if (tile.elapsedMs(now) < tile.durationMs()) {
                continue;
            }

            if (tile.getMode() == PlayMode.REPEAT_ONE) {
                // 单曲循环：引擎自己在无缝循环，服务端只把起点挪到"这一轮的开头"，
                // 这样后进来的客户端算 elapsed 仍然是对的
                tile.restartTimeline(now);
                continue;
            }
            // 换歌留一行日志：曲名 + 已播/总长。实测见过"没播完就切"，
            // 没有这一行就只能靠猜（是时长记小了，还是客户端播放比服务端时钟慢）
            String previous = tile.currentTrack();
            long playedMs = tile.elapsedMs(now);
            long totalMs = tile.durationMs();
            if (tile.advanceAndBegin(now)) {
                Log.info("advance pos=" + tile.getPos() + " from=" + previous
                    + " played=" + playedMs + "/" + totalMs + "ms to=" + tile.currentTrack());
                continue;
            }
            Log.info("playlist end pos=" + tile.getPos() + " last=" + previous
                + " played=" + playedMs + "/" + totalMs + "ms");
            // 列表放完：位置归零、时间轴清掉、落下 playing（一次写完，只同步一遍）
            tile.finishPlaylist();
            world.setBlockState(tile.getPos(),
                state.withProperty(SpeakerBlock.PLAYING, Boolean.FALSE), 3);
        }
    }
}
