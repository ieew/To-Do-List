package com.todo.android.core.sync

import com.todo.android.core.data.repository.OpRepository
import com.todo.android.core.data.repository.PullInstallResult
import com.todo.android.core.data.repository.PulledOp
import com.todo.android.core.data.repository.PulledOpGroup
import com.todo.android.core.domain.DomainError
import com.todo.android.core.network.wire.PullResponse
import com.todo.android.core.network.wire.WireHlc
import com.todo.android.core.network.wire.WireOpIn
import com.todo.android.core.network.wire.WirePullGroup
import java.lang.reflect.Proxy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * pull 页的整组安装协调：重拉节奏、领域错误，以及旧服务端兼容。
 *
 * 数据层「不写半组、游标不越过组」由 core:data 的用例用真实 Room 验证，
 * 这里用动态代理替身只验证协调器交给数据层的参数与重拉决策。
 */
class AtomicGroupPullInstallerTest {
    @Test
    fun `完整组只调用一次整组安装并返回已安装条数`() = runTest {
        val repo = FakeRepository(installed(applied = 3, cursor = 3, groups = listOf(wireGroup(1, 3))))
        val outcome = AtomicGroupPullInstaller(repo.proxy).install(
            page(seqs = listOf(1, 2, 3), group = wireGroup(1, 3), nextSeq = 3),
        )

        assertTrue(outcome is PullOutcome.Installed)
        assertEquals(3, (outcome as PullOutcome.Installed).applied)
        assertEquals("整组只应触发一次安装调用", 1, repo.calls.size)
        assertEquals(listOf(1L, 2L, 3L), repo.calls.single().ops.map { it.seq })
        assertEquals(listOf("g-1"), repo.calls.single().groups.map { it.groupId })
        assertEquals(3L, repo.calls.single().nextSeq)
    }

    @Test
    fun `组不完整时返回重拉并带上不完整组`() = runTest {
        val repo = FakeRepository(incomplete(cursor = 0, group = wireGroup(1, 3)))
        val outcome = AtomicGroupPullInstaller(repo.proxy).install(
            page(seqs = listOf(1, 3), group = wireGroup(1, 3), nextSeq = 3),
        )

        assertTrue(outcome is PullOutcome.Repull)
        val repull = outcome as PullOutcome.Repull
        assertEquals("游标停在组起点之前", 0L, repull.cursor)
        assertEquals(listOf("g-1"), repull.incomplete.map { it.groupId })
        assertEquals("不完整时不逐条重试，只整组安装一次", 1, repo.calls.size)
    }

    @Test
    fun `连续不完整超过上限抛出可识别领域错误`() = runTest {
        val repo = FakeRepository(incomplete(cursor = 0, group = wireGroup(1, 3)))
        val installer = AtomicGroupPullInstaller(repo.proxy, maxRepull = 1)
        val page = page(seqs = listOf(1, 3), group = wireGroup(1, 3), nextSeq = 3)

        assertTrue(installer.install(page) is PullOutcome.Repull)
        val error = runCatching { installer.install(page) }.exceptionOrNull()

        assertTrue(
            "重拉仍不完整必须抛出领域错误，而不是静默跳过",
            error is DomainError.Terminal.IncompleteAtomicGroup,
        )
        assertEquals("incomplete_atomic_group", (error as DomainError).code)
        assertTrue(error.message.orEmpty().contains("g-1"))
    }

    @Test
    fun `安装成功后连续计数归零`() = runTest {
        val repo = FakeRepository(incomplete(cursor = 0, group = wireGroup(1, 3)))
        val installer = AtomicGroupPullInstaller(repo.proxy, maxRepull = 1)
        val badPage = page(seqs = listOf(1, 3), group = wireGroup(1, 3), nextSeq = 3)

        assertTrue(installer.install(badPage) is PullOutcome.Repull)

        repo.result = installed(applied = 3, cursor = 3, groups = listOf(wireGroup(1, 3)))
        assertTrue(installer.install(page(seqs = listOf(1, 2, 3), group = wireGroup(1, 3), nextSeq = 3)) is PullOutcome.Installed)

        repo.result = incomplete(cursor = 0, group = wireGroup(1, 3))
        assertTrue(
            "上一页成功后计数应归零，再遇到不完整组仍先重拉",
            installer.install(badPage) is PullOutcome.Repull,
        )
    }

    @Test
    fun `旧服务端没有 groups 时按原行为安装`() = runTest {
        val repo = FakeRepository(installed(applied = 2, cursor = 2, groups = emptyList()))
        val outcome = AtomicGroupPullInstaller(repo.proxy).install(
            page(seqs = listOf(1, 2), group = null, nextSeq = 2),
        )

        assertTrue(outcome is PullOutcome.Installed)
        assertEquals(2, (outcome as PullOutcome.Installed).applied)
        assertTrue(repo.calls.single().groups.isEmpty())
        assertEquals(listOf(1L, 2L), repo.calls.single().ops.map { it.seq })
    }

    private class FakeRepository(var result: PullInstallResult) {
        data class Call(
            val ops: List<PulledOp>,
            val nextSeq: Long,
            val groups: List<PulledOpGroup>,
        )

        val calls = mutableListOf<Call>()

        @Suppress("UNCHECKED_CAST")
        val proxy: OpRepository = Proxy.newProxyInstance(
            OpRepository::class.java.classLoader,
            arrayOf(OpRepository::class.java),
        ) { _, method, args ->
            when (method.name) {
                "applyPulled" -> {
                    calls += Call(
                        ops = args[0] as List<PulledOp>,
                        nextSeq = args[1] as Long,
                        groups = args[3] as List<PulledOpGroup>,
                    )
                    result
                }

                "syncCursor" -> 0L
                "toString" -> "FakeOpRepository(calls=${calls.size})"
                else -> throw UnsupportedOperationException("未预期的仓库调用：${method.name}")
            }
        } as OpRepository
    }

    private fun page(seqs: List<Long>, group: WirePullGroup?, nextSeq: Long): PullResponse = PullResponse(
        ops = seqs.map { wireOp(it) },
        nextSeq = nextSeq,
        hasMore = false,
        groups = listOfNotNull(group),
    )

    private fun wireOp(seq: Long): WireOpIn = WireOpIn(
        opId = "op-$seq",
        workspaceId = "ws-1",
        entityType = "task",
        entityId = "task-1",
        actorId = "u-1",
        deviceId = "dev-1",
        operation = "set",
        field = "title",
        value = JsonPrimitive("v-$seq"),
        hlc = WireHlc(seq, 0, "srv"),
        source = "human",
        seq = seq,
    )

    private fun wireGroup(start: Long, end: Long): WirePullGroup = WirePullGroup(
        groupId = "g-$start",
        workspaceId = "ws-1",
        kind = "task_tree",
        startSeq = start,
        endSeq = end,
        opCount = (end - start + 1).toInt(),
    )

    private fun installed(applied: Int, cursor: Long, groups: List<WirePullGroup>): PullInstallResult =
        PullInstallResult(
            applied = applied,
            cursor = cursor,
            installedGroups = groups.map(WireMapper::toGroup),
            incompleteGroups = emptyList(),
        )

    private fun incomplete(cursor: Long, group: WirePullGroup): PullInstallResult = PullInstallResult(
        applied = 0,
        cursor = cursor,
        installedGroups = emptyList(),
        incompleteGroups = listOf(WireMapper.toGroup(group)),
    )
}
