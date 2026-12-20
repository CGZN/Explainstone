package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import org.junit.Test;

import com.ginka.explainstone.media.TestOggPages;

/**
 * {@link AdmissionRules}：准入判据只有一条，三态（认得出 / 确定认不出 / 读不到判不了）。
 *
 * <p>为什么值得钉死：三处入口（投放口登记、上传落盘、认领）都靠这条判据决定"这份内容进不进曲库"。
 * 最要紧的一条是**读不到不等于不合格**——磁盘抖动、杀软锁文件都会让一次读取失败，
 * 把那种情况当成"不是音频"，认领那处就会把用户自己的一份好歌删掉。
 */
public class AdmissionRulesTest {

    @Test
    public void readableVorbisIsAccepted() throws Exception {
        assertEquals(AdmissionRules.Decision.ACCEPT, AdmissionRules.probe(vorbisFile()));
    }

    @Test
    public void readableButNotAudioIsRejected() throws Exception {
        File file = temp("fake.ogg");
        // 改名成 .ogg 的 mp3：扩展名对、体积对，只有内容不是可播的 Ogg
        Files.write(file.toPath(), new byte[] {'I', 'D', '3', 4, 0, 0, 0, 0, 0, 0, 0, 0});
        assertEquals("读到了却认不出 = 确定不合格",
            AdmissionRules.Decision.REJECT, AdmissionRules.probe(file));
    }

    @Test
    public void unreadableIsUndecidedNotRejected() {
        File missing = new File(System.getProperty("java.io.tmpdir"), "explainstone-admission-missing.ogg");
        missing.delete();
        assertEquals("读不到 = 判不了，不能当成不合格",
            AdmissionRules.Decision.UNDECIDED, AdmissionRules.probe(missing));
        assertEquals("没有探测结论时同样只能判不了",
            AdmissionRules.Decision.UNDECIDED, AdmissionRules.decide(null));
    }

    @Test
    public void reasonsAreStableAsciiWords() {
        // 日志里的 `why=` 不翻译（控制台编码不同，中文 grep 不到）
        assertEquals("audio", AdmissionRules.reason(AdmissionRules.Decision.ACCEPT));
        assertEquals("not-ogg", AdmissionRules.reason(AdmissionRules.Decision.REJECT));
        assertEquals("unreadable", AdmissionRules.reason(AdmissionRules.Decision.UNDECIDED));
    }

    /** 一个能被探针认成 Vorbis 的文件：一页合法页头 + 完整标识头，其余补零。 */
    private static File vorbisFile() throws IOException {
        byte[] page = new byte[64];
        page[0] = 'O';
        page[1] = 'g';
        page[2] = 'g';
        page[3] = 'S';
        page[4] = 0;            // 页版本必须是 0
        page[26] = 1;           // 段表长度
        page[27] = 30;          // 第一个包 30 字节（完整 Vorbis 标识头），且在本页内结束
        byte[] head = TestOggPages.vorbisHead();
        System.arraycopy(head, 0, page, 28, head.length);
        TestOggPages.seal(page, 58);
        File file = temp("ok.ogg");
        Files.write(file.toPath(), page);
        return file;
    }

    private static File temp(String suffix) throws IOException {
        File file = File.createTempFile("explainstone-admission", suffix);
        file.deleteOnExit();
        return file;
    }
}