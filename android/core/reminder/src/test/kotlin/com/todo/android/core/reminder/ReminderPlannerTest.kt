package com.todo.android.core.reminder

import com.todo.android.core.domain.EntityType
import com.todo.android.core.domain.Fields
import com.todo.android.core.domain.Hlc
import com.todo.android.core.domain.Op
import com.todo.android.core.domain.OpOperation
import com.todo.android.core.domain.OpSource
import com.todo.android.core.domain.Projection
import com.todo.android.core.domain.WorkspaceProjection
import java.time.OffsetDateTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地提醒的候选与投递判定。
 *
 * 全部用纯函数验证：父分支关闭后子任务不候选且要求取消预约，重新启用后按原有
 * 补发窗口恢复；「自身关闭」与「祖先关闭」两种来源都必须被有效状态过滤掉。
 */
class ReminderPlannerTest {
    private val workspaceId = "ws-1"
    private val userId = "u-1"
    private val remindAtMs = OffsetDateTime.parse("2026-01-01T10:00:00+08:00").toInstant().toEpochMilli()
    private val catchUpWindowMs = 30L * 60_000L

    @Test
    fun `关闭父分支后子任务不候选并取消已有预约`() {
        val projection = projectionOf(
            parentClosed = true,
            childRemindAt = "2026-01-01T10:00:00+08:00",
        )
        val child = projection.tasks.first { it.id == "child" }

        // 子任务自己是开着的，但祖先关闭 → 有效状态为关闭。
        assertTrue(child.branchEnabled)
        assertFalse(child.effectiveEnabled)

        val plan = planOf(projection, nowMs = remindAtMs - 60_000L, local = emptyMap())

        val entry = plan.entries.first { it.taskId == "child" }
        assertEquals(ReminderDecision.Cancel(remindAtMs), entry.decision)
    }

    @Test
    fun `重新启用父分支后按原时间恢复预约`() {
        val projection = projectionOf(
            parentClosed = false,
            childRemindAt = "2026-01-01T10:00:00+08:00",
        )
        val child = projection.tasks.first { it.id == "child" }
        assertTrue(child.effectiveEnabled)

        val plan = planOf(projection, nowMs = remindAtMs - 60_000L, local = emptyMap())

        val entry = plan.entries.first { it.taskId == "child" }
        // 原时间与幂等键都不变：lead=0 时直接在 remind_at 响铃。
        assertEquals(ReminderDecision.Schedule(remindAtMs, remindAtMs), entry.decision)
    }

    @Test
    fun `自身关闭与祖先关闭都不候选`() {
        val projection = projectionOf(
            parentClosed = true,
            childRemindAt = "2026-01-01T10:00:00+08:00",
            selfClosed = true,
        )
        val plan = planOf(projection, nowMs = remindAtMs - 60_000L, local = emptyMap())

        // 自身关闭：分支开关为 false、有效状态也是 false。
        val self = projection.tasks.first { it.id == "self-closed" }
        assertFalse(self.branchEnabled)
        assertFalse(self.effectiveEnabled)
        assertEquals(
            ReminderDecision.Cancel(remindAtMs),
            plan.entries.first { it.taskId == "self-closed" }.decision,
        )

        // 祖先关闭：自身开着，但有效状态仍是 false。
        val underClosedParent = projection.tasks.first { it.id == "child" }
        assertTrue(underClosedParent.branchEnabled)
        assertFalse(underClosedParent.effectiveEnabled)
        assertEquals(
            ReminderDecision.Cancel(remindAtMs),
            plan.entries.first { it.taskId == "child" }.decision,
        )
    }

