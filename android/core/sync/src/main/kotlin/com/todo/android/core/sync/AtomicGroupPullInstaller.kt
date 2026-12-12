package com.todo.android.core.sync

import android.util.Log
import com.todo.android.core.data.repository.OpRepository
import com.todo.android.core.data.repository.PulledOp
import com.todo.android.core.data.repository.PulledOpGroup
import com.todo.android.core.domain.DomainError
import com.todo.android.core.network.wire.PullResponse

/** 一页 pull 的安装结果。 */
internal sealed interface PullOutcome {
    /** 本页已安装；[applied] 为真正新增的条数。 */
    data class Installed(val applied: Int) : PullOutcome

    /** 组不完整：本页只提交了安全前缀，需要用 [cursor]（`since_seq`）重拉。 */
    data class Repull(val cursor: Long, val incomplete: List<PulledOpGroup>) : PullOutcome
}

/** 同一页最多重拉的次数；超过说明服务端没有按整组补齐，不能无限重拉。 */
private const val MAX_REPULL_PER_PAGE = 2

private const val TAG = "SyncEngine"

/**
 * pull 页的整组安装协调器。
 *
 * 数据层负责「不写半组、游标不越过组」；这里负责把 wire 组边界交下去、
 * 记录日志（只有 group_id 与 seq 区间，不含任务正文）以及决定重拉还是上抛领域错误。
 */
internal class AtomicGroupPullInstaller(
    private val repository: OpRepository,
    private val maxRepull: Int = MAX_REPULL_PER_PAGE,
) {
    private var consecutiveIncomplete = 0

    suspend fun install(response: PullResponse): PullOutcome {
        val pulled = response.ops.mapNotNull { wire ->
            WireMapper.toDomain(wire)?.let { PulledOp(it, wire.seq ?: response.nextSeq) }
        }
        val groups = response.groups.map(WireMapper::toGroup)
        val install = repository.applyPulled(
            ops = pulled,
            nextSeq = response.nextSeq,
            serverHlc = response.serverHlc?.let(WireMapper::toDomain),
            groups = groups,
        )
        if (install.incompleteGroups.isEmpty()) {
            consecutiveIncomplete = 0
            return PullOutcome.Installed(install.applied)
        }
        consecutiveIncomplete++
        install.incompleteGroups.forEach { group ->
            Log.w(
                TAG,
                "原子组不完整，整组未安装：group_id=${group.groupId} " +
                    "seq=[${group.startSeq},${group.endSeq}] cursor=${install.cursor}",
            )
        }
        if (consecutiveIncomplete > maxRepull) {
            val blocked = install.incompleteGroups.first()
            throw DomainError.Terminal.IncompleteAtomicGroup(
                "同步数据缺少完整操作组（group_id=${blocked.groupId} " +
                    "seq=[${blocked.startSeq},${blocked.endSeq}]），已停止本次同步",
            )
        }
        return PullOutcome.Repull(install.cursor, install.incompleteGroups)
    }
}
