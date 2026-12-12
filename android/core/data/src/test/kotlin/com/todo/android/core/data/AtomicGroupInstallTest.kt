package com.todo.android.core.data

import com.todo.android.core.data.repository.AtomicGroupInstall
import com.todo.android.core.data.repository.PulledOp
import com.todo.android.core.data.repository.PulledOpGroup
import com.todo.android.core.domain.EntityType
import com.todo.android.core.domain.Fields
import com.todo.android.core.domain.Hlc
import com.todo.android.core.domain.Op
import com.todo.android.core.domain.OpOperation
import com.todo.android.core.domain.OpSource
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 整组安装计划器：纯计算，不依赖 Room。
 *
 * 这些用例锁住两条不能退让的约束：组不完整时组内 op 一条都不许落库、游标不许越过组起点。
 */
class AtomicGroupInstallTest {
    @Test
    fun `完整组整组进入安装集并推进游标`() {
        val plan = AtomicGroupInstall.plan(
            ops = listOf(pulled(1), pulled(2), pulled(3)),
            groups = listOf(group(1, 3)),
            sinceSeq = 0,
            nextSeq = 3,
        )

        assertEquals(listOf(1L, 2L, 3L), plan.installable.map { it.seq })
        assertEquals(3L, plan.cursor)
        assertEquals(listOf("g-1"), plan.completeGroups.map { it.groupId })
        assertTrue(plan.incompleteGroups.isEmpty())
    }

    @Test
    fun `组内缺一条时整组不写且游标不前进`() {
        val plan = AtomicGroupInstall.plan(
            ops = listOf(pulled(1), pulled(3)),
            groups = listOf(group(1, 3)),
            sinceSeq = 0,
            nextSeq = 3,
        )

        assertTrue("组内 op 一条都不能落库", plan.installable.isEmpty())
        assertEquals("游标必须停在组起点之前", 0L, plan.cursor)
        assertEquals(listOf("g-1"), plan.incompleteGroups.map { it.groupId })
        assertTrue(plan.completeGroups.isEmpty())
    }

    @Test
    fun `混合页只安装不完整组之前的普通 op`() {
        // 1 是常 op，2..5 是组且缺 4 → 只有 1 能提交，游标停在 1。
        val plan = AtomicGroupInstall.plan(
            ops = listOf(pulled(1), pulled(2), pulled(3), pulled(5)),
            groups = listOf(group(2, 5)),
            sinceSeq = 0,
            nextSeq = 5,
        )

        assertEquals(listOf(1L), plan.installable.map { it.seq })
        assertEquals(1L, plan.cursor)
        assertEquals(listOf("g-2"), plan.incompleteGroups.map { it.groupId })
    }

    @Test
    fun `多个组时前面的完整组照常安装，停在第一个不完整组之前`() {
        val plan = AtomicGroupInstall.plan(
            ops = listOf(pulled(1), pulled(2), pulled(3), pulled(4), pulled(5)),
            groups = listOf(group(1, 3, id = "g-a"), group(4, 6, id = "g-b")),
            sinceSeq = 0,
            nextSeq = 6,
        )

        assertEquals(listOf(1L, 2L, 3L), plan.installable.map { it.seq })
        assertEquals(3L, plan.cursor)
        assertEquals(listOf("g-a"), plan.completeGroups.map { it.groupId })
        assertEquals(listOf("g-b"), plan.incompleteGroups.map { it.groupId })
    }

    @Test
    fun `旧服务端没有 groups 时逐条安装且游标按 next_seq 推进`() {
        val ops = listOf(pulled(7), pulled(8))
        val plan = AtomicGroupInstall.plan(ops, emptyList(), sinceSeq = 6, nextSeq = 8)

        assertEquals(ops, plan.installable)
        assertEquals(8L, plan.cursor)
        assertTrue(plan.completeGroups.isEmpty())
        assertTrue(plan.incompleteGroups.isEmpty())
    }

    @Test
    fun `游标不因计划而回退`() {
        // 游标已经在 10：组起点 11 缺条目时，游标保持在 10 而不是被算成 10 以下。
        val plan = AtomicGroupInstall.plan(
            ops = listOf(pulled(11)),
            groups = listOf(group(11, 12)),
            sinceSeq = 10,
            nextSeq = 12,
        )

        assertEquals(10L, plan.cursor)
        assertTrue(plan.installable.isEmpty())
    }

    @Test
    fun `op_count 与区间长度矛盾时判为不完整`() {
        val plan = AtomicGroupInstall.plan(
            ops = listOf(pulled(1), pulled(2), pulled(3)),
            groups = listOf(group(1, 3, opCount = 4)),
            sinceSeq = 0,
            nextSeq = 3,
        )

        assertTrue(plan.installable.isEmpty())
        assertEquals(0L, plan.cursor)
        assertEquals(1, plan.incompleteGroups.size)
    }

    @Test
    fun `异常区间视为不完整而不是普通 op`() {
        val plan = AtomicGroupInstall.plan(
            ops = listOf(pulled(1), pulled(2)),
            groups = listOf(group(2, 1)),
            sinceSeq = 0,
            nextSeq = 2,
        )

        assertEquals(listOf(1L), plan.installable.map { it.seq })
        assertEquals(1L, plan.cursor)
        assertEquals(1, plan.incompleteGroups.size)
    }

    private fun pulled(seq: Long, opId: String = "op-$seq"): PulledOp = PulledOp(
        op = Op(
            opId = opId,
            workspaceId = "ws-1",
            entityType = EntityType.TASK,
            entityId = "task-1",
            actorId = "u-1",
            deviceId = "dev-1",
            operation = OpOperation.SET,
            field = Fields.TITLE,
            value = JsonPrimitive("v-$seq"),
            hlc = Hlc(seq, 0, "dev-1"),
            source = OpSource.HUMAN,
        ),
        seq = seq,
    )

    private fun group(
        start: Long,
        end: Long,
        opCount: Int = (end - start + 1).toInt(),
        id: String = "g-$start",
    ): PulledOpGroup = PulledOpGroup(
        groupId = id,
        workspaceId = "ws-1",
        kind = "task_tree",
        startSeq = start,
        endSeq = end,
        opCount = opCount,
    )
}
