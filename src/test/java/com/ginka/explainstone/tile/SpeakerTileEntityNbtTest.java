package com.ginka.explainstone.tile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;

import org.junit.BeforeClass;
import org.junit.Test;

import com.ginka.explainstone.playback.PlaybackState;
import com.ginka.explainstone.speaker.PlayMode;
import net.minecraftforge.fml.common.registry.GameRegistry;

/**
 * {@code SpeakerTileEntity} 的 NBT 往返与读端防线。
 *
 * <p>字段表在存档与网络同步里都靠 {@code writeToNBT / readFromNBT} 这一对方法走，改坏了**不会崩、
 * 不会打日志**，只会在"重进世界后列表空了"或"换维度后音量回去了"时被玩家发现。
 *
 * <p>两条纪律：① 写入的 12 个键**逐个**钉住，不接受"只测了四个也算往返"；
 * ② 读端要能扛手改 / 损坏的 NBT——越界值夹回去、非法名丢掉、超长列表截断，而不是照单全收。
 */
public class SpeakerTileEntityNbtTest {

    /** {@code writeToNBT} 写出的全部键。加字段时这里必须同步加，否则下面的循环会红。 */
    private static final String[] KEYS = {
        "Tracks", "ListVersion", "Volume", "AudibleRange", "Mode", "Current",
        "Configured", "LastOperator", "State", "ElapsedMs", "DurationMs", "Anchor",
    };

    /**
     * {@code TileEntity.writeToNBT} 会写 {@code id}，而那个 id 来自注册表——没注册就抛
     * "missing a mapping"。测试里补一次（整个 JVM 只跑一次，不会重复）。
     */
    @BeforeClass
    public static void registerTileEntity() {
        GameRegistry.registerTileEntity(SpeakerTileEntity.class,
            new ResourceLocation("explainstone", "speaker_nbt_test"));
    }

    /**
     * 同值 setter 不是配置变化：不置 {@code Configured}、也不广播（旧实现每次都 sync）。
     * 用 NBT 里的 {@code Configured} 位当观察口；{@code setLastOperator} 只改字段（world 为 null 时
     * sync 不会真广播），操作者同步由它自己负责——同值 setter 提前返回，不能指望它们补发。
     */
    @Test
    public void sameValueSettersDoNotMarkConfiguredOrSync() {
        SpeakerTileEntity tile = new SpeakerTileEntity();
        tile.setPos(new BlockPos(0, 64, 0));
        tile.setVolume(SpeakerTileEntity.VOLUME_DEFAULT);
        tile.setAudibleRange(SpeakerTileEntity.RANGE_DEFAULT);
        tile.setMode(PlayMode.SEQUENCE);
        assertFalse("传默认值不算改动配置",
            tile.writeToNBT(new NBTTagCompound()).getBoolean("Configured"));

        tile.setVolume(SpeakerTileEntity.VOLUME_DEFAULT - 1);
        assertTrue("真的改了值才置 Configured",
            tile.writeToNBT(new NBTTagCompound()).getBoolean("Configured"));

        tile.setLastOperator("Alex");
        assertEquals("Alex", tile.writeToNBT(new NBTTagCompound()).getString("LastOperator"));
        tile.setLastOperator("Alex");
        assertEquals("Alex", tile.writeToNBT(new NBTTagCompound()).getString("LastOperator"));
    }

