package com.todo.android.core.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.todo.android.core.data.db.OpSyncState
import com.todo.android.core.data.db.TodoDatabase
import com.todo.android.core.data.repository.BackupRequiredException
import com.todo.android.core.data.repository.OpRepositoryImpl
import com.todo.android.core.data.repository.PulledOp
import com.todo.android.core.data.repository.PulledOpGroup
import com.todo.android.core.data.repository.ReauthCloudLocalChangedException
import com.todo.android.core.data.repository.ReauthCloudLocalSnapshot
import com.todo.android.core.data.repository.ReauthReceipt
import com.todo.android.core.data.repository.SyncTrigger
import com.todo.android.core.data.repository.WallClock
import com.todo.android.core.domain.EntityType
import com.todo.android.core.domain.Fields
import com.todo.android.core.domain.Hlc
import com.todo.android.core.domain.Op
import com.todo.android.core.domain.OpOperation
import com.todo.android.core.domain.OpSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OpRepositoryTest {
    private lateinit var db: TodoDatabase
    private lateinit var repository: OpRepositoryImpl
    private var now = 1_000_000L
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
            dataChangeListener = com.todo.android.core.data.repository.DataChangeListener { },
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `写入 op 后进入 pending 并推进本地 HLC`() = runBlocking {
        repository.appendOps("ws-1") { clock ->
            listOf(
                op("op-1", clock.next(), Fields.TITLE, "A"),
                op("op-2", clock.next(), Fields.TITLE, "B"),
            )
        }

        val pending = repository.pendingOps()
        assertEquals(2, pending.size)
        assertTrue("HLC 应随每次发号递增", pending[1].op.hlc.counter > pending[0].op.hlc.counter)
        assertEquals(1, syncRequests)
    }

    @Test
    fun `重复 op_id 写入保持幂等`() = runBlocking {
        val first = repository.appendOps("ws-1") { clock -> listOf(op("op-1", clock.next(), Fields.TITLE, "A")) }
        val second = repository.appendOps("ws-1") { clock -> listOf(op("op-1", clock.next(), Fields.TITLE, "A")) }

        assertEquals(first.size, second.size)
        assertEquals(1, db.opLogDao().loadAll().size)
    }

    @Test
    fun `rejected op 不参与投影`() = runBlocking {
        repository.appendOps("ws-1") { clock ->
            listOf(
                op("op-1", clock.next(), Fields.TITLE, "A"),
                op("op-2", clock.next(), Fields.TITLE, "B"),
            )
        }
        repository.markRejected("op-2", "forbidden: 当前角色无权执行此操作")

        val live = db.opLogDao().loadLive()
        assertEquals(listOf("op-1"), live.map { it.opId })
        assertEquals(1, repository.counts().rejected)
        assertNotNull(db.opLogDao().loadAll().firstOrNull { it.syncState == OpSyncState.REJECTED })
    }

    @Test
    fun `resetForAccount 在同一事务里写入新 accountKey 并保留 deviceId`() = runBlocking {
        val deviceBefore = repository.deviceId()
        repository.setSyncAccount("https://old.example|u-1")
        repository.appendOps("ws-1") { clock ->
            listOf(
                op("op-1", clock.next(), Fields.TITLE, "A"),
                op("op-2", clock.next(), Fields.TITLE, "B"),
            )
        }

        val result = repository.resetForAccount("https://new.example|u-2")

        assertEquals(2, result.removedOps)
        // 内存库没有落盘文件，backupDatabase() 返回 null；真机上是真实备份路径。
        if (result.backupPath != null) assertTrue(result.backupPath!!.isNotBlank())
        // A15：清库与记住新账户必须同时生效，否则下次登录会再清一遍。
        assertEquals("https://new.example|u-2", repository.syncAccount())
        assertEquals("deviceId 跨账号稳定，否则服务端会把同一台机当成新设备", deviceBefore, repository.deviceId())
        assertEquals(0, repository.counts().pending)
    }

    /**
     * 内存库没有落盘文件，备份走 NoDatabaseFile 分支——它**不是**失败，不许拦清库。
     *
     * 这条守的是三态语义的边界：曾经 `null` 同时表示「没库文件」和「备份失败」，
     * 修成「失败就抛异常」时如果把 NoDatabaseFile 也算失败，所有首次换账号都会被误拦。
     */
    @Test
    fun `没有库文件时清库照常进行`() = runBlocking {
        repository.appendOps("ws-1") { clock ->
            listOf(op("op-1", clock.next(), Fields.TITLE, "A"))
        }
        val result = repository.resetForAccount("https://new.example|u-2")
        assertEquals("清库应当发生", 1, result.removedOps)
        assertEquals("新账号必须记住", "https://new.example|u-2", repository.syncAccount())
        assertEquals("op 应已清空", 0, repository.counts().pending)
    }

    @Test
    fun `被拒 op 标记保留 可批量重试回队列`() = runBlocking {
        repository.appendOps("ws-1") { clock ->
            listOf(
                op("op-1", clock.next(), Fields.TITLE, "A"),
                op("op-2", clock.next(), Fields.TITLE, "B"),
            )
        }
        repository.markRejectedAll(listOf("op-2"), "forbidden: 当前角色无权执行此操作")

        assertEquals(1, repository.counts().rejected)
        assertEquals(1, repository.counts().pending)
        // A19：行还在本地，能查到失败原因。
        val rejected = repository.rejectedOps()
        assertEquals(listOf("op-2"), rejected.map { it.opId })
        assertTrue(rejected.single().error.orEmpty().contains("forbidden"))

        assertEquals(1, repository.retryRejected())
        assertEquals(0, repository.counts().rejected)
        assertEquals(2, repository.counts().pending)
    }

    @Test
    fun `pull 落库推进游标并吸收 server_hlc`() = runBlocking {
        val remote = Hlc(physicalMs = 2_000_000, counter = 3, nodeId = "srv")
        val pulled = listOf(PulledOp(op("op-remote", Hlc(2_000_000, 1, "srv"), Fields.TITLE, "远端"), 42))
        repository.applyPulled(pulled, nextSeq = 42, serverHlc = remote)

        assertEquals(42L, repository.syncCursor())
        val local = repository.currentHlc()
        assertTrue("本地 HLC 应前进到远端物理时间", local.physicalMs >= 2_000_000)
    }

    @Test
    fun `导入重复 op 全部跳过`() = runBlocking {
        val ops = listOf(op("op-1", Hlc(10, 0, "node-a"), Fields.TITLE, "A"))
        val first = repository.importOps(ops)
        val second = repository.importOps(ops)
        assertEquals(1, first.inserted)
        assertEquals(1, second.skipped)
    }

    @Test
    fun `导入备份后恢复工作区与用户指针，投影重新可见`() = runBlocking {
        // 备份里是另一套 id，模拟「清空 App 数据后再导入」。
        // 指针为空时投影按空 workspace/user 过滤，数据全在库里却一条也显示不出来。
        val backup = listOf(
            op(
                "b-ws-created", Hlc(10, 0, "old"), Fields.CREATED, "2026-11-01T09:00:00+08:00",
                EntityType.WORKSPACE, "ws-old", workspaceId = "ws-old", actorId = "u-old",
            ),
            op(
                "b-ws-name", Hlc(10, 1, "old"), Fields.NAME, "旧空间",
                EntityType.WORKSPACE, "ws-old", workspaceId = "ws-old", actorId = "u-old",
            ),
            op(
                "b-member", Hlc(10, 2, "old"), Fields.ROLE, "owner",
                EntityType.MEMBERSHIP, "ws-old:u-old", workspaceId = "ws-old", actorId = "u-old",
            ),
            op(
                "b-list-ws", Hlc(10, 3, "old"), Fields.WORKSPACE_ID, "ws-old",
                EntityType.LIST, "list-old", workspaceId = "ws-old", actorId = "u-old",
            ),
            op(
                "b-task-created", Hlc(10, 4, "old"), Fields.CREATED, "2026-11-01T10:00:00+08:00",
                EntityType.TASK, "task-old", workspaceId = "ws-old", actorId = "u-old",
            ),
            op(
                "b-task-list", Hlc(10, 5, "old"), Fields.LIST_ID, "list-old",
                EntityType.TASK, "task-old", workspaceId = "ws-old", actorId = "u-old",
            ),
        )
        assertNull("清库后工作区指针应为空", repository.activeWorkspaceId())
        assertEquals("", repository.currentUserId())

        repository.importOps(backup)

        assertEquals("ws-old", repository.activeWorkspaceId())
        assertEquals("u-old", repository.currentUserId())
        val projection = repository.observeProjection().first()
        assertEquals("ws-old", projection.activeWorkspaceId)
        assertEquals(1, projection.tasks.count { it.id == "task-old" })
        // 本地 HLC 必须追上导入历史的时钟，否则之后新写的 op 会排在旧数据之前、看起来像没生效。
        // 只比物理时间与计数器：node_id 用本机自己的设备 id，不继承备份里的旧节点。
        val hlc = repository.currentHlc()
        assertTrue("HLC 物理时间应追上导入历史，实际 ${hlc.physicalMs}", hlc.physicalMs >= 10)
        assertTrue("HLC 计数器应追上导入历史，实际 ${hlc.counter}", hlc.counter >= 5)
    }

    @Test
    fun `投影跟随 op_log 变化`() = runBlocking {
        repository.setCurrentUserId("u-1")
        repository.setActiveWorkspaceId("ws-1")
        repository.appendOps("ws-1") { clock ->
            listOf(
                op("ws-created", clock.next(), Fields.CREATED, "2026-11-01T09:00:00+08:00", EntityType.WORKSPACE, "ws-1"),
                op("ws-name", clock.next(), Fields.NAME, "我的空间", EntityType.WORKSPACE, "ws-1"),
                op("member", clock.next(), Fields.ROLE, "owner", EntityType.MEMBERSHIP, "ws-1:u-1"),
                op("list-ws", clock.next(), Fields.WORKSPACE_ID, "ws-1", EntityType.LIST, "list-1"),
                op("task-created", clock.next(), Fields.CREATED, "2026-11-01T10:00:00+08:00", EntityType.TASK, "task-1"),
                op("task-list", clock.next(), Fields.LIST_ID, "list-1", EntityType.TASK, "task-1"),
                op("task-title", clock.next(), Fields.TITLE, "写文档", EntityType.TASK, "task-1"),
            )
        }

        val projection = repository.observeProjection().first()
        assertEquals("ws-1", projection.activeWorkspaceId)
        assertEquals(listOf("写文档"), projection.tasks.map { it.title })
    }

    @Test
    fun `恢复提交完整快照并仅处理快照内的回执`() = runBlocking {
        repository.setSyncCursor(8)
        repository.appendOps("ws-1") { clock ->
            (1..105).map { op("op-$it", clock.next(), Fields.TITLE, "$it") }
        }
        val snapshot = repository.reauthPendingSnapshot()
        assertEquals(8L, snapshot.baseSeq)
        assertEquals(105, snapshot.ops.size)
        repository.appendOp("ws-1") { op("late", it.next(), Fields.TITLE, "新修改") }
        val receipts = snapshot.ops.mapIndexed { i, pending ->
            when (i) {
                0 -> ReauthReceipt(pending.op.opId, "discarded")
                1 -> ReauthReceipt(pending.op.opId, "replaced", 20, "replacement")
                2 -> ReauthReceipt(pending.op.opId, "duplicate", 21)
                else -> ReauthReceipt(pending.op.opId, "accepted", 22L + i)
            }
        }
        assertTrue(runCatching { repository.applyReauthReceipts(snapshot, receipts.dropLast(1), null) }.isFailure)
        assertTrue(runCatching {
            repository.applyReauthReceipts(snapshot, receipts.dropLast(1) + receipts.last().copy(status = "invalid"), null)
        }.isFailure)
        assertEquals(106, repository.counts().pending)
        repository.applyReauthReceipts(snapshot, receipts, Hlc(2_000_000, 0, "srv"))
        assertEquals(8L, repository.syncCursor())
        assertEquals(listOf("late"), repository.pendingOps().map { it.op.opId })
        assertEquals(null, db.opLogDao().loadById("op-1"))
        assertEquals(null, db.opLogDao().loadById("op-2"))
        assertEquals(21L, db.opLogDao().loadById("op-3")?.serverSeq)
        assertEquals(0, repository.retryRejected())
    }

    @Test
    fun `待提交行损坏时拒绝整个恢复快照`() = runBlocking {
        repository.appendOp("ws-1") { op("valid", it.next(), Fields.TITLE, "正常") }
        val row = db.opLogDao().loadAll().single()
        db.opLogDao().insertIgnore(row.copy(rowId = 0, opId = "invalid", valueJson = "{"))
        assertEquals(2, repository.counts().pending)
        assertTrue(runCatching { repository.reauthPendingSnapshot() }.isFailure)
        assertEquals(2, repository.counts().pending)
    }

    @Test
    fun `无效云端快照保留原数据 完整快照一次替换`() = runBlocking {
        repository.setSyncAccount("server|u-1")
        repository.setCurrentUserId("u-1")
        repository.setActiveWorkspaceId("old")
        repository.setSyncCursor(2)
        val device = repository.deviceId()
        repository.appendOp("ws-1") { op("local", it.next(), Fields.TITLE, "旧") }
        val cloud = PulledOp(op("cloud", Hlc(2_000_000, 2, "srv"), Fields.TITLE, "云端"), 10)
        val original = repository.reauthCloudLocalSnapshot()
        assertTrue(runCatching {
            repository.replaceFromReauthCloud(original, listOf(cloud), 9, null, "u-1", "server|u-1", listOf("ws-1"), "snapshot-token")
        }.isFailure)
        assertEquals(listOf("local"), repository.loadAllOps().map { it.opId })
        assertEquals(2L, repository.syncCursor())
        assertEquals(null, repository.reauthCloudToken())
        repository.replaceFromReauthCloud(original, listOf(cloud), 12, null, "u-1", "server|u-1", listOf("ws-1"), "snapshot-token")
        assertEquals("snapshot-token", repository.reauthCloudToken())
        repository.clearReauthCloudToken()
        assertEquals(null, repository.reauthCloudToken())
        assertEquals(listOf("cloud"), repository.loadAllOps().map { it.opId })
        assertEquals(12L, repository.syncCursor())
        assertEquals("ws-1", repository.activeWorkspaceId())
        assertEquals(device, repository.deviceId())
        assertEquals(0, repository.counts().pending)
        assertEquals(2_000_000L, repository.currentHlc().physicalMs)
    }

    @Test
    fun `备份前快照之后的操作及同步状态变化均阻止替换`() = runBlocking {
        repository.setSyncAccount("server|u-1")
        repository.setCurrentUserId("u-1")
        repository.setSyncCursor(2)
        repository.appendOp("ws-1") { op("local", it.next(), Fields.TITLE, "旧") }
        val original = repository.reauthCloudLocalSnapshot()
        repository.markRejected("local", "failed")
        suspend fun install(expected: ReauthCloudLocalSnapshot) =
            repository.replaceFromReauthCloud(expected, emptyList(), 12, null, "u-1", "server|u-1", emptyList(), "snapshot-token")
        assertTrue(runCatching { install(original) }.exceptionOrNull() is
            ReauthCloudLocalChangedException)
        val afterRejection = repository.reauthCloudLocalSnapshot()
        repository.appendOp("ws-1") { op("later", it.next(), Fields.TITLE, "新增") }
        assertTrue(runCatching { install(afterRejection) }.exceptionOrNull() is
            ReauthCloudLocalChangedException)
        assertEquals(listOf("local", "later"), repository.loadAllOps().map { it.opId })
        assertEquals(1, repository.counts().rejected)
        assertEquals(1, repository.counts().pending)
        assertEquals(2L, repository.syncCursor())
        assertEquals(null, repository.reauthCloudToken())
    }

    @Test
    fun `完整原子组整组落库并推进游标`() = runBlocking {
        val result = repository.applyPulled(
            listOf(pulled(1), pulled(2), pulled(3)),
            nextSeq = 3,
            serverHlc = null,
            groups = listOf(group(1, 3)),
        )

        assertEquals(3, result.applied)
        assertEquals(3L, repository.syncCursor())
        assertEquals(listOf("op-1", "op-2", "op-3"), repository.loadAllOps().map { it.opId }.sorted())
        assertEquals(listOf("g-1"), result.installedGroups.map { it.groupId })
        assertTrue(result.incompleteGroups.isEmpty())
    }

    @Test
    fun `组内缺一条时整组不落库且游标不前进`() = runBlocking {
        val result = repository.applyPulled(
            listOf(pulled(1), pulled(3)),
            nextSeq = 3,
            serverHlc = null,
            groups = listOf(group(1, 3)),
        )

        assertEquals(0, result.applied)
        assertEquals(0L, repository.syncCursor())
        assertTrue("组内任何一条都不许落库", repository.loadAllOps().isEmpty())
        assertEquals(listOf("g-1"), result.incompleteGroups.map { it.groupId })
    }

    @Test
    fun `重复拉取同一完整组幂等`() = runBlocking {
        val ops = listOf(pulled(1), pulled(2), pulled(3))
        val groups = listOf(group(1, 3))

        repository.applyPulled(ops, nextSeq = 3, serverHlc = null, groups = groups)
        val second = repository.applyPulled(ops, nextSeq = 3, serverHlc = null, groups = groups)

        assertEquals("本地已有同一 op_id，重复投递不应重复写入", 0, second.applied)
        assertEquals(3, repository.loadAllOps().size)
        assertEquals(3L, repository.syncCursor())
    }

    @Test
    fun `混合页里普通 op 与完整组同批落库`() = runBlocking {
        val result = repository.applyPulled(
            listOf(pulled(1), pulled(2), pulled(3), pulled(4)),
            nextSeq = 4,
            serverHlc = null,
            groups = listOf(group(2, 4)),
        )

        assertEquals(4, result.applied)
        assertEquals(4L, repository.syncCursor())
        assertEquals(
            listOf("op-1", "op-2", "op-3", "op-4"),
            repository.loadAllOps().map { it.opId }.sorted(),
        )
    }

    @Test
    fun `旧服务端不返回 groups 时行为不变`() = runBlocking {
        val result = repository.applyPulled(listOf(pulled(5), pulled(6)), nextSeq = 6, serverHlc = null)

        assertEquals(2, result.applied)
        assertEquals(6L, repository.syncCursor())
        assertTrue(result.installedGroups.isEmpty())
        assertTrue(result.incompleteGroups.isEmpty())
    }

    @Test
    fun `不完整组之前的安全前缀照常落库且游标不越过组`() = runBlocking {
        val result = repository.applyPulled(
            listOf(pulled(1), pulled(2), pulled(3), pulled(5)),
            nextSeq = 5,
            serverHlc = null,
            groups = listOf(group(2, 5)),
        )

        assertEquals(1, result.applied)
        assertEquals(1L, repository.syncCursor())
        assertEquals(listOf("op-1"), repository.loadAllOps().map { it.opId })
    }

    private fun pulled(seq: Long): PulledOp = PulledOp(
        op = op("op-$seq", Hlc(seq, 0, "srv"), Fields.TITLE, "v-$seq"),
        seq = seq,
    )

    private fun group(start: Long, end: Long): PulledOpGroup = PulledOpGroup(
        groupId = "g-$start",
        workspaceId = "ws-1",
        kind = "task_tree",
        startSeq = start,
        endSeq = end,
        opCount = (end - start + 1).toInt(),
    )

    private fun op(
        opId: String,
        hlc: Hlc,
        field: String,
        value: String,
        entityType: EntityType = EntityType.TASK,
        entityId: String = "task-1",
        workspaceId: String = "ws-1",
        actorId: String = "u-1",
    ): Op = Op(
        opId = opId,
        workspaceId = workspaceId,
        entityType = entityType,
        entityId = entityId,
        actorId = actorId,
        deviceId = "dev-1",
        operation = OpOperation.SET,
        field = field,
        value = JsonPrimitive(value),
        hlc = hlc,
        source = OpSource.HUMAN,
    )
}
