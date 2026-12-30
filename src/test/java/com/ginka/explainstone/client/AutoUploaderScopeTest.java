package com.ginka.explainstone.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * U47-C4：自动上传“本会话处理过”的记录按服务器作用域隔离——A 服、B 服与本地互不影响，
 * 切服保留别服记录。
 */
public class AutoUploaderScopeTest {

    private static final String SCOPE_A = "mp/a.example/25565";
    private static final String SCOPE_B = "mp/b.example/25565";
    private static final String SCOPE_LOCAL = "local";

    private File file;

    @Before
    public void setUp() throws Exception {
        LocalMusicIndex.resetForTest();
        file = File.createTempFile("explainstone-auto-scope", ".ogg");
    }

    @After
    public void tearDown() {
        if (file != null) {
            file.delete();
        }
        LocalMusicIndex.resetForTest();
    }

    private String sessionKey() {
        return file.getName() + "|" + file.length() + "|" + file.lastModified();
    }

    @Test
    public void handledKeyDiffersByScope() {
        String sessionKey = "song.ogg|100|200";
        assertFalse(AutoUploader.handledKey(SCOPE_A, sessionKey)
            .equals(AutoUploader.handledKey(SCOPE_B, sessionKey)));
        assertFalse(AutoUploader.handledKey(SCOPE_A, sessionKey)
            .equals(AutoUploader.handledKey(SCOPE_LOCAL, sessionKey)));
        assertEquals("同一作用域同一文件得到同一个键",
            AutoUploader.handledKey(SCOPE_A, sessionKey),
            AutoUploader.handledKey(SCOPE_A, sessionKey));
    }

    @Test
    public void markHandledOnlyAffectsCurrentScope() {
        String key = sessionKey();
        LocalMusicIndex.setActiveScope(SCOPE_A);
        AutoUploader.markHandled(file);
        assertTrue("A 服应记下", AutoUploader.isHandled(SCOPE_A, key));
        assertFalse("B 服不受影响", AutoUploader.isHandled(SCOPE_B, key));
        assertFalse("本地不受影响", AutoUploader.isHandled(SCOPE_LOCAL, key));

        LocalMusicIndex.setActiveScope(SCOPE_B);
        AutoUploader.markHandled(file);
        assertTrue("B 服记下", AutoUploader.isHandled(SCOPE_B, key));
        assertTrue("切服保留 A 服记录", AutoUploader.isHandled(SCOPE_A, key));
        assertFalse("本地仍不受影响", AutoUploader.isHandled(SCOPE_LOCAL, key));
    }

    @Test
    public void markHandledWithoutScopeDoesNotRecord() {
        String key = sessionKey();
        LocalMusicIndex.setActiveScope(null);
        AutoUploader.markHandled(file);
        assertFalse(AutoUploader.isHandled(SCOPE_A, key));
        assertFalse(AutoUploader.isHandled(SCOPE_B, key));
        assertFalse(AutoUploader.isHandled(SCOPE_LOCAL, key));
    }
}