    @Test
    public void roundTripKeepsEveryField() {
        SpeakerTileEntity source = new SpeakerTileEntity();
        source.setPos(new BlockPos(1, 64, 2));
        source.setVolume(37);
        source.setAudibleRange(30);
        source.setMode(PlayMode.REPEAT_ONE);
        source.setTracks(Arrays.asList("a.ogg", "b.ogg"));
        source.setLastOperator("Steve");
        source.reportDuration(60);
        source.play(1000L);
        NBTTagCompound tag = source.writeToNBT(new NBTTagCompound());

        for (String key : KEYS) {
            assertTrue("writeToNBT 漏了键 " + key, tag.hasKey(key));
        }
        assertEquals(37, tag.getInteger("Volume"));
        assertEquals(30, tag.getInteger("AudibleRange"));
        assertEquals("repeat_one", tag.getString("Mode"));
        assertEquals("Steve", tag.getString("LastOperator"));
        assertEquals(source.listVersion(), tag.getInteger("ListVersion"));
        assertEquals(3000L, tag.getLong("DurationMs"));
        // 锚点不是"现在"，是"现在 + 起播准备期"（{@code START_DELAY_TICKS}），客户端据此晚一点出声
        assertEquals(source.anchorTick(), tag.getLong("Anchor"));
        assertTrue("锚点应在播放时刻之后", tag.getLong("Anchor") > 1000L);
        assertEquals(PlaybackState.PLAYING.ordinal(), tag.getInteger("State"));

        SpeakerTileEntity restored = new SpeakerTileEntity();
        restored.setPos(new BlockPos(1, 64, 2));
        restored.readFromNBT(tag);

        assertEquals(37, restored.getVolume());
        assertEquals(30, restored.getAudibleRange());
        assertEquals(PlayMode.REPEAT_ONE, restored.getMode());
        assertEquals(Arrays.asList("a.ogg", "b.ogg"), restored.tracks());
        assertEquals("Steve", restored.lastOperator());
        assertEquals(source.listVersion(), restored.listVersion());
        assertEquals(source.currentIndex(), restored.currentIndex());
        assertEquals(3000L, restored.durationMs());
        assertEquals(PlaybackState.PLAYING, restored.state());
        assertEquals(source.anchorTick(), restored.anchorTick());
    }

    @Test
    public void badValuesAreClampedNotTrusted() {
        NBTTagList list = new NBTTagList();
        list.appendTag(new NBTTagString("../escape.ogg"));
        list.appendTag(new NBTTagString("ok.ogg"));
        list.appendTag(new NBTTagString("ok.ogg"));
        NBTTagCompound tag = new NBTTagCompound();
        tag.setTag("Tracks", list);
        tag.setInteger("Volume", 999);
        tag.setInteger("AudibleRange", 99);
        tag.setInteger("Current", 99);
        tag.setString("Mode", "no_such_mode");

        SpeakerTileEntity tile = new SpeakerTileEntity();
        tile.setPos(BlockPos.ORIGIN);
        tile.readFromNBT(tag);

        assertEquals(100, tile.getVolume());
        assertEquals(48, tile.getAudibleRange());
        assertEquals(PlayMode.SEQUENCE, tile.getMode());
        assertEquals("非法名丢弃、重复名去重", Arrays.asList("ok.ogg"), tile.tracks());
        assertEquals("越界下标夹到 size-1", 0, tile.currentIndex());
    }

    @Test
    public void oversizedTrackListIsTruncated() {
        NBTTagList list = new NBTTagList();
        for (int i = 0; i < SpeakerTileEntity.MAX_TRACKS + 20; i++) {
            list.appendTag(new NBTTagString("t" + i + ".ogg"));
        }
        NBTTagCompound tag = new NBTTagCompound();
        tag.setTag("Tracks", list);

        SpeakerTileEntity tile = new SpeakerTileEntity();
        tile.setPos(BlockPos.ORIGIN);
        tile.readFromNBT(tag);

        assertEquals(SpeakerTileEntity.MAX_TRACKS, tile.tracks().size());
    }

    @Test
    public void missingKeysFallBackToDefaults() {
        SpeakerTileEntity tile = new SpeakerTileEntity();
        tile.setPos(BlockPos.ORIGIN);
        tile.readFromNBT(new NBTTagCompound());

        assertEquals(100, tile.getVolume());
        assertEquals(32, tile.getAudibleRange());
        assertEquals(PlayMode.SEQUENCE, tile.getMode());
        assertEquals(PlaybackState.STOPPED, tile.state());
        assertEquals(1, tile.listVersion());
        assertEquals("", tile.lastOperator());
        assertTrue(tile.tracks().isEmpty());
        assertFalse(tile.hasTracks());
    }

