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
import com.todo.android.core.domain.EntityType
import com.todo.android.core.domain.Fields
import com.todo.android.core.domain.OpOperation
import com.todo.android.core.domain.OpSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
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
 * 服务端 `_is_number` 要求 `|order| <= 1e9`；早期实现拿 epoch 毫秒（约 1.7e12）当 order，
 * 会让整条 task 的 op 全部被拒，并在响应解析阶段把 App 打闪退。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TaskCommandsTest {
    private lateinit var db: TodoDatabase
    private lateinit var repository: OpRepositoryImpl
    private lateinit var commands: TaskCommands
    private var now = 1_762_000_000_000L
    private var syncRequests = 0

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
            syncTrigger = SyncTrigger { syncRequests++ },
            dataChangeListener = DataChangeListener { },
        )
        commands = TaskCommands(repository, WallClock { now })
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `新建任务的 order 在服务端允许范围内`() = runBlocking {
        val taskId = create("刷牙")
        val raw = orderOf(taskId)
        assertTrue("order 必须在 ±1e9 之内，实际 $raw", kotlin.math.abs(raw) <= 1_000_000_000.0)
    }

    @Test
    fun `连续创建的任务 order 递增`() = runBlocking {
        val first = orderOf(create("A"))
        val second = orderOf(create("B"))
        assertEquals(1.0, second - first, 0.0001)
    }

    @Test
    fun `新工作区仅创建两个与 Windows 一致的预设标签`() = runBlocking {
        val workspace = createWorkspace()
        val projection = repository.loadWorkspaceProjection(workspace)
        val tags = projection.tags.filter { it.kind == "tag" }.associateBy { it.name }
        assertEquals(setOf("重要", "本周"), tags.keys)
        assertEquals(listOf("#FEF2F2", "#DC2626"), tags.getValue("重要").let { listOf(it.bg, it.fg) })
        assertEquals(listOf("#FEF3C7", "#B45309"), tags.getValue("本周").let { listOf(it.bg, it.fg) })
        assertTrue(tags.values.all { it.showInSidebar == true })
        assertEquals(setOf("工作", "生活", "学习"), projection.tags.filter { it.kind == "category" }.map { it.name }.toSet())
        assertEquals(1, syncRequests)
    }

    @Test
    fun `同批创建标签并支持改名配色与侧栏显隐`() = runBlocking {
        val workspace = createWorkspace()
        val tag = commands.createTag(workspace, "  日常  ")
        val ops = repository.loadAllOps().filter { it.entityId == tag }
        assertEquals(listOf(Fields.CREATED, Fields.WORKSPACE_ID, Fields.NAME, Fields.BG, Fields.FG, Fields.SHOW_IN_SIDEBAR), ops.map { it.field })
        assertTrue(ops.all { it.entityType == EntityType.TAG && it.workspaceId == workspace && it.operation == OpOperation.SET && it.source == OpSource.HUMAN })
        assertEquals(JsonPrimitive(workspace), ops[1].value)
        val initial = requireNotNull(repository.loadWorkspaceProjection(workspace).tagById(tag))
        assertEquals("日常", initial.name)
        assertEquals("tag", initial.kind)
        assertEquals("#EFF6FF", initial.bg)
        assertEquals("#2563EB", initial.fg)
        assertEquals(true, initial.showInSidebar)
        assertEquals(2, syncRequests)

        commands.renameTag(tag, workspace, "  稍后  ")
        commands.setTagSidebarVisible(tag, workspace, false)
        commands.setTagColors(tag, workspace, "  #abcdef  ", "transparent")
        val updated = requireNotNull(repository.loadWorkspaceProjection(workspace).tagById(tag))
        assertEquals("稍后", updated.name)
        assertEquals(false, updated.showInSidebar)
        assertEquals("#abcdef", updated.bg)
        assertEquals("transparent", updated.fg)
        assertEquals(5, syncRequests)
        commands.setTagSidebarVisible(tag, workspace, true)
        assertEquals(true, repository.loadWorkspaceProjection(workspace).tagById(tag)?.showInSidebar)
    }

    @Test
    fun `标签删除只写墓碑且恢复后关联仍在`() = runBlocking {
        val workspace = createWorkspace()
        val tag = commands.createTag(workspace, "项目")
        val beforeCreate = syncRequests
        val task = commands.createTask(
            workspace, "$workspace-work", "快速新建", "2026-01-01T09:00:00+08:00", "2026-01-08T09:00:00+08:00",
            tagIds = listOf(tag, tag),
        )
        assertEquals(beforeCreate + 1, syncRequests)
        val beforeDelete = repository.loadAllOps()
        val adds = beforeDelete.filter { it.entityId == task && it.field == Fields.TAG }
        assertEquals(listOf(JsonPrimitive("$workspace-work"), JsonPrimitive(tag)), adds.map { it.value })
        assertTrue(adds.all { it.operation == OpOperation.ADD })

        commands.deleteTag(tag, workspace)
        val afterDelete = repository.loadAllOps()
        assertEquals(beforeDelete, afterDelete.dropLast(1))
        val tombstone = afterDelete.last()
        assertEquals(tag, tombstone.entityId)
        assertEquals(Fields.DELETED, tombstone.field)
        assertEquals(JsonPrimitive(true), tombstone.value)
        val deleted = repository.loadWorkspaceProjection(workspace)
        assertNull(deleted.tagById(tag))
        assertEquals(listOf(tag), deleted.tasks.single { it.id == task }.tagIds)
        rejected { commands.renameTag(tag, workspace, "不可重命名") }
        rejected {
            commands.createTask(workspace, "$workspace-work", "失败", "", "", tagIds = listOf(tag))
        }
        assertEquals(afterDelete, repository.loadAllOps())
        repository.appendOp(workspace) { clock ->
            tombstone.copy(opId = "op-restore-label", value = JsonPrimitive(false), hlc = clock.next())
        }
        val restored = repository.loadWorkspaceProjection(workspace)
        assertNotNull(restored.tagById(tag))
        assertEquals(listOf(tag), restored.tasks.single { it.id == task }.tagIds)
    }

    @Test
    fun `拒绝跨工作区与分类目标且不追加操作`() = runBlocking {
        val first = createWorkspace("空间一")
        val tag = commands.createTag(first, "项目")
        val second = createWorkspace("空间二")
        val existing = repository.loadAllOps()
        for ((workspace, id) in listOf(second to tag, first to "$first-work", "不存在" to tag)) {
            rejected { commands.renameTag(id, workspace, "不应写入") }
            rejected { commands.setTagSidebarVisible(id, workspace, false) }
            rejected { commands.setTagColors(id, workspace, "#FFFFFF", "#000000") }
            rejected { commands.deleteTag(id, workspace) }
            rejected { commands.createTask(workspace, "$workspace-work", "失败", "", "", tagIds = listOf(id)) }
        }
        rejected { commands.createTag("不存在", "失败") }
        assertEquals(existing, repository.loadAllOps())
        commands.renameTag(tag, first, "明确指定空间")
        assertEquals(second, repository.activeWorkspaceId())
        assertEquals("明确指定空间", repository.loadWorkspaceProjection(first).tagById(tag)?.name)
        assertNull(repository.loadWorkspaceProjection(second).tagById(tag))
    }

    @Test
    fun `标签名称遵守 Unicode 字符上限且非法配色不会部分提交`() = runBlocking {
        val workspace = createWorkspace()
        val tag = commands.createTag(workspace, "😀".repeat(60))
        val before = repository.loadAllOps()
        rejected { commands.createTag(workspace, "　 ") }
        rejected { commands.createTag(workspace, "😀".repeat(61)) }
        rejected { commands.renameTag(tag, workspace, " ") }
        rejected { commands.renameTag(tag, workspace, "字".repeat(61)) }
        rejected { commands.setTagColors(tag, workspace, "#F0F0F0", "red") }
        assertEquals(before, repository.loadAllOps())
    }

    @Test
    fun `编辑者只能修改普通标签属性而观察者不能写入`() = runBlocking {
        val workspace = createWorkspace()
        val tag = commands.createTag(workspace, "项目")
        val ownerMembership = repository.loadAllOps().single { it.entityType == EntityType.MEMBERSHIP }
        suspend fun changeRole(role: String) = repository.appendOp(workspace) { clock ->
            ownerMembership.copy(opId = "op-role-$role", value = JsonPrimitive(role), hlc = clock.next())
        }
        changeRole("editor")
        commands.renameTag(tag, workspace, "可编辑")
        commands.setTagSidebarVisible(tag, workspace, false)
        commands.setTagColors(tag, workspace, "#F0F0F0", "#000000")
        val asEditor = repository.loadAllOps()
        rejected { commands.createTag(workspace, "禁止") }
        rejected { commands.deleteTag(tag, workspace) }
        assertEquals(asEditor, repository.loadAllOps())
        changeRole("viewer")
        val asViewer = repository.loadAllOps()
        rejected { commands.createTag(workspace, "禁止") }
        rejected { commands.renameTag(tag, workspace, "禁止") }
        rejected { commands.setTagSidebarVisible(tag, workspace, true) }
        rejected { commands.setTagColors(tag, workspace, "#FFFFFF", "#000000") }
        rejected { commands.deleteTag(tag, workspace) }
        assertEquals(asViewer, repository.loadAllOps())
    }

    private suspend fun rejected(action: suspend () -> Unit) {
        try {
            action()
            fail("应拒绝命令")
        } catch (_: IllegalArgumentException) {
            // 预检失败不能追加任何 op。
        }
    }

    private suspend fun createWorkspace(name: String = "我的空间"): String {
        repository.setCurrentUserId("local-user")
        return commands.createWorkspace(name, "local-user")
    }

    private suspend fun create(title: String): String = commands.createTask(
        workspaceId = "ws-1",
        listId = "ws-1-today",
        title = title,
        startAtIso = "2026-01-01T09:00:00+08:00",
        dueAtIso = "2026-01-08T09:00:00+08:00",
    )

    private suspend fun orderOf(taskId: String): Double {
        val op = repository.loadAllOps().first { it.entityId == taskId && it.field == Fields.ORDER }
        return (op.value as JsonPrimitive).content.toDouble()
    }
}
