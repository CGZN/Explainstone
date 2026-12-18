package com.ginka.explainstone.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.UUID;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;

import com.ginka.explainstone.testutil.ConfigDirRule;

import org.junit.ClassRule;

/**
 * 讲解石操作包（{@code PacketSpeakerAction}）的每玩家每 tick 限速：所有动作共用同一只桶。
 */
public class ChunkBudgetTest {

    @ClassRule
    public static final ConfigDirRule CONFIG = new ConfigDirRule();

    private static final UUID ALICE = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID BOB = UUID.fromString("00000000-0000-0000-0000-000000000002");

    @Before
    public void setUp() {
        ChunkBudget.reset();
    }

    @AfterClass
    public static void tearDown() {
        ChunkBudget.reset();
    }

    @Test
    public void speakerActionIsCappedPerTickAndRefillsNextTick() {
        ChunkBudget.tick();
        for (int i = 0; i < 8; i++) {
            assertTrue("第 " + (i + 1) + " 条应放行", ChunkBudget.allowSpeakerAction(ALICE));
        }
        assertFalse("同一 tick 第 9 条应被限速丢弃", ChunkBudget.allowSpeakerAction(ALICE));

        ChunkBudget.tick();
        assertTrue("下一 tick 额度应重新给满", ChunkBudget.allowSpeakerAction(ALICE));
    }

    @Test
    public void budgetsArePerPlayer() {
        ChunkBudget.tick();
        for (int i = 0; i < 8; i++) {
            assertTrue(ChunkBudget.allowSpeakerAction(ALICE));
        }
        assertFalse(ChunkBudget.allowSpeakerAction(ALICE));
        assertTrue("另一个玩家不应被别人的超额连坐", ChunkBudget.allowSpeakerAction(BOB));
    }

    @Test
    public void forgetClearsWindowImmediately() {
        ChunkBudget.tick();
        for (int i = 0; i < 8; i++) {
            assertTrue(ChunkBudget.allowSpeakerAction(ALICE));
        }
        assertFalse(ChunkBudget.allowSpeakerAction(ALICE));
        ChunkBudget.forget(ALICE);
        assertTrue("下线重连应重新从满额度开始", ChunkBudget.allowSpeakerAction(ALICE));
    }

    @Test
    public void resetClearsAllWindowsAndTick() {
        ChunkBudget.tick();
        for (int i = 0; i < 8; i++) {
            assertTrue(ChunkBudget.allowSpeakerAction(ALICE));
        }
        assertFalse(ChunkBudget.allowSpeakerAction(ALICE));
        ChunkBudget.reset();
        assertTrue(ChunkBudget.allowSpeakerAction(ALICE));
    }

    @Test
    public void metaAdminAndInboundBudgetsAreSeparateAndRefillPerTick() {
        ChunkBudget.tick();
        for (int i = 0; i < 8; i++) {
            assertTrue("元数据请求第 " + (i + 1) + " 条应放行", ChunkBudget.allowMeta(ALICE));
        }
        assertFalse("元数据请求第 9 条应被限速", ChunkBudget.allowMeta(ALICE));
        assertTrue("元数据窗口用满不影响管理动作", ChunkBudget.allowAdmin(ALICE));
        assertTrue(ChunkBudget.allowAdmin(ALICE));
        assertFalse("管理动作第 3 条应被限速", ChunkBudget.allowAdmin(ALICE));
        for (int i = 0; i < 256; i++) {
            assertTrue("入口总闸第 " + (i + 1) + " 个包应放行", ChunkBudget.allowInbound(ALICE));
        }
        assertFalse("入口总闸第 257 个包应被限速", ChunkBudget.allowInbound(ALICE));
        assertTrue("另一个玩家不受连坐", ChunkBudget.allowMeta(BOB));

        ChunkBudget.tick();
        assertTrue("下一 tick 元数据额度恢复", ChunkBudget.allowMeta(ALICE));
        assertTrue("下一 tick 管理动作额度恢复", ChunkBudget.allowAdmin(ALICE));
        assertTrue("下一 tick 入口总闸恢复", ChunkBudget.allowInbound(ALICE));
        for (int i = 0; i < 7; i++) {
            assertTrue(ChunkBudget.allowMeta(ALICE));
        }
        assertFalse(ChunkBudget.allowMeta(ALICE));
        ChunkBudget.forget(ALICE);
        assertTrue("下线重连：元数据窗口清掉", ChunkBudget.allowMeta(ALICE));
    }

    @Test
    public void listResponseBudgetCapsCountAndBytesTogether() {
        ChunkBudget.tick();
        assertTrue(ChunkBudget.allowListResponse(ALICE, 100_000));
        assertFalse("100k + 40k 超过 128k 字节额度：拒绝且不扣条数",
            ChunkBudget.allowListResponse(ALICE, 40_000));
        assertTrue("上一次字节不足没扣掉第二条名额，20k 应放行（共 120k）",
            ChunkBudget.allowListResponse(ALICE, 20_000));
        assertFalse("两条额度用满，第 3 条拒绝", ChunkBudget.allowListResponse(ALICE, 1));
        assertTrue("每玩家独立：另一个玩家满额度", ChunkBudget.allowListResponse(BOB, 100_000));

        ChunkBudget.tick();
        assertTrue("下一 tick 字节与条数一起恢复", ChunkBudget.allowListResponse(ALICE, 120_000));
        assertFalse("120k 之后只剩 11k 字节，第 2 条 12k 拒绝",
            ChunkBudget.allowListResponse(ALICE, 12_000));
        ChunkBudget.reset();
        assertTrue("reset 清空名单响应窗口", ChunkBudget.allowListResponse(ALICE, 120_000));
    }

    @Test
    public void catalogFullThrottlesSameVersionButAllowsVersionChange() {
        assertTrue(ChunkBudget.allowCatalogFull(ALICE, 5, 1000L));
        assertFalse("同版本 1 秒内重发整份目录应退避",
            ChunkBudget.allowCatalogFull(ALICE, 5, 1999L));
        assertTrue("满 1 秒后允许再发", ChunkBudget.allowCatalogFull(ALICE, 5, 2000L));
        assertTrue("目录真的升版：立即放行", ChunkBudget.allowCatalogFull(ALICE, 6, 2001L));
        assertTrue("每个玩家独立计数", ChunkBudget.allowCatalogFull(BOB, 6, 2002L));
        ChunkBudget.forget(ALICE);
        assertTrue("下线后清掉记录", ChunkBudget.allowCatalogFull(ALICE, 6, 2003L));
    }
}