    @Test
    public void playingWithNoValidTracksDegradesToStopped() {
        // 旧存档里只有被读端过滤掉的曲名（6.2.4 起拒收的 Windows 保留设备名）：
        // 名单清空后 State=PLAYING 不能留着，否则 Ticker 拿不到当前曲目会 NPE 崩服
        NBTTagList list = new NBTTagList();
        list.appendTag(new NBTTagString("con.ogg"));
        NBTTagCompound tag = new NBTTagCompound();
        tag.setTag("Tracks", list);
        tag.setInteger("State", PlaybackState.PLAYING.ordinal());
        tag.setLong("Anchor", 1234L);
        tag.setLong("ElapsedMs", 500L);
        tag.setLong("DurationMs", 3000L);

        SpeakerTileEntity tile = new SpeakerTileEntity();
        tile.setPos(BlockPos.ORIGIN);
        tile.readFromNBT(tag);

        assertTrue(tile.tracks().isEmpty());
        assertEquals(PlaybackState.STOPPED, tile.state());
        assertEquals(0L, tile.anchorTick());
        assertEquals(0L, tile.elapsedMs(9999L));
    }

    @Test
    public void emptyListSurvivesRoundTrip() {
        SpeakerTileEntity source = new SpeakerTileEntity();
        source.setPos(new BlockPos(0, 0, 0));
        source.setTracks(Arrays.<String>asList());
        NBTTagCompound tag = source.writeToNBT(new NBTTagCompound());

        SpeakerTileEntity restored = new SpeakerTileEntity();
        restored.setPos(new BlockPos(0, 0, 0));
        restored.readFromNBT(tag);

        assertTrue(restored.tracks().isEmpty());
    }

    /**
     * 提交同一份列表不该抬 {@code listVersion}（否则客户端会被白拉一遍名单）；
     * 内容真的变了才 +1。
     */
    /** 单曲循环每绕一圈：锚点挪到"现在"、进度归零，但时长与播放状态不动。 */
    @Test
    public void restartTimelineRewindsAnchorAndKeepsDuration() {
        NBTTagList list = new NBTTagList();
        list.appendTag(new NBTTagString("a.ogg"));
        NBTTagCompound tag = new NBTTagCompound();
        tag.setTag("Tracks", list);
        tag.setInteger("State", PlaybackState.PLAYING.ordinal());
        tag.setLong("Anchor", 10L);
        tag.setLong("ElapsedMs", 0L);
        tag.setLong("DurationMs", 3000L);
        SpeakerTileEntity tile = new SpeakerTileEntity();
        tile.setPos(BlockPos.ORIGIN);
        tile.readFromNBT(tag);
        assertEquals(2500L, tile.elapsedMs(60L));

        tile.restartTimeline(100L);

        assertEquals(PlaybackState.PLAYING, tile.state());
        assertEquals("重播后从现在重新计时", 100L, tile.anchorTick());
        assertEquals(0L, tile.elapsedMs(100L));
        assertEquals("时长保留", 3000L, tile.durationMs());
    }

    @Test
    public void sameTracksDoNotBumpListVersion() {
        SpeakerTileEntity tile = new SpeakerTileEntity();
        tile.setPos(new BlockPos(0, 64, 0));
        tile.setTracks(Arrays.asList("a.ogg", "b.ogg"));
        int afterFirst = tile.listVersion();
        tile.setTracks(Arrays.asList("a.ogg", "b.ogg"));
        assertEquals("同名同序的重复提交不涨版本", afterFirst, tile.listVersion());
        tile.setTracks(Arrays.asList("b.ogg", "a.ogg"));
        assertEquals("顺序变了算内容变化", afterFirst + 1, tile.listVersion());
    }

    /**
     * 服务端读不出文件时的兜底只作用在方块时间轴：同一个方块只认第一个有效值，
     * 越界值（0 / 超上限）忽略；不再写全局索引（那头由 CatalogStore 的权威路径负责）。
     */
    @Test
    public void fallbackDurationKeepsFirstValidReport() {
        SpeakerTileEntity tile = new SpeakerTileEntity();
        tile.setPos(new BlockPos(0, 64, 0));
        tile.setTracks(Arrays.asList("unknown.ogg"));
        assertEquals(0L, tile.durationMs());
        tile.reportDuration(0);
        assertEquals("0 tick 不是有效值", 0L, tile.durationMs());
        tile.reportDuration(240); // 12 秒
        assertEquals(12_000L, tile.durationMs());
        tile.reportDuration(36_000); // 30 分钟：不得覆盖首个有效值
        assertEquals(12_000L, tile.durationMs());
        tile.reportDuration(40); // 2 秒：也不得覆盖
        assertEquals(12_000L, tile.durationMs());
    }
}