    @Test
    fun `关闭期间不补发也不写已发送记录，恢复后仍在窗口内补发`() {
        val closed = projectionOf(parentClosed = true, childRemindAt = "2026-01-01T10:00:00+08:00")
        // 已过点 5 分钟：如果分支开着，就会落进补发窗口。
        val nowMs = remindAtMs + 5 * 60_000L
        val closedPlan = planOf(closed, nowMs, emptyMap())
        assertEquals(
            ReminderDecision.Cancel(remindAtMs),
            closedPlan.entries.first { it.taskId == "child" }.decision,
        )

        // 恢复后账本里没有「已发送」，于是仍按补发窗口补发一条。
        val reopened = projectionOf(parentClosed = false, childRemindAt = "2026-01-01T10:00:00+08:00")
        val reopenedPlan = planOf(reopened, nowMs, emptyMap())
        assertEquals(
            ReminderDecision.CatchUp(remindAtMs),
            reopenedPlan.entries.first { it.taskId == "child" }.decision,
        )
    }

    @Test
    fun `已发送过的同一时间不再重复预约`() {
        val projection = projectionOf(parentClosed = false, childRemindAt = "2026-01-01T10:00:00+08:00")
        val plan = planOf(
            projection,
            nowMs = remindAtMs - 60_000L,
            local = mapOf("child" to LocalReminderState(lastFiredAt = remindAtMs)),
        )

        assertTrue(plan.entries.none { it.taskId == "child" })
    }

    @Test
    fun `超出补发窗口只记账不弹窗`() {
        val projection = projectionOf(parentClosed = false, childRemindAt = "2026-01-01T10:00:00+08:00")
        val nowMs = remindAtMs + catchUpWindowMs + 60_000L
        val plan = planOf(projection, nowMs, emptyMap())

        assertEquals(
            ReminderDecision.MarkFired(remindAtMs),
            plan.entries.first { it.taskId == "child" }.decision,
        )
    }

    @Test
    fun `稍后提醒优先于补发窗口`() {
        val projection = projectionOf(parentClosed = false, childRemindAt = "2026-01-01T10:00:00+08:00")
        val snoozeUntil = remindAtMs + 10 * 60_000L
        val plan = planOf(
            projection,
            nowMs = remindAtMs + 5 * 60_000L,
            local = mapOf("child" to LocalReminderState(snoozeUntil = snoozeUntil)),
        )

        assertEquals(
            ReminderDecision.Schedule(snoozeUntil, remindAtMs),
            plan.entries.first { it.taskId == "child" }.decision,
        )
    }

    @Test
    fun `已完成任务取消预约`() {
        val projection = projectionOf(
            parentClosed = false,
            childRemindAt = "2026-01-01T10:00:00+08:00",
            childDone = true,
        )
        val plan = planOf(projection, remindAtMs - 60_000L, emptyMap())

        assertEquals(
            ReminderDecision.Cancel(remindAtMs),
            plan.entries.first { it.taskId == "child" }.decision,
        )
    }

    // -----------------------------------------------------------------
    // 测试脚手架：用真实投影构造任务树，确保「祖先关闭」不是手工捏造的字段
    // -----------------------------------------------------------------

    private fun planOf(
        projection: WorkspaceProjection,
        nowMs: Long,
        local: Map<String, LocalReminderState>,
    ): ReminderPlan = ReminderPlanner.plan(
        tasks = projection.withRemindTimestamps().tasks,
        local = local,
        nowMs = nowMs,
        leadMs = 0L,
        catchUpWindowMs = catchUpWindowMs,
        notificationsEnabled = true,
        canNotify = true,
        inDnd = false,
    )

    /**
     * 补上提醒毫秒值。
     *
     * 领域投影只保留 ISO 字符串（时间解析是数据层的职责，见 `ProjectionTimestamps`），
     * 测试在这里等价地补一次，避免为解析细节引入 Android 依赖。
     */
    private fun WorkspaceProjection.withRemindTimestamps(): WorkspaceProjection = copy(
        tasks = tasks.map { task ->
            task.copy(
                remindAtMs = task.remindAt?.let {
                    OffsetDateTime.parse(it).toInstant().toEpochMilli()
                },
            )
        },
    )

