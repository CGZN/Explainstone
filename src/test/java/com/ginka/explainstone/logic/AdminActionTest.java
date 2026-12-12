package com.ginka.explainstone.logic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;

/** 动作表：名字唯一、找不到就返回 null、门槛与 PLAN §4.8 一致。 */
public class AdminActionTest {

    @Test
    public void idsAreUnique() {
        Set<String> seen = new HashSet<String>();
        for (AdminAction action : AdminAction.values()) {
            assertTrue("重复的动作标识: " + action.id(), seen.add(action.id()));
        }
    }

    @Test
    public void lookupIsCaseInsensitive() {
        assertEquals(AdminAction.PURGE_DROP, AdminAction.byId("purge"));
        assertEquals(AdminAction.PURGE_DROP, AdminAction.byId("PURGE"));
        assertEquals(AdminAction.WHOAMI, AdminAction.byId("WhoAmI"));
    }

    @Test
    public void unknownLookupReturnsNull() {
        // 认不出来必须明确返回 null：静默回落成"随便挑一个动作"比拒绝危险得多
        assertNull(AdminAction.byId("delete-everything"));
        assertNull(AdminAction.byId(""));
        assertNull(AdminAction.byId(null));
    }

    @Test
    public void readOnlyActionsNeedNoPermission() {
        assertEquals(0, AdminAction.WHOAMI.minLevel());
        assertEquals(0, AdminAction.DROP_USAGE.minLevel());
    }

    @Test
    public void destructiveActionsNeedOp() {
        // purge 只给管理员：普通玩家发这个动作会被直接拒绝，没有"删自己的"降级形态
        assertEquals(AdminAction.OP_LEVEL, AdminAction.PURGE_DROP.minLevel());
        // delete 是唯一能让一首歌从列表里消失的动作，同样只给管理员
        assertEquals(AdminAction.OP_LEVEL, AdminAction.DELETE_TRACK.minLevel());
        assertEquals(2, AdminAction.OP_LEVEL);
    }

    @Test
    public void deleteIsReachableById() {
        // 命令与包都靠 id 找动作：拼错一个字母就是"没有这个管理动作"，删不掉也看不出来
        assertEquals(AdminAction.DELETE_TRACK, AdminAction.byId("delete"));
        assertEquals(AdminAction.DELETE_TRACK, AdminAction.byId("DELETE"));
        // 简写也认：玩家侧 `/es del` 是另一件事（改方块列表），但 `/es server del` 想的就是"删一首"
        assertEquals(AdminAction.DELETE_TRACK, AdminAction.byId("del"));
        assertEquals(AdminAction.DELETE_TRACK, AdminAction.byId("DEL"));
    }

    @Test
    public void rescanIsReachableAndNeedsOp() {
        // 4.3.9：手动重扫会改变"列表里出现什么"（登记新文件 / 摘死条目），与下架同级
        assertEquals(AdminAction.RESCAN, AdminAction.byId("rescan"));
        assertEquals(AdminAction.RESCAN, AdminAction.byId("RESCAN"));
        assertEquals(AdminAction.OP_LEVEL, AdminAction.RESCAN.minLevel());
    }

    @Test
    public void adoptIsReachableAndNeedsOp() {
        // 4.3.10：认领写的是索引本身（没有索引时的唯一出路），门槛只能与下架同级
        assertEquals(AdminAction.ADOPT, AdminAction.byId("adopt"));
        assertEquals(AdminAction.ADOPT, AdminAction.byId("ADOPT"));
        assertEquals(AdminAction.OP_LEVEL, AdminAction.ADOPT.minLevel());
        // 不是别名：`adopt` 只能拼成这一个词，别把别人的拼写错误悄悄当成认领
        assertNull(AdminAction.byId("adoptstore"));
    }

    @Test
    public void resultFailureClassification() {
        // 审计按这个分类选日志级别：拒绝/参数错/失败才算"没做成"
        assertFalse(AdminResult.OK.isFailure());
        assertFalse(AdminResult.NEED_CONFIRM.isFailure());
        assertFalse(AdminResult.NOTHING_TO_DO.isFailure());
        assertTrue(AdminResult.DENIED.isFailure());
        assertTrue(AdminResult.BAD_ARG.isFailure());
        assertTrue(AdminResult.FAILED.isFailure());
        assertTrue(AdminResult.UNKNOWN_ACTION.isFailure());
    }

    // ---- 补全表：唯一来源 ----

    @Test
    public void completionsCoverEveryIdPlusAlias() {
        List<String> names = AdminAction.completions();
        for (AdminAction action : AdminAction.values()) {
            assertTrue("补全缺 " + action.id(), names.contains(action.id()));
        }
        // 简写也要补得出来：玩家敲过 del 就回不去了
        assertTrue(names.contains(AdminAction.ALIAS_DELETE));
    }

    @Test
    public void everyCompletionResolvesToAnAction() {
        // 补全里出现的每个名字都必须能被 byId 解析，否则 Tab 出来的东西敲回车是"未知动作"
        for (String name : AdminAction.completions()) {
            assertTrue("补全里有解析不出的名字：" + name, AdminAction.byId(name) != null);
        }
    }

    @Test
    public void completionsHaveNoDuplicates() {
        List<String> names = AdminAction.completions();
        assertEquals(names.size(), new HashSet<String>(names).size());
    }
}
