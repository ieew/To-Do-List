package com.todo.android.core.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.todo.android.core.data.db.LocalHlcEntity
import com.todo.android.core.data.db.LocalPrefEntity
import com.todo.android.core.data.db.MetaEntity
import com.todo.android.core.data.db.MetaDao
import com.todo.android.core.data.db.OpLogDao
import com.todo.android.core.data.db.OpLogEntity
import com.todo.android.core.data.db.OpSyncState
import com.todo.android.core.data.db.PreferenceDao
import com.todo.android.core.data.db.PreferenceEntity
import com.todo.android.core.data.db.LocalPrefDao
import com.todo.android.core.data.db.LocalHlcDao
import com.todo.android.core.data.db.TodoDatabase
import com.todo.android.core.domain.EntityType
import com.todo.android.core.domain.Fields
import com.todo.android.core.domain.Hlc
import com.todo.android.core.domain.HlcClock
import com.todo.android.core.domain.Op
import com.todo.android.core.domain.Projection
import com.todo.android.core.domain.WorkspaceProjection
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import kotlinx.coroutines.flow.onEach
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Singleton
class OpRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: TodoDatabase,
    private val opLogDao: OpLogDao,
    private val metaDao: MetaDao,
    private val preferenceDao: PreferenceDao,
    private val localPrefDao: LocalPrefDao,
    private val localHlcDao: LocalHlcDao,
    private val wallClock: WallClock,
    private val syncTrigger: SyncTrigger,
    private val dataChangeListener: DataChangeListener,
) : OpRepository {
    private val deviceMutex = Mutex()

    /**
     * 数据变化信号（§4.5）。只做「快」：UI 收到就重读一次投影。
     *
     * 正确性不依赖它——投影是常驻收集的，信号丢了界面照样对。
     * `extraBufferCapacity` 给一点余量，满了丢最旧的：连续写 10 条 op 时
     * UI 只需知道「变了」，不需要逐条处理。
     */
    private val _dataChanges = MutableSharedFlow<Long>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    override val dataChanges: SharedFlow<Long> = _dataChanges

    override fun signalDataChanged() {
        _dataChanges.tryEmit(lastRevision)
    }

    /** 最近一次投影的 revision，给事件带上（滞后也无所谓，UI 只用它触发重读）。 */
    @Volatile
    private var lastRevision = 0L

    override fun observeProjection(): Flow<WorkspaceProjection> = combine(
        opLogDao.observeLive(),
        preferenceDao.observe(KEY_ACTIVE_WORKSPACE),
        localPrefDao.observe(KEY_CURRENT_USER),
    ) { rows, activeWorkspace, currentUser ->
        val ops = rows.mapNotNull(OpMapper::toDomain)
        val revision = rows.maxOfOrNull { it.rowId } ?: 0L
        lastRevision = revision
        ProjectionTimestamps.enrich(
            Projection.build(ops, activeWorkspace, currentUser.orEmpty()),
        ).copy(revision = revision)
    }.distinctUntilChanged()

    override suspend fun loadWorkspaceProjection(workspaceId: String): WorkspaceProjection = db.withTransaction {
        Projection.build(opLogDao.loadLive().mapNotNull(OpMapper::toDomain), workspaceId, currentUserId())
    }

    override suspend fun appendOp(workspaceId: String, build: (HlcClock) -> Op): Op =
        appendOps(workspaceId) { clock -> listOf(build(clock)) }.first()

    override suspend fun appendOps(workspaceId: String, build: (HlcClock) -> List<Op>): List<Op> {
        val now = wallClock.nowMs()
        val ops = db.withTransaction {
            val device = deviceId()
            val current = localHlcDao.get()
                ?: LocalHlcEntity(physicalMs = now, counter = 0, nodeId = device).also {
                    localHlcDao.put(it)
                }
            val clock = HlcClock(Hlc(current.physicalMs, current.counter, current.nodeId), now)
            val built = build(clock)
            built.forEach { op ->
                require(op.workspaceId == workspaceId) {
                    "op 的工作区与写入工作区不一致：${op.workspaceId} != $workspaceId"
                }
                opLogDao.insertIgnore(OpMapper.toEntity(op, createdAt = now))
            }
            val last = clock.last()
            localHlcDao.put(
                LocalHlcEntity(physicalMs = last.physicalMs, counter = last.counter, nodeId = last.nodeId),
            )
            built
        }
        // 事务外触发同步：禁止在事务内做网络或 emit。
        syncTrigger.requestSync()
        dataChangeListener.onChanged()
        _dataChanges.tryEmit(lastRevision)
        return ops
    }

    override suspend fun loadAllOps(): List<Op> = opLogDao.loadAll().mapNotNull(OpMapper::toDomain)

    override suspend fun pendingOps(limit: Int): List<PendingOp> = opLogDao.loadPending(limit).mapNotNull { row ->
        OpMapper.toDomain(row)?.let { PendingOp(it, row.createdAt, row.rowId) }
    }

    override suspend fun reauthPendingSnapshot(): ReauthPendingSnapshot = db.withTransaction {
        ReauthPendingSnapshot(
            baseSeq = metaDao.get(KEY_SYNC_CURSOR)?.toLong()?.also { require(it >= 0) },
            ops = opLogDao.loadAllPending().map { row ->
                PendingOp(OpMapper.toStrictDomain(row), row.createdAt, row.rowId)
            },
            accountKey = syncAccount(),
            userId = currentUserId(),
        )
    }

    override suspend fun applyReauthReceipts(
        snapshot: ReauthPendingSnapshot,
        receipts: List<ReauthReceipt>,
        serverHlc: Hlc?,
    ) {
        val submitted = snapshot.ops.associateBy { it.op.opId }
        require(submitted.size == snapshot.ops.size && receipts.size == submitted.size &&
            receipts.map { it.opId }.toSet() == submitted.keys
        ) { "恢复回执未精确覆盖提交快照" }
        db.withTransaction {
            check(syncAccount() == snapshot.accountKey && currentUserId() == snapshot.userId) {
                "提交期间本机账号已变化"
            }
            receipts.forEach { receipt ->
                val expected = submitted.getValue(receipt.opId)
                val row = opLogDao.loadById(receipt.opId)
                if (row != null) {
                    check(row.rowId == expected.rowId && OpMapper.toStrictDomain(row) == expected.op) {
                        "待提交操作 ${receipt.opId} 已变化"
                    }
                }
                require(receipt.seq == null || receipt.seq > 0) { "无效恢复序号" }
                when (receipt.status) {
                    "accepted", "duplicate" -> {
                        checkNotNull(row) { "待确认操作 ${receipt.opId} 不存在" }
                        opLogDao.confirmReauth(receipt.opId, receipt.seq ?: row.serverSeq)
                    }
                    "discarded", "replaced" -> {
                        if (receipt.status == "replaced") {
                            require(!receipt.replacementOpId.isNullOrBlank() && receipt.replacementOpId != receipt.opId) {
                                "替代回执缺少有效的新操作 ID"
                            }
                        }
                        // 永久移出投影和重试队列；替代操作由正常 pull 落库。
                        opLogDao.deleteById(receipt.opId)
                    }
                    else -> error("未知恢复回执状态 ${receipt.status}")
                }
            }
            serverHlc?.let { observeHlc(it) }
        }
        if (receipts.isNotEmpty()) {
            signalDataChanged()
            dataChangeListener.onChanged()
        }
    }

    private data class CloudLocalSnapshot(
        val rows: List<OpLogEntity>,
        val cursor: String?,
        val account: String?,
        val user: String,
        val activeWorkspace: String?,
        val token: String?,
        val hlc: LocalHlcEntity?,
    ) : ReauthCloudLocalSnapshot

    override suspend fun reauthCloudLocalSnapshot(): ReauthCloudLocalSnapshot = db.withTransaction {
        readCloudLocalSnapshot()
    }

    private suspend fun readCloudLocalSnapshot() = CloudLocalSnapshot(
        opLogDao.loadAll(), metaDao.get(KEY_SYNC_CURSOR), syncAccount(), currentUserId(),
        activeWorkspaceId(), reauthCloudToken(), localHlcDao.get(),
    )

    override suspend fun replaceFromReauthCloud(
        expected: ReauthCloudLocalSnapshot,
        ops: List<PulledOp>, serverSeq: Long, serverHlc: Hlc?,
        userId: String, accountKey: String, workspaceIds: List<String>, snapshotToken: String,
    ) {
        require(userId.isNotBlank() && accountKey.isNotBlank() && serverSeq >= 0)
        require(snapshotToken.isNotBlank())
        require(ops.map { it.op.opId }.toSet().size == ops.size) { "云端快照包含重复操作" }
        var previousSeq = 0L
        val now = wallClock.nowMs()
        val rows = ops.map { pulled ->
            require(pulled.seq > previousSeq && pulled.seq <= serverSeq) { "云端快照操作序号无效" }
            previousSeq = pulled.seq
            OpMapper.toEntity(pulled.op, now, OpSyncState.SYNCED, pulled.seq)
        }
        require(workspaceIds.none { it.isBlank() } && workspaceIds.toSet().size == workspaceIds.size)
        db.withTransaction {
            val current = readCloudLocalSnapshot()
            if (current != expected ||
                current.account != null && current.account != accountKey ||
                current.user.isNotBlank() && current.user != userId
            ) throw ReauthCloudLocalChangedException()
            val active = activeWorkspaceId()?.takeIf { it in workspaceIds } ?: workspaceIds.firstOrNull()
            opLogDao.deleteAll()
            rows.forEach { check(opLogDao.insertIgnore(it) >= 0) }
            setSyncAccount(accountKey)
            setCurrentUserId(userId)
            if (active == null) preferenceDao.delete(KEY_ACTIVE_WORKSPACE) else setActiveWorkspaceId(active)
            setSyncCursor(serverSeq)
            metaDao.put(MetaEntity(KEY_REAUTH_CLOUD_TOKEN, snapshotToken))
            val highestHlc = listOfNotNull(serverHlc, ops.maxOfOrNull { it.op.hlc }).maxOrNull()
            highestHlc?.let { observeHlc(it) }
        }
        signalDataChanged()
        dataChangeListener.onChanged()
    }

    override suspend fun reauthCloudToken(): String? = metaDao.get(KEY_REAUTH_CLOUD_TOKEN)

    override suspend fun clearReauthCloudToken() = metaDao.delete(KEY_REAUTH_CLOUD_TOKEN)

    override suspend fun counts(): OpCounts = OpCounts(
        pending = opLogDao.pendingCount(),
        rejected = opLogDao.rejectedCount(),
    )

    override fun databaseSizeBytes(): Long {
        val name = TodoDatabase.NAME
        // WAL 模式下的未 checkpoint 数据在 -wal 里，漏掉它会显著低估占用。
        return context.getDatabasePath(name).length() +
            context.getDatabasePath("$name-wal").length()
    }

    override suspend fun markSynced(items: List<Pair<String, Long>>) {
        db.withTransaction {
            items.forEach { (opId, seq) -> opLogDao.markSynced(opId, seq) }
        }
    }

    override suspend fun markRejected(opId: String, error: String) {
        opLogDao.markRejected(opId, error)
    }

    override suspend fun markRejectedAll(opIds: List<String>, error: String) {
        if (opIds.isEmpty()) return
        db.withTransaction { opLogDao.markRejectedAll(opIds, error) }
    }

    override suspend fun rejectedOps(limit: Int): List<RejectedOp> =
        opLogDao.loadRejected(limit).map { RejectedOp(it.opId, it.syncError, it.createdAt) }

    override suspend fun retryRejected(): Int {
        val count = opLogDao.retryRejected()
        if (count > 0) syncTrigger.requestSync()
        return count
    }

    override suspend fun applyPulled(
        ops: List<PulledOp>,
        nextSeq: Long,
        serverHlc: Hlc?,
        groups: List<PulledOpGroup>,
    ): PullInstallResult {
        val now = wallClock.nowMs()
        val result = db.withTransaction {
            // 在事务内读取当前游标：计划必须以「真正生效的游标」为准，
            // 否则并发或异常路径下可能把游标算回退，导致 next since_seq 重复或漏组。
            val sinceSeq = metaDao.get(KEY_SYNC_CURSOR)?.toLongOrNull() ?: 0L
            val plan = AtomicGroupInstall.plan(ops, groups, sinceSeq, nextSeq)
            var count = 0
            plan.installable.forEach { pulled ->
                val rowId = opLogDao.insertIgnore(
                    OpMapper.toEntity(
                        pulled.op,
                        createdAt = now,
                        syncState = OpSyncState.SYNCED,
                        serverSeq = pulled.seq,
                    ),
                )
                if (rowId >= 0) {
                    count++
                } else {
                    // 本地已有同一 op_id（刚 push 过或重复投递）：把 pending 推进为 synced。
                    opLogDao.markSyncedIfPending(pulled.op.opId, pulled.seq)
                }
            }
            metaDao.put(MetaEntity(KEY_SYNC_CURSOR, plan.cursor.toString()))
            serverHlc?.let { remote ->
                val device = deviceId()
                val local = localHlcDao.get()
                    ?: LocalHlcEntity(physicalMs = now, counter = 0, nodeId = device)
                val observed = Hlc.observe(Hlc(local.physicalMs, local.counter, local.nodeId), remote, local.nodeId)
                localHlcDao.put(
                    LocalHlcEntity(
                        physicalMs = observed.physicalMs,
                        counter = observed.counter,
                        nodeId = observed.nodeId,
                    ),
                )
            }
            PullInstallResult(
                applied = count,
                cursor = plan.cursor,
                installedGroups = plan.completeGroups,
                incompleteGroups = plan.incompleteGroups,
            )
        }
        // pull 落库只更新投影；不应反过来再触发一轮同步。
        if (result.applied > 0) dataChangeListener.onChanged()
        return result
    }

    override suspend fun importOps(ops: List<Op>): ImportResult {
        if (ops.isEmpty()) return ImportResult(0, 0)
        val now = wallClock.nowMs()
        val device = deviceId()
        val result = db.withTransaction {
            var inserted = 0
            var skipped = 0
            ops.forEach { op ->
                val rowId = opLogDao.insertIgnore(OpMapper.toEntity(op, createdAt = now))
                if (rowId >= 0) inserted++ else skipped++
            }
            restorePointersAfterImport(ops, device)
            ImportResult(inserted, skipped)
        }
        syncTrigger.requestSync()
        dataChangeListener.onChanged()
        _dataChanges.tryEmit(lastRevision)
        return result
    }

    /**
     * 导入备份后重建「当前工作区 / 当前用户」指针，并让本地 HLC 追上这段历史。
     *
     * 清空 App 数据后这两项是空的，而投影是按它们**严格过滤**的
     * （`Projection.build` 里 lists / tags / tasks 都要求 `workspace_id == activeWorkspaceId`，
     * memberships 还要求 `"$workspaceId:$currentUserId"`）。
     * 所以只把 op 写进库、不恢复指针，就会出现「提示导入成功、条数也对，界面却一片空白」——
     * 数据其实一条没丢，只是投影找不到它们。
     *
     * 指针存在但指向导入数据之外的工作区（例如清库后重新登录、服务器分配了新 id）时同样纠正。
     * 指针与导入数据一致时不做任何改动，避免影响正在使用的账号。
     */
    private suspend fun restorePointersAfterImport(ops: List<Op>, device: String) {
        val knownWorkspaces = ops.mapTo(mutableSetOf()) { it.workspaceId }
        val pointer = preferenceDao.get(KEY_ACTIVE_WORKSPACE)
        if (pointer == null || pointer !in knownWorkspaces) {
            val workspaceId = ops
                .firstOrNull { it.entityType == EntityType.WORKSPACE && it.field == Fields.CREATED }
                ?.workspaceId
                ?: ops.groupingBy { it.workspaceId }.eachCount().maxByOrNull { it.value }?.key
            if (!workspaceId.isNullOrEmpty()) {
                preferenceDao.put(PreferenceEntity(KEY_ACTIVE_WORKSPACE, workspaceId))
            }
        }
        val knownActors = ops.mapTo(mutableSetOf()) { it.actorId }
        val currentUser = localPrefDao.get(KEY_CURRENT_USER)
        if (currentUser.isNullOrEmpty() || currentUser !in knownActors) {
            val userId = ops.groupingBy { it.actorId }.eachCount().maxByOrNull { it.value }?.key
            if (!userId.isNullOrEmpty()) {
                localPrefDao.put(LocalPrefEntity(KEY_CURRENT_USER, userId))
            }
        }
        // 本地 HLC 必须推进到导入历史的末尾，否则导入后新写的 op 会排在旧数据之前，
        // 在 (physical_ms, counter, node_id, op_id) 的全序里被旧值压住、看起来像「改了没生效」。
        val maxHlc = ops.maxOfOrNull { it.hlc }
        if (maxHlc != null) {
            val current = localHlcDao.get()
            val currentHlc = current?.let { Hlc(it.physicalMs, it.counter, it.nodeId) }
            if (currentHlc == null || currentHlc < maxHlc) {
                localHlcDao.put(
                    LocalHlcEntity(
                        physicalMs = maxHlc.physicalMs,
                        counter = maxHlc.counter,
                        nodeId = device,
                    ),
                )
            }
        }
    }

    override suspend fun currentHlc(): Hlc {
        val device = deviceId()
        val row = localHlcDao.get() ?: return Hlc(wallClock.nowMs(), 0, device)
        return Hlc(row.physicalMs, row.counter, row.nodeId)
    }

    override suspend fun observeHlc(remote: Hlc) {
        db.withTransaction {
            val device = deviceId()
            val local = localHlcDao.get()
                ?: LocalHlcEntity(physicalMs = wallClock.nowMs(), counter = 0, nodeId = device)
            val observed = Hlc.observe(Hlc(local.physicalMs, local.counter, local.nodeId), remote, local.nodeId)
            localHlcDao.put(
                LocalHlcEntity(
                    physicalMs = observed.physicalMs,
                    counter = observed.counter,
                    nodeId = observed.nodeId,
                ),
            )
        }
    }

    override suspend fun syncCursor(): Long = metaDao.get(KEY_SYNC_CURSOR)?.toLongOrNull() ?: 0L

    override suspend fun setSyncCursor(cursor: Long) {
        metaDao.put(MetaEntity(KEY_SYNC_CURSOR, cursor.toString()))
    }

    override suspend fun syncAccount(): String? = metaDao.get(KEY_SYNC_ACCOUNT)

    override suspend fun setSyncAccount(account: String?) {
        if (account == null) {
            metaDao.delete(KEY_SYNC_ACCOUNT)
        } else {
            metaDao.put(MetaEntity(KEY_SYNC_ACCOUNT, account))
        }
    }

    override suspend fun resetForAccount(accountKey: String?): ResetResult {
        val existing = opLogDao.loadAll()
        // 有数据就必须先备份成功再清库：备份失败（磁盘满、WAL 检查点过不去）时若继续
        // deleteAll，本地未同步的修改会永久消失，而用户只会看到一句「已导出备份」。
        // 换账号是唯一会批量删本地 op 的操作，这里宁可失败也不冒险。
        val backup: String? = if (existing.isNotEmpty()) {
            when (val outcome = backupDatabase()) {
                is BackupOutcome.Done -> outcome.path
                // 库文件还没落盘：数据都在内存里，没有被删不删的问题。
                BackupOutcome.NoDatabaseFile -> null
                is BackupOutcome.Failed -> throw BackupRequiredException(
                    "无法备份本地数据库（可能是存储空间不足），已取消切换账号以免丢失 " +
                        "${existing.size} 条未同步的修改。请清理存储空间后重试。",
                )
            }
        } else {
            // 本地本来就没有数据：没有可丢的东西，也不需要备份。
            null
        }
        // 设备标识与 HLC 节点名必须跨账号稳定：换账号只换数据归属，不是换设备。
        val device = deviceId()
        db.withTransaction {
            opLogDao.deleteAll()
            metaDao.deleteAll()
            metaDao.put(MetaEntity(KEY_DEVICE_ID, device))
            // 新 accountKey 必须与清库同一个事务：分开写会留下「已清库但没记住账号」的中间态，
            // 下次登录会再清一遍（A15 的自我放大）。
            if (accountKey != null) metaDao.put(MetaEntity(KEY_SYNC_ACCOUNT, accountKey))
            localHlcDao.put(LocalHlcEntity(physicalMs = wallClock.nowMs(), counter = 0, nodeId = device))
        }
        return ResetResult(backup, existing.size)
    }

    override suspend fun backupNow(): String? = when (val outcome = backupDatabase()) {
        is BackupOutcome.Done -> outcome.path
        else -> null
    }

    override suspend fun deviceId(): String = deviceMutex.withLock {
        metaDao.get(KEY_DEVICE_ID) ?: UUID.randomUUID().toString().also {
            metaDao.put(MetaEntity(KEY_DEVICE_ID, it))
        }
    }

    override suspend fun currentUserId(): String = localPrefDao.get(KEY_CURRENT_USER).orEmpty()

    override suspend fun setCurrentUserId(userId: String) {
        localPrefDao.put(LocalPrefEntity(KEY_CURRENT_USER, userId))
    }

    override suspend fun activeWorkspaceId(): String? = preferenceDao.get(KEY_ACTIVE_WORKSPACE)

    override suspend fun setActiveWorkspaceId(workspaceId: String) {
        preferenceDao.put(PreferenceEntity(KEY_ACTIVE_WORKSPACE, workspaceId))
    }

    /** 备份结果的三种情况：成功、没有库文件可备份、备份失败。三者不能混为一谈。 */
    private sealed interface BackupOutcome {
        data class Done(val path: String) : BackupOutcome

        /** 库文件还没落盘（内存测试库、或从未写过数据）：没有东西可丢。 */
        data object NoDatabaseFile : BackupOutcome

        data class Failed(val error: Throwable) : BackupOutcome
    }

    /**
     * 换账户前整库备份。
     *
     * 只有 [BackupOutcome.Failed] 才代表「备份失败」——调用方据此中止清库（见 [resetForAccount]）。
     * [BackupOutcome.NoDatabaseFile] 不是失败：库文件不存在就没有可丢的数据。
     * 曾经这里用 `null` 同时表示这两种情况，导致「备份失败」被当成「没数据」照样清库。
     */
    private fun backupDatabase(): BackupOutcome = runCatching {
        val dbFile = context.getDatabasePath(TodoDatabase.NAME)
        if (!dbFile.exists()) return BackupOutcome.NoDatabaseFile
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use {
            check(it.moveToFirst() && it.getInt(0) == 0 && it.getInt(1) == it.getInt(2)) {
                "数据库备份前未能完成 WAL 检查点"
            }
        }
        val dir = File(context.filesDir, "backups").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(wallClock.nowMs()))
        val target = File(dir, "todo-$stamp-${UUID.randomUUID()}.db")
        dbFile.copyTo(target, overwrite = false)
        BackupOutcome.Done(target.absolutePath)
    }.getOrElse { error ->
        // 记一条日志：否则「备份失败」在整条链路上完全无声，
        // 事后没有任何线索能判断用户的数据是被清掉的还是本来就没有。
        android.util.Log.e("OpRepository", "换账户前的整库备份失败", error)
        BackupOutcome.Failed(error)
    }

    companion object {
        const val KEY_SYNC_CURSOR = "sync_cursor"
        const val KEY_SYNC_ACCOUNT = "sync_account"
        private const val KEY_REAUTH_CLOUD_TOKEN = "reauth_cloud_token"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_ACTIVE_WORKSPACE = "active_workspace_id"
        const val KEY_CURRENT_USER = "current_user_id"
    }
}