    /**
     * 构造「父 → 子」两层任务树。
     *
     * [parentClosed] 为 true 时只关父任务自己的开关，子任务保持开启：子任务的
     * `effectiveEnabled` 必须由投影派生为 false，这正是「祖先关闭」的来源。
     */
    private fun projectionOf(
        parentClosed: Boolean,
        childRemindAt: String,
        selfClosed: Boolean = false,
        childDone: Boolean = false,
    ): WorkspaceProjection {
        val ops = baseOps() + buildList {
            addAll(taskOps("parent", "设备维护", "2026-01-01T10:00:00+08:00", physicalMs = 100))
            if (parentClosed) {
                add(op("parent-enabled", EntityType.TASK, "parent", Fields.BRANCH_ENABLED, bool(false), 110))
            }
            addAll(
                taskOps(
                    id = "child",
                    title = "更换备件",
                    remindAt = childRemindAt,
                    parentId = "parent",
                    physicalMs = 200,
                ),
            )
            if (childDone) {
                add(op("child-status", EntityType.TASK, "child", Fields.STATUS, str("done"), 210))
            }
            if (selfClosed) {
                addAll(taskOps("self-closed", "耗材检查", childRemindAt, physicalMs = 300))
                add(op("self-enabled", EntityType.TASK, "self-closed", Fields.BRANCH_ENABLED, bool(false), 310))
            }
        }
        return Projection.build(ops, workspaceId, userId)
    }

    private fun baseOps(): List<Op> = listOf(
        op("ws-created", EntityType.WORKSPACE, workspaceId, Fields.CREATED, str("2026-01-01T00:00:00+08:00"), 1),
        op("ws-name", EntityType.WORKSPACE, workspaceId, Fields.NAME, str("我的空间"), 2),
        op("member-role", EntityType.MEMBERSHIP, "$workspaceId:$userId", Fields.ROLE, str("owner"), 3),
        op("list-created", EntityType.LIST, "list-work", Fields.CREATED, str("2026-01-01T00:00:00+08:00"), 4),
        op("list-ws", EntityType.LIST, "list-work", Fields.WORKSPACE_ID, str(workspaceId), 5),
        op("list-name", EntityType.LIST, "list-work", Fields.NAME, str("工作"), 6),
        op("list-order", EntityType.LIST, "list-work", Fields.ORDER, num(0.0), 7),
    )

    private fun taskOps(
        id: String,
        title: String,
        remindAt: String,
        parentId: String? = null,
        physicalMs: Long,
    ): List<Op> = buildList {
        add(op("$id-created", EntityType.TASK, id, Fields.CREATED, str("2026-01-01T00:00:00+08:00"), physicalMs))
        add(op("$id-title", EntityType.TASK, id, Fields.TITLE, str(title), physicalMs + 1))
        add(op("$id-list", EntityType.TASK, id, Fields.LIST_ID, str("list-work"), physicalMs + 2))
        add(op("$id-start", EntityType.TASK, id, Fields.START_AT, str("2026-01-01T09:00:00+08:00"), physicalMs + 3))
        add(op("$id-remind", EntityType.TASK, id, Fields.REMIND_AT, str(remindAt), physicalMs + 4))
        if (parentId != null) {
            add(op("$id-parent", EntityType.TASK, id, Fields.PARENT_TASK_ID, str(parentId), physicalMs + 5))
        }
    }

    private fun op(
        opId: String,
        entityType: EntityType,
        entityId: String,
        field: String,
        value: JsonElement,
        physicalMs: Long,
        operation: OpOperation = OpOperation.SET,
    ): Op = Op(
        opId = opId,
        workspaceId = workspaceId,
        entityType = entityType,
        entityId = entityId,
        actorId = userId,
        deviceId = "dev-1",
        operation = operation,
        field = field,
        value = value,
        hlc = Hlc(physicalMs = physicalMs, counter = 0, nodeId = "node-a"),
        source = OpSource.HUMAN,
    )

    private fun str(value: String): JsonElement = JsonPrimitive(value)

    private fun num(value: Double): JsonElement = JsonPrimitive(value)

    private fun bool(value: Boolean): JsonElement = JsonPrimitive(value)
}
