package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.ginka.explainstone.media.TrackId;

/**
 * {@link AdoptRules}：`store/` 里一个文件该认领、该删，还是该放着别动。
 *
 * <p>守四件事：名字必须是 `<sha1>.ogg`、体积必须大于 0、页头要认得出编码（判据由
 * {@link AdmissionRules} 给，三态）、中间文件一律不动。前两条与"确定认不出"都是"删文件"的判断，
 * 判错一条就是真删东西，所以逐条钉死；第四条与"读不到"则是**别删**——判不了不是判不合格。
 */
public class AdoptRulesTest {

    /** 40 位小写十六进制，取自真实实体名（sha1）。 */
    private static final String HEX = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";

    @Test
    public void validEntityIsClaimed() {
        assertEquals(AdoptRules.Verdict.CLAIM,
            AdoptRules.check(HEX + ".ogg", 1024L, AdmissionRules.Decision.ACCEPT));
        // Opus 同样合规：`store/` 里两者并存，认领只看"是不是我们认识的 Ogg"
        assertEquals(AdoptRules.Verdict.CLAIM,
            AdoptRules.check(HEX + ".ogg", 1024L, AdmissionRules.Decision.ACCEPT));
    }

    @Test
    public void illegalNameIsDropped() {
        assertEquals(AdoptRules.Verdict.DROP_NAME,
            AdoptRules.check("周杰伦 - 晴天.ogg", 1024L, AdmissionRules.Decision.ACCEPT));
        assertEquals(AdoptRules.Verdict.DROP_NAME,
            AdoptRules.check(HEX + ".mp3", 1024L, AdmissionRules.Decision.ACCEPT));
        assertEquals(AdoptRules.Verdict.DROP_NAME,
            AdoptRules.check("notes.txt", 1024L, null));
        // 少一位的十六进制不是 id：认领进来也发不出去（发送路径按 id 找实体）
        assertEquals(AdoptRules.Verdict.DROP_NAME,
            AdoptRules.check(HEX.substring(1) + ".ogg", 1024L, AdmissionRules.Decision.ACCEPT));
    }

    @Test
    public void emptyFileIsDropped() {
        // 0 字节：发出去就是一次注定失败的超时，留着只会让客户端白等
        assertEquals(AdoptRules.Verdict.DROP_EMPTY,
            AdoptRules.check(HEX + ".ogg", 0L, AdmissionRules.Decision.ACCEPT));
        assertEquals(AdoptRules.Verdict.DROP_EMPTY,
            AdoptRules.check(HEX + ".ogg", -1L, AdmissionRules.Decision.ACCEPT));
    }

    @Test
    public void unknownHeaderIsDropped() {
        // **确定**认不出（读到了、页头里没有 Vorbis / Opus）：删
        assertEquals(AdoptRules.Verdict.DROP_NOT_OGG,
            AdoptRules.check(HEX + ".ogg", 1024L, AdmissionRules.Decision.REJECT));
    }

    /**
     * 读不到 = **判不了**，不是判不合格：这一轮别动它。
     *
     * <p>删掉就是删用户自己的一份好歌（磁盘抖动、杀软锁文件都会让读取失败一次）。
     */
    @Test
    public void unreadableFileIsLeftAlone() {
        assertEquals(AdoptRules.Verdict.SKIP_UNREADABLE,
            AdoptRules.check(HEX + ".ogg", 1024L, AdmissionRules.Decision.UNDECIDED));
        // 结论缺失（null）按"判不了"处理：宁可放过，也不能误删
        assertEquals(AdoptRules.Verdict.SKIP_UNREADABLE,
            AdoptRules.check(HEX + ".ogg", 1024L, null));
    }

    @Test
    public void tempFilesAreLeftAlone() {
        // `.ogg.copy` 是实体复制的落点、`.ogg.part` 是上传的落点：删掉就是把正在进行的
        // 复制/上传打断（而且它们几秒后会被改名成正式实体）
        assertEquals(AdoptRules.Verdict.SKIP_TEMP,
            AdoptRules.check(HEX + ".ogg.copy", 1024L, AdmissionRules.Decision.REJECT));
        assertEquals(AdoptRules.Verdict.SKIP_TEMP,
            AdoptRules.check(HEX + ".ogg.part", 512L, AdmissionRules.Decision.REJECT));
        // 大小写不敏感（Windows 上文件名可能被改成大写）
        assertEquals(AdoptRules.Verdict.SKIP_TEMP,
            AdoptRules.check(HEX.toUpperCase(java.util.Locale.ROOT) + ".OGG.COPY", 1024L, null));
        // `.ogg.rename` 是 adopt 改大小写时借的中间名：里面是**真实数据**，
        // 万一进程在两次改名之间被强杀，残留绝不能被判成"名字不合规"删掉（4.3.13）
        assertEquals(AdoptRules.Verdict.SKIP_TEMP,
            AdoptRules.check(HEX + ".ogg.rename", 1024L, AdmissionRules.Decision.REJECT));
        assertTrue(AdoptRules.isTemp(HEX + ".ogg.rename"));
        assertTrue(AdoptRules.isTemp(HEX + ".ogg.copy"));
        assertFalse(AdoptRules.isTemp(HEX + ".ogg"));
    }

    @Test
    public void idIsParsedFromName() {
        TrackId id = AdoptRules.idOf(HEX + ".ogg");
        assertNotNull(id);
        assertEquals(HEX, id.hex());
        // 大写文件名也要认：id 一律小写，认不出来就会把一份合法实体当垃圾删掉
        TrackId upper = AdoptRules.idOf(HEX.toUpperCase(java.util.Locale.ROOT) + ".OGG");
        assertNotNull(upper);
        assertEquals(HEX, upper.hex());
        assertNull(AdoptRules.idOf(HEX + ".ogg.copy"));
        assertNull(AdoptRules.idOf(null));
    }

    @Test
    public void reasonsAreStableAsciiWords() {
        // 日志里的 `why=` 不翻译（控制台编码不同，中文 grep 不到）
        assertEquals("claim", AdoptRules.reason(AdoptRules.Verdict.CLAIM));
        assertEquals("name", AdoptRules.reason(AdoptRules.Verdict.DROP_NAME));
        assertEquals("empty", AdoptRules.reason(AdoptRules.Verdict.DROP_EMPTY));
        assertEquals("not-ogg", AdoptRules.reason(AdoptRules.Verdict.DROP_NOT_OGG));
        assertEquals("unreadable", AdoptRules.reason(AdoptRules.Verdict.SKIP_UNREADABLE));
        assertEquals("temp", AdoptRules.reason(AdoptRules.Verdict.SKIP_TEMP));
    }
}