package com.todo.android.core.data.repository

import com.todo.android.core.domain.Hlc
import com.todo.android.core.domain.HlcClock
import com.todo.android.core.domain.Op
import com.todo.android.core.domain.WorkspaceProjection
import kotlinx.coroutines.flow.Flow

/** 待推送的本地 op。 */
data class PendingOp(
    val op: Op,
    val createdAt: Long,
    val rowId: Long,
)

/** pull 下来的 op 与其服务端交付序号。 */
data class PulledOp(
    val op: Op,
    val seq: Long,
)

/**
 * 一页 pull 涉及的原子组边界。
 *
 * 一次复合命令（步骤提升、删除分支、模板实例化、重演轮次）写入的 op 在服务端 `op_log` 里是
 * 连续 seq 区间；组内 op 必须整组落库，游标不能停在组中间。
 */
data class PulledOpGroup(
    val groupId: String,
    val workspaceId: String,
    val kind: String,
    val startSeq: Long,
    val endSeq: Long,
    val opCount: Int,
)

/** 一页 pull 的安装结果：真正落库条数、落库后的游标，以及被拦下的不完整组。 */
data class PullInstallResult(
    val applied: Int,
    val cursor: Long,
    val installedGroups: List<PulledOpGroup>,
    val incompleteGroups: List<PulledOpGroup>,
)

data class ReauthPendingSnapshot internal constructor(
    val baseSeq: Long?,
    val ops: List<PendingOp>,
    internal val accountKey: String?,
    internal val userId: String,
)

/** 安装时用于比较备份前原库的业务数据；调用方不需要了解 Room 行结构。 */
interface ReauthCloudLocalSnapshot

class ReauthCloudLocalChangedException : IllegalStateException("本机数据已变化，请重新确认使用云端版本")

data class ReauthReceipt(
    val opId: String,
    val status: String,
    val seq: Long? = null,
    val replacementOpId: String? = null,
)

data class ImportResult(
    val inserted: Int,
    val skipped: Int,
)

data class OpCounts(
    val pending: Int,
    val rejected: Int,
)

/** 被服务端拒绝、但仍保留在本地库里的 op（A19：标记保留，可重试/可导出）。 */
data class RejectedOp(
    val opId: String,
    val error: String?,
    val createdAt: Long,
)

/**
 * 换账号清库的结果：备份路径必须能被用户看到，否则「清库」是静默的数据丢失。
 *
 * [backupPath] 为 null 只表示「本地本来就没有数据」，不表示「备份失败」——
 * 备份失败会抛 [BackupRequiredException]，根本走不到这里。
 */
data class ResetResult(
    val backupPath: String?,
    val removedOps: Int,
)

/**
 * 换账号时本地有数据但备份失败。
 *
 * 这是**拒绝执行**的信号，不是警告：调用方必须中止切换、保留本地数据，
 * 并把 [message] 展示给用户。历史上这里被当成「没备份也无所谓」处理，
 * 结果是磁盘满时换账号会静默清空全部未同步修改。
 */
class BackupRequiredException(message: String) : Exception(message)

/** 数据层只声明"需要触发一次同步"，具体实现由 core:sync 提供，避免反向依赖。 */
fun interface SyncTrigger {
    fun requestSync()
}

/** 便于测试替换系统时间；数据层是唯一允许读物理时钟的位置。 */
fun interface WallClock {
    fun nowMs(): Long
}

/** 本地数据变化后通知外部（桌面卡片等）；桌面卡片模块提供实现。 */
fun interface DataChangeListener {
    suspend fun onChanged()
}

/**
 * op 仓库：唯一写入口。
 *
 * - 所有业务写操作必须经 [appendOps]，在同一 Room 事务内完成；
 * - [observeProjection] 是 UI 读取投影的唯一来源；
 * - rejected 的 op 不参与投影，但保留在库中供排查与导出。
 */
interface OpRepository {
    fun observeProjection(): Flow<WorkspaceProjection>

    /** 读取指定工作区的最新有效投影，不依赖 UI 当前选中的工作区。 */
    suspend fun loadWorkspaceProjection(workspaceId: String): WorkspaceProjection

    /**
     * 数据变化的低延迟信号（值为当时已知的 revision）。
     *
     * 只负责「快」：UI 收到就重读一次。正确性由「常驻收集投影」保证——
     * 这个信号丢了、或者后台期间根本没订阅，界面照样会对。
     */
    val dataChanges: kotlinx.coroutines.flow.SharedFlow<Long>

