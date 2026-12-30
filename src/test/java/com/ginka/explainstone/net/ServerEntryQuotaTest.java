package com.ginka.explainstone.net;

import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.ginka.explainstone.testutil.SourceTree;

/**
 * 服务端入口的额度契约：{@code server/ServerPackets} 的每个 C→S 落点都必须扣某一种额度
 * （直接写 {@code ChunkBudget.allow*}、畸形分支交给 {@code dropMalformed} 在内部补扣，
 * 或交给 {@code PacketSpeakerAction.apply} 在 handle 开头扣）。
 *
 * <p>与 {@code arch.ImportRulesTest} 同理：这里读源码文本，不启动服务端。新增一个 C→S 包时
 * 忘了扣额度，在一个人就能刷满主线程的网络入口上是回归；让它当场红，而不是等审计。
 */
public class ServerEntryQuotaTest {

    private static final File SOURCE =
        new File(SourceTree.mainJava(), "com/ginka/explainstone/server/ServerPackets.java");

    @Test
    public void everyServerSinkConsumesSomeQuota() throws IOException {
        String source = readUtf8(SOURCE);
        List<String> blocks = new ArrayList<String>();
        int from = 0;
        while (true) {
            int at = source.indexOf("PacketRouter.bindServer(", from);
            if (at < 0) {
                break;
            }
            int next = source.indexOf("PacketRouter.bindServer(", at + 1);
            blocks.add(next < 0 ? source.substring(at) : source.substring(at, next));
            from = at + 1;
        }
        assertTrue("没扫到 ServerPackets 的落点登记，工作目录是 "
            + new File(".").getAbsolutePath(), blocks.size() >= 10);
        for (String block : blocks) {
            boolean guarded = block.contains("ChunkBudget.allow")
                || block.contains("dropMalformed(player,")
                || block.contains("PacketSpeakerAction.apply(");
            assertTrue("有 C→S 落点没有扣额度：" + block.substring(0, Math.min(120, block.length())),
                guarded);
        }
    }

    private static String readUtf8(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
    }
}
