package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 曲目名校验。这里每一条都对应一个真实风险：写松了会路径穿越，写紧了玩家勾了不播还查不出原因。
 */
public class TrackNamesTest {

    @Test
    public void acceptsPlainOggName() {
        assertEquals("song.ogg", TrackNames.sanitize("song.ogg"));
    }

    @Test
    public void trimsSurroundingSpaces() {
        assertEquals("song.ogg", TrackNames.sanitize("  song.ogg  "));
    }

    @Test
    public void acceptsUppercaseExtension() {
        assertEquals("SONG.OGG", TrackNames.sanitize("SONG.OGG"));
    }

    @Test
    public void acceptsSpacesBracketsAndApostrophes() {
        assertEquals("My Song (live) [1]'s.ogg", TrackNames.sanitize("My Song (live) [1]'s.ogg"));
    }

    /** 中文曲名必须放行：白名单式过滤会把它静默丢弃（勾了不播、也不报错）。 */
    @Test
    public void acceptsNonAsciiName() {
        assertEquals("中文歌名.ogg", TrackNames.sanitize("中文歌名.ogg"));
        assertEquals("日本語.ogg", TrackNames.sanitize("日本語.ogg"));
        assertEquals("café.ogg", TrackNames.sanitize("café.ogg"));
    }

    @Test
    public void rejectsNullAndEmpty() {
        assertNull(TrackNames.sanitize(null));
        assertNull(TrackNames.sanitize(""));
        assertNull(TrackNames.sanitize("   "));
    }

    @Test
    public void rejectsPathSeparators() {
        assertNull(TrackNames.sanitize("dir/song.ogg"));
        assertNull(TrackNames.sanitize("dir\\song.ogg"));
    }

    @Test
    public void rejectsParentTraversal() {
        assertNull(TrackNames.sanitize("../song.ogg"));
        assertNull(TrackNames.sanitize("..\\song.ogg"));
        assertNull(TrackNames.sanitize("a..b.ogg"));
    }

    /** Windows 上 a:b.ogg 是 NTFS 备用数据流，拼进路径后行为不确定。 */
    @Test
    public void rejectsColonAndWildcards() {
        assertNull(TrackNames.sanitize("a:b.ogg"));
        assertNull(TrackNames.sanitize("a*b.ogg"));
        assertNull(TrackNames.sanitize("a?b.ogg"));
        assertNull(TrackNames.sanitize("a\"b.ogg"));
        assertNull(TrackNames.sanitize("a<b.ogg"));
        assertNull(TrackNames.sanitize("a>b.ogg"));
        assertNull(TrackNames.sanitize("a|b.ogg"));
    }

    /** 曲目名以 \n 分隔打包上传，控制字符会破坏协议。 */
    @Test
    public void rejectsControlCharacters() {
        assertNull(TrackNames.sanitize("a\nb.ogg"));
        assertNull(TrackNames.sanitize("a\tb.ogg"));
        assertNull(TrackNames.sanitize("a\u0000b.ogg"));
        assertNull(TrackNames.sanitize("a\u007Fb.ogg"));
    }

    /**
     * Windows 保留设备名带任何扩展名都仍解析成设备（{@code CON.ogg} 等价于 {@code CON}），
     * 文件建不出来也读不出来；必须在进列表 / 上传之前拦掉，否则就是"能添加、播不了"。
     */
    @Test
    public void rejectsWindowsReservedDeviceNames() {
        String[] reserved = {
            "CON.ogg", "prn.ogg", "Aux.ogg", "NUL.ogg",
            "COM1.ogg", "com9.OGG", "LPT1.ogg", "lpt9.ogg",
            "NUL.tar.ogg", "CON .ogg",
            "COM\u00B9.ogg", "com\u00B2.ogg", "LPT\u00B3.ogg",
            "CONIN$.ogg", "CONOUT$.ogg", "CLOCK$.ogg"
        };
        for (String name : reserved) {
            assertNull(name, TrackNames.sanitize(name));
            assertTrue(name, TrackNames.isReservedDeviceName(name));
        }
        assertTrue(TrackNames.isReservedDeviceName("CON"));
        assertTrue(TrackNames.isReservedDeviceName("CON.txt"));
        assertTrue(TrackNames.isReservedDeviceName("con .ogg"));
    }

    @Test
    public void acceptsNamesThatOnlyLookReserved() {
        String[] allowed = {
            "CONx.ogg", "xCON.ogg", "CONSOLE.ogg", "CON2.ogg", "MY CON.ogg",
            "COM0.ogg", "COM10.ogg", "LPT0.ogg", "LPT10.ogg",
            "AUXiliary.ogg", "null.ogg", ".CON.ogg"
        };
        for (String name : allowed) {
            assertEquals(name, TrackNames.sanitize(name));
            assertFalse(name, TrackNames.isReservedDeviceName(name));
        }
    }

    @Test
    public void requiresOggExtension() {
        assertNull(TrackNames.sanitize("song.mp3"));
        assertNull(TrackNames.sanitize("song"));
        assertNull(TrackNames.sanitize("song.ogg.bak"));
    }

    /** G9-I7：§ 格式码不能进曲名（会染色界面 / 聊天 / 日志）；控制字符逐个排查。 */
    @Test
    public void rejectsFormatCodeAndEveryControlCharacter() {
        assertNull(TrackNames.sanitize("a\u00A7bb.ogg"));
        assertNull(TrackNames.sanitize("\u00A7cSong.ogg"));
        for (int c = 0; c < 0x20; c++) {
            assertNull("控制字符 0x" + Integer.toHexString(c),
                TrackNames.sanitize("a" + ((char) c) + "b.ogg"));
        }
        assertNull(TrackNames.sanitize("a\u007Fb.ogg"));
    }

    @Test
    public void displaySafeStripsFormatCodeAndControls() {
        assertEquals("", TrackNames.displaySafe(null));
        assertEquals("", TrackNames.displaySafe("\u00A7\u0007\n"));
        assertEquals("cOp", TrackNames.displaySafe("\u00A7cOp\u0007"));
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < TrackNames.MAX_LENGTH + 5; i++) {
            longText.append('x');
        }
        assertEquals(TrackNames.MAX_LENGTH,
            TrackNames.displaySafe(longText.toString()).length());
    }

    @Test
    public void enforcesLengthLimit() {
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < TrackNames.MAX_LENGTH - 4; i++) {
            name.append('a');
        }
        name.append(".ogg");
        assertEquals(TrackNames.MAX_LENGTH, name.length());
        assertEquals(name.toString(), TrackNames.sanitize(name.toString()));

        assertNull(TrackNames.sanitize("a" + name.toString()));
    }
}