    /**
     * 主动广播一次「数据变了」。
     *
     * 给「外部进程写完数据后需要界面立刻跟上」的场景用（插件的 provider 调用）。
     * 写 op 本身也会发信号，但那条路径依赖 Room 事务提交的时序；这里多喊一嗓子，
     * 让 UI 的重读不依赖任何时序假设。
     */
    fun signalDataChanged()

    suspend fun appendOp(workspaceId: String, build: (HlcClock) -> Op): Op

    suspend fun appendOps(workspaceId: String, build: (HlcClock) -> List<Op>): List<Op>

    suspend fun loadAllOps(): List<Op>

    suspend fun pendingOps(limit: Int = 100): List<PendingOp>

    /** 无上限、严格解码，并在同一事务内读取真实拉取游标。 */
    suspend fun reauthPendingSnapshot(): ReauthPendingSnapshot

    /** 回执必须精确覆盖提交快照；不推进拉取游标。 */
    suspend fun applyReauthReceipts(snapshot: ReauthPendingSnapshot, receipts: List<ReauthReceipt>, serverHlc: Hlc?)

    /** 在备份前读取业务快照，安装时在写事务内再次比对。 */
    suspend fun reauthCloudLocalSnapshot(): ReauthCloudLocalSnapshot

    /** 仅接收完整、已验证且远端已激活的快照；token 用于安装后恢复尚未保存的会话。 */
    suspend fun replaceFromReauthCloud(
        expected: ReauthCloudLocalSnapshot,
        ops: List<PulledOp>, serverSeq: Long, serverHlc: Hlc?,
        userId: String, accountKey: String, workspaceIds: List<String>, snapshotToken: String,
    )

    suspend fun reauthCloudToken(): String?

    suspend fun clearReauthCloudToken()

    suspend fun counts(): OpCounts

    /** 数据库文件占用字节数（含 WAL）。设置页展示用，避免 UI 自己拼数据库文件名。 */
    fun databaseSizeBytes(): Long

    suspend fun markSynced(items: List<Pair<String, Long>>)

    suspend fun markRejected(opId: String, error: String)

    /** 整批标记被拒：HTTP 级失败时一次响应覆盖一整批 op。 */
    suspend fun markRejectedAll(opIds: List<String>, error: String)

    suspend fun rejectedOps(limit: Int = 200): List<RejectedOp>

    /** 把被拒 op 放回待推送队列，返回重回队列的条数。 */
    suspend fun retryRejected(): Int

    /**
     * 安装一页 pull 结果：组内 op 与普通 op 在同一个 Room 事务内写入，然后推进游标。
     *
     * [groups] 里任一组的 op 区间不完整时，该组及之后的 op 都不落库、游标停在组起点之前，
     * 由返回值的 [PullInstallResult.incompleteGroups] 告知调用方用 `since_seq` 重拉。
     * 旧服务端不返回 groups 时退化为既有逐条行为。
     */
    suspend fun applyPulled(
        ops: List<PulledOp>,
        nextSeq: Long,
        serverHlc: Hlc?,
        groups: List<PulledOpGroup> = emptyList(),
    ): PullInstallResult

    suspend fun importOps(ops: List<Op>): ImportResult

    suspend fun currentHlc(): Hlc

    suspend fun observeHlc(remote: Hlc)

    suspend fun syncCursor(): Long

    suspend fun setSyncCursor(cursor: Long)

    suspend fun syncAccount(): String?

    suspend fun setSyncAccount(account: String?)

    /**
     * 换账号：整库备份 + 清空 op_log/meta，并在**同一个事务**内写入新 accountKey。
     *
     * 先清后写会留下「库已清空但 sync_account 为空」的中间态，下次登录再清一次（A15）。
     */
    suspend fun resetForAccount(accountKey: String?): ResetResult

    /** 手动导出备份（登录前确认框的「先导出备份」）。 */
    suspend fun backupNow(): String?

    suspend fun deviceId(): String

    suspend fun currentUserId(): String

    suspend fun setCurrentUserId(userId: String)

    suspend fun activeWorkspaceId(): String?

    suspend fun setActiveWorkspaceId(workspaceId: String)
}
