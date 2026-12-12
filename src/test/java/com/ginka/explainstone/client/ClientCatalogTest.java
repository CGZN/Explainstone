package com.ginka.explainstone.client;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link ClientCatalog} 里唯一能脱离 Minecraft 单测的判据：**这份整份列表算不算"版本倒退"**。
 *
 * <p>为什么这条判据要紧：服务端的基线在闸状态（索引丢了 / 读不出来）下会把内存表清空重读，
 * 这时它会发一份版本为 0 的空目录。客户端若照单全收，玩家眼前的目录会被整片
 * 抹掉，界面上每一首都成「已不在目录」——用户实测的那个 bug。这里钉住"第一次拿到"与
 * "版本倒退"的边界。
 */
public class ClientCatalogTest {

    @Test
    public void firstListIsNeverARewind() {
        // 手上什么都没有：无论对方版本是 0 还是 11，那都是第一份，必须收下
        assertFalse(ClientCatalog.isRewind(ClientCatalog.UNKNOWN, 0));
        assertFalse(ClientCatalog.isRewind(ClientCatalog.UNKNOWN, 11));
    }

    @Test
    public void olderVersionIsARewind() {
        assertTrue(ClientCatalog.isRewind(11, 0));
        assertTrue(ClientCatalog.isRewind(11, 10));
        // 同版重复到达（登录补推 + 自己去要）与正常前进都不算倒退
        assertFalse(ClientCatalog.isRewind(11, 11));
        assertFalse(ClientCatalog.isRewind(11, 12));
    }

    @Test
    public void sentinelVersionsAreNotARewind() {
        // 负数不是真实版本（服务端的哨兵），不该因此丢掉一份合法列表
        assertFalse(ClientCatalog.isRewind(11, -1));
        assertFalse(ClientCatalog.isRewind(11, -2));
    }
}
