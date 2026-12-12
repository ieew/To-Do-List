package com.todo.android.core.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.todo.android.core.data.db.TodoDatabase
import com.todo.android.core.data.repository.DataChangeListener
import com.todo.android.core.data.repository.OpRepositoryImpl
import com.todo.android.core.data.repository.SyncTrigger
import com.todo.android.core.data.repository.TaskCommands
import com.todo.android.core.data.repository.WallClock
import com.todo.android.core.domain.BranchMove
import com.todo.android.core.domain.BranchOrdering
import com.todo.android.core.domain.DomainError
import com.todo.android.core.domain.Fields
import com.todo.android.core.domain.TaskItem
import com.todo.android.core.domain.WorkspaceProjection
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 复杂任务树命令的本地写入语义。
 *
 * 断言全部落在投影上：命令只负责写 op，树形、启停与进度由核心投影推导，
 * 这样测试覆盖的是「命令 + 投影」的真实链路，而不是命令内部的实现细节。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TaskTreeCommandsTest {
    private lateinit var db: TodoDatabase
    private lateinit var repository: OpRepositoryImpl
    private lateinit var commands: TaskCommands
    private var now = 1_762_000_000_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, TodoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = OpRepositoryImpl(
            context = context,
            db = db,
            opLogDao = db.opLogDao(),
            metaDao = db.metaDao(),
            preferenceDao = db.preferenceDao(),
            localPrefDao = db.localPrefDao(),
            localHlcDao = db.localHlcDao(),
            wallClock = WallClock { now },
            syncTrigger = SyncTrigger { },
            dataChangeListener = DataChangeListener { },
        )
        commands = TaskCommands(repository, WallClock { now })
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `绑定父任务再解除归属时保留任务 ID 与清单`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "设备维护")
        val child = newTask(workspace, "更换备件")
        val before = task(workspace, child)

        commands.setParent(child, workspace, parent)

        val bound = task(workspace, child)
        assertEquals(child, bound.id)
        assertEquals(parent, bound.parentId)
        assertEquals(before.listId, bound.listId)
        assertEquals(before.startAt, bound.startAt)
        assertEquals(before.status, bound.status)
        assertEquals(1, task(workspace, parent).progressTotal)

        // 解绑写 null：任务回到顶层，其余字段不动。
        commands.setParent(child, workspace, null)

        val detached = task(workspace, child)
        assertNull(detached.parentId)
        assertNull(detached.parentTaskId)
        assertEquals(before.listId, detached.listId)
        assertEquals(before.startAt, detached.startAt)
    }

    @Test
    fun `移动父任务时已有子树跟随`() = runBlocking {
        val workspace = createWorkspace()
        val root = newTask(workspace, "根")
        val middle = newTask(workspace, "中")
        val leaf = newTask(workspace, "叶")
        commands.setParent(middle, workspace, root)
        commands.setParent(leaf, workspace, middle)

        val other = newTask(workspace, "另一棵")
        commands.setParent(middle, workspace, other)

        assertEquals(other, task(workspace, middle).parentId)
        // 叶子只认自己的父引用，跟着 middle 一起移动。
        assertEquals(middle, task(workspace, leaf).parentId)
        assertEquals(0, task(workspace, root).progressTotal)
    }

    @Test
    fun `父归属拒绝自己与自己的后代`() = runBlocking {
        val workspace = createWorkspace()
        val root = newTask(workspace, "根")
        val child = newTask(workspace, "子")
        commands.setParent(child, workspace, root)

        conflicts("parent_cycle") { commands.setParent(root, workspace, root) }
        conflicts("parent_cycle") { commands.setParent(root, workspace, child) }
        conflicts("task_missing") { commands.setParent(root, workspace, "task-not-exist") }
    }

    @Test
    fun `关闭分支后有效启用状态传播且进度不计入`() = runBlocking {
        val workspace = createWorkspace()
        val root = newTask(workspace, "根")
        val child = newTask(workspace, "子")
        val grandChild = newTask(workspace, "孙")
        commands.setParent(child, workspace, root)
        commands.setParent(grandChild, workspace, child)
        commands.setDone(grandChild, workspace, true)
        assertEquals(1, task(workspace, child).progressTotal)
        assertEquals(1, task(workspace, child).progressDone)

        commands.setBranchEnabled(child, workspace, false)

        val closed = task(workspace, child)
        assertFalse(closed.branchEnabled)
        assertFalse(closed.effectiveEnabled)
        // 下级继承关闭；但自身开关仍是启用，恢复父分支后不会被误开启成别的状态。
        assertFalse(task(workspace, grandChild).effectiveEnabled)
        assertTrue(task(workspace, grandChild).branchEnabled)
        // 关闭的完整子任务不进分母。
        assertEquals(0, task(workspace, root).progressTotal)

        commands.setBranchEnabled(child, workspace, true)
        assertTrue(task(workspace, child).effectiveEnabled)
        assertEquals(1, task(workspace, root).progressTotal)
    }

    @Test
    fun `提升清单步骤为完整子任务继承文字完成状态与位置`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "耗材检查")
        commands.addSubtask(parent, workspace, "核对库存", 3.5)
        commands.addSubtask(parent, workspace, "补货登记", 4.5)
        val step = requireNotNull(task(workspace, parent).subtasks.firstOrNull { it.text == "核对库存" })
        commands.setSubtaskDone(parent, workspace, step.id, true)

        val promoted = commands.promoteSubtask(parent, workspace, step.id)

        val child = task(workspace, promoted)
        assertEquals("核对库存", child.title)
        assertEquals("done", child.status)
        assertEquals(parent, child.parentId)
        assertEquals(3.5, child.branchOrder, 0.0001)
        assertTrue(task(workspace, parent).subtasks.none { it.id == step.id })
        // 剩下一条步骤仍然留在父任务的 checklist 里。
        assertEquals(listOf("补货登记"), task(workspace, parent).subtasks.map { it.text })

        // 同一提升命令重试：返回原任务 ID，不重复创建。
        val again = commands.promoteSubtask(parent, workspace, step.id)
        assertEquals(promoted, again)
    }

    @Test
    fun `提升已被移除的步骤返回可识别冲突`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        commands.addSubtask(parent, workspace, "步骤", 1.0)
        val step = requireNotNull(task(workspace, parent).subtasks.firstOrNull())
        commands.deleteSubtask(parent, workspace, step.id)

        conflicts("subtask_changed") { commands.promoteSubtask(parent, workspace, step.id) }
    }

    @Test
    fun `只删当前任务时直属子任务提升一级`() = runBlocking {
        val workspace = createWorkspace()
        val root = newTask(workspace, "根")
        val middle = newTask(workspace, "中")
        val leaf = newTask(workspace, "叶")
        commands.setParent(middle, workspace, root)
        commands.setParent(leaf, workspace, middle)

        commands.deleteBranch(middle, workspace, TaskCommands.BranchDeleteMode.PromoteChildren, setOf(leaf))

        assertEquals(root, task(workspace, leaf).parentId)
        assertNull(projection(workspace).tasks.firstOrNull { it.id == middle })
    }

    @Test
    fun `删除整棵分支时子树一起墓碑`() = runBlocking {
        val workspace = createWorkspace()
        val root = newTask(workspace, "根")
        val middle = newTask(workspace, "中")
        val leaf = newTask(workspace, "叶")
        commands.setParent(middle, workspace, root)
        commands.setParent(leaf, workspace, middle)

        commands.deleteBranch(middle, workspace, TaskCommands.BranchDeleteMode.Cascade, setOf(leaf))

        val aliveIds = projection(workspace).tasks.map { it.id }.toSet()
        assertEquals(setOf(root), aliveIds intersect setOf(root, middle, leaf))
        // 父任务仍在，子树整体消失后它的进度分母回到 0。
        assertEquals(0, task(workspace, root).progressTotal)
    }

    @Test
    fun `直属子任务集合不一致时报结构冲突`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        val child = newTask(workspace, "子")
        commands.setParent(child, workspace, parent)

        // 界面看到的是「没有子任务」，但另一台设备已经挂上去了：拒绝按过期结构删除。
        conflicts("task_tree_conflict") {
            commands.deleteBranch(parent, workspace, TaskCommands.BranchDeleteMode.Cascade, emptySet())
        }
        assertNotNull(projection(workspace).tasks.firstOrNull { it.id == child })
        assertNotNull(projection(workspace).tasks.firstOrNull { it.id == parent })
    }

    @Test
    fun `任务默认视图可设置与清除且拒绝未知值`() = runBlocking {
        val workspace = createWorkspace()
        val taskId = newTask(workspace, "复杂任务")

        commands.setBranchViewDefault(taskId, workspace, "graph")
        assertEquals("graph", task(workspace, taskId).branchViewDefault)

        commands.setBranchViewDefault(taskId, workspace, null)
        assertNull(task(workspace, taskId).branchViewDefault)

        conflicts("invalid_value") { commands.setBranchViewDefault(taskId, workspace, "timeline") }
    }

    @Test
    fun `创建时直接挂到父任务下`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        val child = commands.createTask(
            workspaceId = workspace,
            listId = "$workspace-today",
            title = "子",
            startAtIso = "2026-01-01T09:00:00+08:00",
            dueAtIso = "2026-01-02T09:00:00+08:00",
            parentTaskId = parent,
            branchOrder = 7.0,
        )

        val created = task(workspace, child)
        assertEquals(parent, created.parentId)
        assertEquals(7.0, created.branchOrder, 0.0001)
        assertEquals(1, task(workspace, parent).progressTotal)
    }

    @Test
    fun `树命令不写重演保留字段`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        val child = newTask(workspace, "子")
        commands.setParent(child, workspace, parent)
        commands.setBranchEnabled(child, workspace, false)
        commands.setBranchViewDefault(parent, workspace, "list")
        commands.addSubtask(parent, workspace, "步骤", 1.0)
        val step = requireNotNull(task(workspace, parent).subtasks.firstOrNull { it.text == "步骤" })
        commands.promoteSubtask(parent, workspace, step.id)

        assertTrue(repository.loadAllOps().none { it.field == Fields.RECURRENCE_RUN_ID })
    }

    // -----------------------------------------------------------------
    // 父详情子项排序
    // -----------------------------------------------------------------

    @Test
    fun `上移一步取相邻两个兄弟的中间值`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        val first = childTask(workspace, parent, "第一", 1.0)
        val second = childTask(workspace, parent, "第二", 2.0)
        val third = childTask(workspace, parent, "第三", 3.0)

        move(workspace, parent, "task:$third", BranchMove.UP)

        assertEquals(1.5, task(workspace, third).branchOrder, 0.0001)
        assertEquals(
            listOf("task:$first", "task:$third", "task:$second"),
            childKeys(workspace, parent),
        )
    }

    @Test
    fun `置顶取新首位之前与置底取新末位之后`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        val first = childTask(workspace, parent, "第一", 1.0)
        val second = childTask(workspace, parent, "第二", 2.0)
        val third = childTask(workspace, parent, "第三", 3.0)

        move(workspace, parent, "task:$third", BranchMove.TOP)
        // 新首位之前的落点：原来的第一个位置再减 1。
        assertEquals(0.0, task(workspace, third).branchOrder, 0.0001)
        assertEquals(
            listOf("task:$third", "task:$first", "task:$second"),
            childKeys(workspace, parent),
        )

        move(workspace, parent, "task:$third", BranchMove.BOTTOM)
        // 新末位之后的落点：原来的最后一个位置再加 1。
        assertEquals(3.0, task(workspace, third).branchOrder, 0.0001)
        assertEquals(
            listOf("task:$first", "task:$second", "task:$third"),
            childKeys(workspace, parent),
        )
    }

    @Test
    fun `相邻差值小于 1e-6 时对该父节点直接子项批量等距重排`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        val first = childTask(workspace, parent, "第一", 1.0)
        val second = childTask(workspace, parent, "第二", 1.0000001)
        val third = childTask(workspace, parent, "第三", 1.0000002)

        move(workspace, parent, "task:$third", BranchMove.UP)

        // 中间值精度不足：整层按当前全序重排成 0,1,2，后续还能继续插入。
        assertEquals(0.0, task(workspace, first).branchOrder, 0.0001)
        assertEquals(1.0, task(workspace, third).branchOrder, 0.0001)
        assertEquals(2.0, task(workspace, second).branchOrder, 0.0001)
        assertEquals(
            listOf("task:$first", "task:$third", "task:$second"),
            childKeys(workspace, parent),
        )
    }

    @Test
    fun `同一位置清单步骤排在完整子任务之前`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        commands.addSubtask(parent, workspace, "步骤", 1.0)
        val step = requireNotNull(task(workspace, parent).subtasks.firstOrNull { it.text == "步骤" })
        val branch = childTask(workspace, parent, "子任务", 1.0)

        assertEquals(
            listOf("step:$parent:${step.id}", "task:$branch"),
            childKeys(workspace, parent),
        )
    }

    @Test
    fun `同位置重排后清单步骤仍在最前`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        commands.addSubtask(parent, workspace, "步骤", 1.0)
        childTask(workspace, parent, "第一", 1.0)
        childTask(workspace, parent, "第二", 1.0)

        // 同位置时两个任务之间按 ID 打破平局，顺序不确定：先取实际末位再移动。
        val before = childKeys(workspace, parent)
        val last = before.last()
        move(workspace, parent, last, BranchMove.UP)

        // 三个子项同位置：移动触发整层等距重排，步骤（kind 更小）仍占最前。
        val children = BranchOrdering.directChildren(
            task(workspace, parent),
            projection(workspace).tasks,
        )
        assertEquals(listOf(0.0, 1.0, 2.0), children.map { it.position })
        assertTrue(children.first().key.startsWith("step:$parent:"))
        assertEquals(1, children.indexOfFirst { it.key == last })
        assertEquals(before.sorted(), children.map { it.key }.sorted())
    }

    @Test
    fun `拖到指定下标只提交一次命令拿到目标顺序`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        val first = childTask(workspace, parent, "第一", 1.0)
        val second = childTask(workspace, parent, "第二", 2.0)
        val third = childTask(workspace, parent, "第三", 3.0)
        val fourth = childTask(workspace, parent, "第四", 4.0)

        // 末位拖到最前：一次命令（一批 op）就得到目标顺序，不靠连续三次上移。
        moveTo(workspace, parent, "task:$fourth", 0)
        assertEquals(
            listOf("task:$fourth", "task:$first", "task:$second", "task:$third"),
            childKeys(workspace, parent),
        )
        assertEquals(0.0, task(workspace, fourth).branchOrder, 0.0001)

        // 再拖回第 2 位：取前后兄弟的中间值，其它项位置不变。
        moveTo(workspace, parent, "task:$fourth", 1)
        assertEquals(
            listOf("task:$first", "task:$fourth", "task:$second", "task:$third"),
            childKeys(workspace, parent),
        )
        assertEquals(1.5, task(workspace, fourth).branchOrder, 0.0001)
        assertEquals(2.0, task(workspace, second).branchOrder, 0.0001)
    }

    @Test
    fun `拖到当前位置不写 op`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        val first = childTask(workspace, parent, "第一", 1.0)
        childTask(workspace, parent, "第二", 2.0)

        val ops = commands.moveBranchChild(
            parentTaskId = parent,
            workspaceId = workspace,
            childKey = "task:$first",
            targetIndex = 0,
            expectedSiblings = childKeys(workspace, parent),
        )

        assertTrue(ops.isEmpty())
        assertEquals(1.0, task(workspace, first).branchOrder, 0.0001)
    }

    @Test
    fun `拖拽落点与当前投影不一致时报结构冲突`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        childTask(workspace, parent, "第一", 1.0)
        childTask(workspace, parent, "第二", 2.0)
        // 界面拿着旧顺序松手：另一端已经加了一个子项。
        val stale = childKeys(workspace, parent)
        val third = childTask(workspace, parent, "第三", 3.0)

        conflicts("task_tree_conflict") {
            commands.moveBranchChild(
                parentTaskId = parent,
                workspaceId = workspace,
                childKey = "task:$third",
                targetIndex = 0,
                expectedSiblings = stale,
            )
        }
    }

    @Test
    fun `移动清单步骤写到步骤自己的顺序字段`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        commands.addSubtask(parent, workspace, "步骤一", 1.0)
        commands.addSubtask(parent, workspace, "步骤二", 2.0)
        val steps = task(workspace, parent).subtasks
        val second = requireNotNull(steps.firstOrNull { it.text == "步骤二" })

        move(workspace, parent, "step:$parent:${second.id}", BranchMove.UP)

        val ordered = task(workspace, parent).subtasks.sortedBy { it.order }
        // 上移到首位：取新首位之前的位置，写的是 `__subtask:<id>:order`。
        assertEquals(listOf("步骤二", "步骤一"), ordered.map { it.text })
        assertEquals(0.0, ordered.first().order, 0.0001)
    }

    @Test
    fun `子项结构已变化时移动命令报结构冲突`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        val first = childTask(workspace, parent, "第一", 1.0)
        val second = childTask(workspace, parent, "第二", 2.0)

        // 提交时只看到一项：另一端刚加过子项，命令必须拒绝而不是按过期顺序移动。
        conflicts("task_tree_conflict") {
            commands.moveBranchChild(
                parentTaskId = parent,
                workspaceId = workspace,
                childKey = "task:$second",
                move = BranchMove.UP,
                expectedSiblings = listOf("task:$first"),
            )
        }
    }

    @Test
    fun `已经在边界时移动不写 op`() = runBlocking {
        val workspace = createWorkspace()
        val parent = newTask(workspace, "父")
        val only = childTask(workspace, parent, "唯一", 1.0)
        val before = repository.loadAllOps().size

        val ops = commands.moveBranchChild(
            parentTaskId = parent,
            workspaceId = workspace,
            childKey = "task:$only",
            move = BranchMove.TOP,
            expectedSiblings = listOf("task:$only"),
        )

        assertTrue(ops.isEmpty())
        assertEquals(before, repository.loadAllOps().size)
    }

    private suspend fun createWorkspace(name: String = "我的空间"): String {
        repository.setCurrentUserId("local-user")
        return commands.createWorkspace(name, "local-user")
    }

    private suspend fun newTask(workspaceId: String, title: String): String = commands.createTask(
        workspaceId = workspaceId,
        listId = "$workspaceId-today",
        title = title,
        startAtIso = "2026-01-01T09:00:00+08:00",
        dueAtIso = "2026-01-08T09:00:00+08:00",
    )

    private suspend fun projection(workspaceId: String): WorkspaceProjection =
        repository.loadWorkspaceProjection(workspaceId)

    /** 在父任务下直接建一个完整子任务，位置用 [branchOrder] 指定。 */
    private suspend fun childTask(
        workspaceId: String,
        parentId: String,
        title: String,
        branchOrder: Double,
    ): String = commands.createTask(
        workspaceId = workspaceId,
        listId = "$workspaceId-today",
        title = title,
        startAtIso = "2026-01-01T09:00:00+08:00",
        dueAtIso = "2026-01-08T09:00:00+08:00",
        parentTaskId = parentId,
        branchOrder = branchOrder,
    )

    /** 父详情里直接子项的全序 key，与界面、命令共用同一套规则。 */
    private suspend fun childKeys(workspaceId: String, parentId: String): List<String> =
        BranchOrdering.directChildren(task(workspaceId, parentId), projection(workspaceId).tasks)
            .map { it.key }

    /** 按界面提交的方式移动：`expectedSiblings` 取移动前的直接子项顺序。 */
    private suspend fun move(
        workspaceId: String,
        parentId: String,
        childKey: String,
        move: BranchMove,
    ) {
        commands.moveBranchChild(
            parentTaskId = parentId,
            workspaceId = workspaceId,
            childKey = childKey,
            move = move,
            expectedSiblings = childKeys(workspaceId, parentId),
        )
    }

    /** 按拖拽落点提交：目标下标是同级全序里的位置。 */
    private suspend fun moveTo(
        workspaceId: String,
        parentId: String,
        childKey: String,
        targetIndex: Int,
    ) {
        commands.moveBranchChild(
            parentTaskId = parentId,
            workspaceId = workspaceId,
            childKey = childKey,
            targetIndex = targetIndex,
            expectedSiblings = childKeys(workspaceId, parentId),
        )
    }

    private suspend fun task(workspaceId: String, taskId: String): TaskItem =
        requireNotNull(projection(workspaceId).tasks.firstOrNull { it.id == taskId }) { "投影里没有任务 $taskId" }

    /** 断言命令抛出指定 code 的领域冲突；其它异常一律让测试失败。 */
    private suspend fun conflicts(code: String, action: suspend () -> Unit) {
        try {
            action()
            fail("应抛出 $code 领域冲突")
        } catch (error: DomainError.Terminal.TaskTreeConflict) {
            assertEquals(code, error.code)
            assertFalse(error.retryable)
        } catch (error: DomainError.Terminal.InvalidValue) {
            assertEquals(code, error.code)
        }
    }
}
