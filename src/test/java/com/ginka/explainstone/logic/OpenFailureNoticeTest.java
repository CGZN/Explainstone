package com.ginka.explainstone.logic;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

/**
 * "本设备打不开某个文件"这条提示的去重。
 *
 * <p>为什么要去重：打开失败会按退避反复重试（同一份文件每隔 10 秒、20 秒、40 秒……试一次），
 * 每次都提示就是刷屏；一次都不提示又等于没修——玩家还是只看到"正在播放"却没声音。
 */
public class OpenFailureNoticeTest {

    @After
    public void tearDown() {
        OpenFailureNotice.reset();
    }

    @Test
    public void sameTrackAndReasonOnlyNotifiesOnce() {
        assertTrue("第一次要提示", OpenFailureNotice.firstTime("a.ogg", "打不开"));
        assertFalse("同一首、同一原因不再提示", OpenFailureNotice.firstTime("a.ogg", "打不开"));
        assertTrue("另一首是另一件事", OpenFailureNotice.firstTime("b.ogg", "打不开"));
        assertTrue("原因变了要再提示一次", OpenFailureNotice.firstTime("a.ogg", "内容坏了"));
    }

    @Test
    public void emptyInputNeverNotifies() {
        assertFalse(OpenFailureNotice.firstTime(null, "打不开"));
        assertFalse(OpenFailureNotice.firstTime("", "打不开"));
        assertFalse(OpenFailureNotice.firstTime("a.ogg", null));
        assertFalse(OpenFailureNotice.firstTime("a.ogg", ""));
    }

    @Test
    public void resetClearsHistorySoNewSessionNotifiesAgain() {
        assertTrue(OpenFailureNotice.firstTime("a.ogg", "打不开"));
        OpenFailureNotice.reset();
        assertTrue("换会话后应当再报一次", OpenFailureNotice.firstTime("a.ogg", "打不开"));
    }
}
