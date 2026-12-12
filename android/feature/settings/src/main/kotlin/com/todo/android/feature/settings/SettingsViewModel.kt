package com.todo.android.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.data.repository.OpRepository
import com.todo.android.core.ai.AiKeyStore
import com.todo.android.core.data.backup.BackupService
import com.todo.android.core.data.backup.ImportPreview
import com.todo.android.core.data.settings.AppSettings
import com.todo.android.core.data.settings.KeepAliveModes
import com.todo.android.core.data.settings.SettingsStore
import com.todo.android.core.data.settings.StartupModes
import com.todo.android.core.data.settings.ThemeModes
import com.todo.android.core.domain.WorkspaceProjection
import com.todo.android.core.dsh.DshManager
import com.todo.android.core.dsh.DshStatus
import com.todo.android.core.network.ApiResult
import com.todo.android.core.network.BaseUrl
import com.todo.android.core.network.api.AccountApi
import com.todo.android.core.network.apiCall
import com.todo.android.core.network.ServerConfig
import com.todo.android.core.network.session.SessionManager
import com.todo.android.core.reminder.KeepAliveManager
import com.todo.android.core.reminder.KeepAliveStats
import com.todo.android.core.reminder.ReminderScheduler
import com.todo.android.core.sync.AccountManager
import com.todo.android.core.sync.LoginOutcome
import com.todo.android.core.sync.RecoveryManager
import com.todo.android.core.sync.RecoveryOutcome
import com.todo.android.core.network.wire.DeleteConfirmRequest
import com.todo.android.core.network.wire.DeletePrepareRequest
import com.todo.android.core.network.wire.DeletePreflightResponse
import com.todo.android.core.network.wire.RecoveryChoice
import com.todo.android.core.network.wire.RecoveryConflict
import com.todo.android.core.sync.SwitchPreview
import com.todo.android.core.sync.SyncEngine
import com.todo.android.core.sync.SyncState
import com.todo.android.core.sync.SyncStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** 永久删除账号的确认阶段。任一步都可取消，取消即丢弃令牌、什么都不做。 */
enum class DeleteStage { WARNING, PASSWORD, CONFIRM }

/**
 * 三阶段确认的界面状态。
 *
 * 拆成阶段而不是一次表单，是因为这一步不可逆：先让人读完后果、再验证身份、
 * 最后还要亲手打出用户名。三个阶段之间不保留密码。
 */
data class DeleteAccountUiState(
    val stage: DeleteStage,
    val preflight: DeletePreflightResponse? = null,
    val token: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
)

data class SettingsUiState(
    val settings: AppSettings = AppSettings(),
    val sync: SyncState = SyncState(),
    val projection: WorkspaceProjection = WorkspaceProjection.EMPTY,
    val toast: String? = null,
    val busy: Boolean = false,
    val aiKeyConfigured: Boolean = false,
    val exactAlarmAllowed: Boolean = false,
    val notificationAllowed: Boolean = false,
    val importPreview: ImportPreview? = null,
    val databaseSize: String = "0 KB",
    /** 已加入电池优化白名单（false 表示可能被系统限制后台）。 */
    val batteryWhitelisted: Boolean = false,
    val keepAliveLastBeatMs: Long? = null,
    val keepAliveBeatCount: Long = 0L,
    /** 非空时显示「换账号会清空本地未推送修改」确认框，默认取消。 */
    val switchPreview: SwitchPreview? = null,
    /** 非空时显示「永久删除账号」的三阶段确认。 */
    val deleteAccount: DeleteAccountUiState? = null,
) {
    val signedIn: Boolean get() = sync.status != SyncStatus.SIGNED_OUT
    val accountName: String get() = sync.account?.displayName ?: sync.account?.username ?: "未登录"
}

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsStore: SettingsStore,
    private val syncEngine: SyncEngine,
    private val accountManager: AccountManager,
    private val recoveryManager: com.todo.android.core.sync.RecoveryManager,
    private val projectionHolder: ProjectionHolder,
    private val aiKeyStore: AiKeyStore,
    private val reminderScheduler: ReminderScheduler,
    private val keepAliveManager: KeepAliveManager,
    private val backupService: BackupService,
    private val repository: OpRepository,
    private val serverConfig: ServerConfig,

    private val sessionManager: SessionManager,
    private val dshManager: DshManager,
    private val accountApi: AccountApi,
    private val json: Json,

) : ViewModel() {
    private val local = MutableStateFlow(LocalState())
    private val aiKeyConfigured = MutableStateFlow(false)
    private val reminderPermissions = MutableStateFlow(false to false)
    private val importPreview = MutableStateFlow<ImportPreview?>(null)
    private val databaseSize = MutableStateFlow("0 KB")
    private val keepAliveInfo = MutableStateFlow(KeepAliveInfo())

    private data class LocalState(
        val toast: String? = null,
        val busy: Boolean = false,
        val switchPreview: SwitchPreview? = null,
        val deleteAccount: DeleteAccountUiState? = null,
    )

    private data class LocalBundle(
        val local: LocalState,
        val permissions: Pair<Boolean, Boolean>,
        val preview: ImportPreview?,
        val databaseSize: String,
        val keepAlive: KeepAliveInfo,
    )

    private data class KeepAliveInfo(
        val batteryWhitelisted: Boolean = false,
        val lastBeatMs: Long? = null,
        val beatCount: Long = 0L,
    )

    val state: StateFlow<SettingsUiState> = combine(
        settingsStore.observe(),
        syncEngine.state,
        projectionHolder.projection,
        combine(local, reminderPermissions, importPreview, databaseSize, keepAliveInfo) { localState, permissions, preview, size, keepAlive ->
            LocalBundle(localState, permissions, preview, size, keepAlive)
        },
        aiKeyConfigured,
    ) { settings, sync, projection, bundle, keyConfigured ->
        SettingsUiState(
            settings = settings,
            sync = sync,
            projection = projection,
            toast = bundle.local.toast,
            busy = bundle.local.busy,
            aiKeyConfigured = keyConfigured,
            exactAlarmAllowed = bundle.permissions.first,
            notificationAllowed = bundle.permissions.second,
            importPreview = bundle.preview,
            databaseSize = bundle.databaseSize,
            batteryWhitelisted = bundle.keepAlive.batteryWhitelisted,
            keepAliveLastBeatMs = bundle.keepAlive.lastBeatMs,
            keepAliveBeatCount = bundle.keepAlive.beatCount,
            switchPreview = bundle.local.switchPreview,
            deleteAccount = bundle.local.deleteAccount,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    /** 数据通道状态：失败只影响展示，不参与主 state 的 combine，避免额外闪烁。 */
    val dshStatus: StateFlow<DshStatus> = dshManager.status

    init {
        viewModelScope.launch { aiKeyConfigured.value = aiKeyStore.hasKey() }
        refreshReminderPermissions()
        refreshKeepAliveInfo()
        databaseSize.value = databaseSizeText()
    }

    fun exportBackup(uri: android.net.Uri) {
        viewModelScope.launch {
            runCatching { backupService.export(uri) }
                .onSuccess { summary -> local.value = local.value.copy(toast = "已导出 ${summary.ops} 条 op") }
                .onFailure { local.value = local.value.copy(toast = "导出失败：${it.message}") }
        }
    }

    fun inspectBackup(uri: android.net.Uri) {
        viewModelScope.launch {
            val preview = runCatching { backupService.inspect(uri) }.getOrNull()
            if (preview == null) {
                local.value = local.value.copy(toast = "备份文件无效或为空")
            } else {
                importPreview.value = preview
            }
        }
    }

    fun confirmImport() {
        val preview = importPreview.value ?: return
        viewModelScope.launch {
            val result = runCatching { backupService.import(preview) }.getOrNull()
            importPreview.value = null
            local.value = local.value.copy(
                toast = if (result == null) {
                    "导入失败"
                } else {
                    "已导入 ${result.inserted} 条 op（重复跳过 ${result.skipped} 条）"
                },
            )
        }
    }

    fun cancelImport() {
        importPreview.value = null
    }

    fun clearCache() {
        local.value = local.value.copy(toast = "已清理本地缓存（op_log 保留，重启后重新投影）")
    }

    private fun databaseSizeText(): String {
        val bytes = repository.databaseSizeBytes()
        return when {
            bytes >= 1024 * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
            else -> String.format("%.0f KB", bytes / 1024.0)
        }
    }

    fun refreshReminderPermissions() {
        reminderPermissions.value = reminderScheduler.canScheduleExact() to reminderScheduler.canPostNotifications()
    }

    fun setTheme(mode: String) {
        viewModelScope.launch { settingsStore.update { it.copy(theme = mode) } }
    }

    fun setReduceMotion(enabled: Boolean) {
        viewModelScope.launch { settingsStore.update { it.copy(reduceMotion = enabled) } }
    }

    fun setStartupMode(mode: String) {
        viewModelScope.launch { settingsStore.update { it.copy(startup = mode) } }
    }

    fun setSyncInterval(minutes: Int) {
        viewModelScope.launch { settingsStore.update { it.copy(syncIntervalMinutes = minutes) } }
    }

    /** 服务器地址落库并立即生效，避免只存在于登录对话框里、登录后就丢。 */
    fun setServerUrl(raw: String) {
        val normalized = BaseUrl.normalize(raw)
        viewModelScope.launch {
            val previous = sessionManager.load()
            if (local.value.busy || previous?.hasCredentials == false) {
                local.value = local.value.copy(toast = "请先恢复原账号，或退出登录后再修改服务器地址")
                return@launch
            }
            settingsStore.update { it.copy(serverUrl = normalized) }
            serverConfig.update(normalized)
            // 令牌是按旧服务器签发的，换地址后必须重新登录，否则会一直 401。
            val needRelogin = previous != null && previous.serverUrl != normalized
            if (needRelogin) {
                sessionManager.clear()
                syncEngine.bootstrap()
            }
            local.value = local.value.copy(
                toast = if (needRelogin) {
                    "地址已改为 $normalized，请重新登录"
                } else {
                    "服务器地址已保存：$normalized"
                },
            )
        }
    }

    /** 打 `/v1/health`，把“连不上”和“配置错”区分开。 */
    fun testConnection() {
        viewModelScope.launch {
            local.value = local.value.copy(busy = true)
            val result = accountManager.checkHealth()
            local.value = local.value.copy(
                busy = false,
                toast = when (result) {
                    is ApiResult.Success ->
                        "连接成功：${result.value.status} · seq ${result.value.dbSeq}"

                    is ApiResult.Failure -> result.failure.message
                },
            )
        }
    }

    fun syncNow() {
        viewModelScope.launch {
            local.value = local.value.copy(busy = true)
            val result = syncEngine.runOnce()
            local.value = local.value.copy(
                busy = false,
                toast = when (result.status) {
                    SyncStatus.SYNCED -> "同步完成"
                    SyncStatus.SIGNED_OUT -> "请先登录后再同步"
                    SyncStatus.AUTH_REQUIRED -> "登录已过期，请重新登录"
                    else -> result.lastError ?: "网络不稳定，稍后重试"
                },
            )
        }
    }

    fun login(
        serverUrl: String,
        username: String,
        password: String,
        inviteCode: String?,
        register: Boolean,
    ) {
        viewModelScope.launch {
            local.value = local.value.copy(busy = true)
            val outcome = if (register) {
                accountManager.register(username, password, null, serverUrl, inviteCode)
            } else {
                accountManager.login(username, password, serverUrl)
            }
            applyLoginOutcome(outcome, register)
        }
    }

    data class RecoveryUi(val conflicts: List<RecoveryConflict>, val choices: Map<String, String> = emptyMap()) {
        val complete get() = conflicts.isNotEmpty() && conflicts.all { it.id in choices }
    }

    private val _recovery = MutableStateFlow<RecoveryUi?>(null)
    val recovery: StateFlow<RecoveryUi?> = _recovery

    fun chooseRecovery(id: String, choice: String) {
        if (local.value.busy) return
        val current = _recovery.value ?: return
        val conflict = current.conflicts.firstOrNull { it.id == id } ?: return
        if (choice != "cloud" && !(choice == "local" && conflict.canKeepLocal)) return
        _recovery.value = current.copy(choices = current.choices + (id to choice))
    }

    fun dismissRecovery() { if (!local.value.busy) _recovery.value = null }

    fun relogin(password: String) = performRecovery { recoveryManager.start(password) }

    fun recoverCloud(password: String) = performRecovery { recoveryManager.useCloud(password) }

    fun submitRecovery() {
        val current = _recovery.value ?: return
        if (!current.complete) return
        performRecovery {
            recoveryManager.resolve(current.conflicts.map { RecoveryChoice(it.id, it.version, current.choices.getValue(it.id)) })
        }
    }

    private fun performRecovery(action: suspend () -> RecoveryOutcome) {
        if (local.value.busy || syncEngine.state.value.status != SyncStatus.AUTH_REQUIRED) return
        local.value = local.value.copy(busy = true)
        viewModelScope.launch {
            try {
                when (val result = action()) {
                    is RecoveryOutcome.Success -> {
                        _recovery.value = null
                        // 服务端逐条隔离了无法恢复的修改：登录要成功，但丢失必须说清楚。
                        local.value = local.value.copy(
                            toast = if (result.discarded > 0) {
                                "已重新登录；${result.discarded} 条无法恢复的修改已丢弃"
                            } else {
                                "已重新登录"
                            },
                        )
                    }
                    is RecoveryOutcome.Review -> {
                        val previous = _recovery.value
                        val unchanged = previous?.conflicts.orEmpty().associateBy { it.id }
                        _recovery.value = RecoveryUi(result.conflicts, previous?.choices.orEmpty().filterKeys { id ->
                            result.conflicts.any { it.id == id && it == unchanged[id] }
                        })
                    }
                    is RecoveryOutcome.Failure -> local.value = local.value.copy(toast = result.message)
                }
            } finally {
                local.value = local.value.copy(busy = false)
            }
        }
    }

    /** 换账号确认框点「仍然切换」：清库（同事务记住新 accountKey）后完成登录。 */
    fun confirmAccountSwitch() {
        viewModelScope.launch {
            local.value = local.value.copy(busy = true, switchPreview = null)
            applyLoginOutcome(accountManager.confirmSwitch(), register = false)
        }
    }

    /** 默认动作：取消切换，本地库与会话都不动。 */
    fun cancelAccountSwitch() {
        accountManager.cancelSwitch()
        local.value = local.value.copy(switchPreview = null, toast = "已取消切换，本地数据未改动")
    }

    /**
     * 确认框里的「先导出备份」：不切换账号，只落盘一份当前库。
     *
     * 失败必须明确说失败。这里曾经把条件写反：`path == null`（备份失败）时提示
     * 「已导出备份」，成功时才显示路径——用户会以为已经备份好，接着确认切换账号，
     * 而清库并不依赖这次导出，数据就这么没了。
     */
    fun exportBackupBeforeSwitch() {
        viewModelScope.launch {
            val path = accountManager.exportBackup()
            local.value = local.value.copy(
                toast = if (path == null) {
                    "备份失败，请清理存储空间后重试（切换账号前必须先备份成功）"
                } else {
                    "已导出备份：$path"
                },
            )
        }
    }

    /** A19：把被拒 op 放回待推送队列并立刻重试一次。 */
    fun retryRejected() {
        viewModelScope.launch {
            val count = repository.retryRejected()
            local.value = local.value.copy(
                busy = true,
                toast = if (count == 0) "没有被拒的操作" else "已重新排队 $count 条，正在重试",
            )
            if (count > 0) syncEngine.runOnce()
            local.value = local.value.copy(busy = false)
        }
    }

    private fun applyLoginOutcome(outcome: LoginOutcome, register: Boolean) {
        when (outcome) {
            is LoginOutcome.Success -> {
                val reset = outcome.reset
                val base = if (register) "注册成功，已同步" else "登录成功，已同步"
                local.value = local.value.copy(
                    busy = false,
                    switchPreview = null,
                    toast = if (reset?.backupPath != null) {
                        "$base（原账号 ${reset.removedOps} 条 op 已备份到 ${reset.backupPath}）"
                    } else {
                        base
                    },
                )
            }

            is LoginOutcome.NeedsConfirm ->
                local.value = local.value.copy(busy = false, switchPreview = outcome.preview)

            is LoginOutcome.Failure ->
                local.value = local.value.copy(busy = false, toast = outcome.failure.message)
        }
    }

    fun logout() {
        if (local.value.busy) return
        viewModelScope.launch {
            val cloudRecoveryPending = repository.reauthCloudToken() != null
            // 云端恢复中途也允许退出：退出本身就是「放弃恢复」的一条出路，
            // 清掉半成品快照即可，不要把用户锁在设置页（与 Windows 端保持一致）。
            if (cloudRecoveryPending) repository.clearReauthCloudToken()
            accountManager.logout()
            recoveryManager.cancel()
            syncEngine.bootstrap()
            _recovery.value = null
            local.value = local.value.copy(
                toast = if (cloudRecoveryPending) {
                    "已退出登录，未完成的云端恢复已放弃（本地数据保留）"
                } else {
                    "已退出登录（本地数据保留）"
                },
            )
        }
    }

    // ---- 永久删除账号：三阶段确认 ----
    //
    // 三个阶段都从 local 里读最新值再改，避免用户连点或阶段切换时用旧状态覆盖新状态。
    // 任何阶段 cancel 都只是把 deleteAccount 置空：令牌随即丢弃，什么都不发生。

    /** 打开第一阶段的警告页，并拉一次预检（能删吗、被什么挡住、会删掉多少）。 */
    fun openDeleteAccount() {
        if (local.value.deleteAccount != null) return
        local.value = local.value.copy(
            deleteAccount = DeleteAccountUiState(stage = DeleteStage.WARNING),
        )
        viewModelScope.launch {
            val result = apiCall(json) { accountApi.preflight() }
            updateDeleteAccount { dialog ->
                when (result) {
                    is ApiResult.Success -> dialog.copy(
                        preflight = result.value,
                        error = null,
                        busy = false,
                    )
                    is ApiResult.Failure -> dialog.copy(
                        error = result.failure.message,
                        busy = false,
                    )
                }
            }
        }
    }

    /** 第一阶段读完警告后进入密码验证（按钮在倒计时结束前是禁用的）。 */
    fun continueToPassword() {
        updateDeleteAccount { it.copy(stage = DeleteStage.PASSWORD, error = null) }
    }

    /** 任何阶段取消：丢弃令牌，服务端不留任何东西。 */
    fun cancelDeleteAccount() {
        if (local.value.deleteAccount?.busy == true) return
        local.value = local.value.copy(deleteAccount = null)
    }

    /** 第二阶段：用密码换一次性令牌。密码校验失败时留在本阶段，可以重试。 */
    fun submitDeletePassword(password: String) {
        val dialog = local.value.deleteAccount ?: return
        if (dialog.busy || password.isBlank()) return
        updateDeleteAccount { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            val result = apiCall(json) {
                accountApi.prepare(DeletePrepareRequest(password = password))
            }
            updateDeleteAccount { current ->
                when (result) {
                    is ApiResult.Success -> current.copy(
                        stage = DeleteStage.CONFIRM,
                        token = result.value.token,
                        preflight = result.value.summary,
                        busy = false,
                        error = null,
                    )
                    is ApiResult.Failure -> current.copy(
                        busy = false,
                        error = result.failure.message,
                    )
                }
            }
        }
    }

    /** 第三阶段：真正执行。成功后清本地库并退出登录。 */
    fun confirmDeleteAccount() {
        val dialog = local.value.deleteAccount ?: return
        val token = dialog.token ?: return
        if (dialog.busy) return
        updateDeleteAccount { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            val result = apiCall(json) {
                accountApi.deleteAccount(DeleteConfirmRequest(token = token))
            }
            when (result) {
                is ApiResult.Success -> finishAccountDeletion()
                is ApiResult.Failure -> updateDeleteAccount { current ->
                    current.copy(busy = false, error = result.failure.message)
                }
            }
        }
    }

    private fun updateDeleteAccount(transform: (DeleteAccountUiState) -> DeleteAccountUiState) {
        local.update { current ->
            val dialog = current.deleteAccount ?: return@update current
            current.copy(deleteAccount = transform(dialog))
        }
    }

    private suspend fun finishAccountDeletion() {
        // 服务端已经删掉了，本地必须跟着清空；清不掉也要退出登录，不能停在半截状态。
        // resetForAccount 会先备份本地库再清 op_log，备份失败会抛异常（磁盘满等）。
        val cleared = runCatching { repository.resetForAccount(null) }.isSuccess
        runCatching { accountManager.logout() }
        recoveryManager.cancel()
        syncEngine.bootstrap()
        _recovery.value = null
        local.value = local.value.copy(
            deleteAccount = null,
            toast = if (cleared) {
                "账号已永久删除"
            } else {
                "账号已删除，但本地缓存未能清除，请在系统里清除应用数据"
            },
        )
    }

    fun setAiEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsStore.update { it.copy(aiEnabled = enabled) } }
    }

    fun setAiImageInput(enabled: Boolean) {
        viewModelScope.launch { settingsStore.update { it.copy(aiImageInput = enabled) } }
    }

    /** 危险操作开关：默认关闭，关闭时 AI 不得标记完成或删除任务。 */
    fun setAiAllowDestructive(enabled: Boolean) {
        viewModelScope.launch { settingsStore.update { it.copy(aiAllowDestructive = enabled) } }
    }

    fun setAiEndpoint(endpoint: String) {
        viewModelScope.launch { settingsStore.update { it.copy(aiEndpoint = endpoint.trim()) } }
    }

    fun setAiModel(model: String) {
        viewModelScope.launch { settingsStore.update { it.copy(aiModel = model.trim()) } }
    }

    fun setAiThreshold(threshold: Int) {
        viewModelScope.launch {
            settingsStore.update { it.copy(aiConfirmThreshold = threshold.coerceIn(1, 100)) }
        }
    }

    /** AI 召回条数：相关任务按时间排序后最多带多少条进上下文。 */
    fun setAiRecallLimit(limit: Int) {
        viewModelScope.launch {
            settingsStore.update { it.copy(aiRecallLimit = limit.coerceIn(5, 200)) }
        }
    }

    fun saveAiKey(apiKey: String) {
        viewModelScope.launch {
            aiKeyStore.save(apiKey.trim())
            aiKeyConfigured.value = true
            local.value = local.value.copy(toast = "API 密钥已加密保存")
        }
    }

    fun clearAiKey() {
        viewModelScope.launch {
            aiKeyStore.clear()
            aiKeyConfigured.value = false
            local.value = local.value.copy(toast = "已清除 API 密钥")
        }
    }

    fun setNotifications(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(notifications = enabled) }
            reminderScheduler.rescheduleAll()
        }
    }

    fun setExactAlarm(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(exactAlarm = enabled) }
            reminderScheduler.rescheduleAll()
            refreshReminderPermissions()
        }
    }

    fun setDndEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsStore.update { it.copy(dndEnabled = enabled) } }
    }

    /** 提前提醒：0 表示准点，最大 24 小时。 */
    fun setReminderLead(minutes: Int) {
        viewModelScope.launch {
            settingsStore.update { it.copy(reminderLead = minutes.coerceIn(0, 1440)) }
            reminderScheduler.rescheduleAll()
        }
    }

    fun setDndWindow(start: String, end: String): Boolean {
        val pattern = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")
        if (!pattern.matches(start.trim()) || !pattern.matches(end.trim())) return false
        viewModelScope.launch {
            settingsStore.update { it.copy(dndStart = start.trim(), dndEnd = end.trim()) }
        }
        return true
    }

    // ---- 数据通道 ----

    fun setDshChannelEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(dshChannelEnabled = enabled) }
            if (enabled) dshManager.start() else dshManager.stop()
        }
    }

    fun setDshPreferIme(prefer: Boolean) {
        viewModelScope.launch {
            settingsStore.update { it.copy(dshPreferIme = prefer) }
            dshManager.refreshNow()
        }
    }

    fun refreshDsh() {
        dshManager.refreshNow()
        local.value = local.value.copy(toast = "正在重建数据通道…")
    }

    /** 撤销输入法通道：成功即服务端已吊销；失败则停在「待同步」，由下次联网补调。 */
    fun revokeIme() {
        viewModelScope.launch {
            val ok = dshManager.revokeIme()
            local.value = local.value.copy(
                toast = if (ok) {
                    "已撤销输入法通道（推送与剪贴板一起停止）"
                } else {
                    "已在本机停止，待联网后同步到服务端"
                },
            )
            if (ok) dshManager.refreshNow()
        }
    }

    /** 重新启用：撤销是终态，必须显式操作，且会生成一个新的输入法设备。 */
    fun reenableIme() {
        viewModelScope.launch {
            val ok = dshManager.reenableIme()
            local.value = local.value.copy(
                toast = if (ok) "已重新启用输入法通道，请在输入法面板确认" else "重新启用失败，请检查网络或先完成撤销",
            )
        }
    }

    /** 断网撤销的补调：成功后界面的「待同步」才会变成「已撤销」。 */
    fun retryImeRevoke() {
        viewModelScope.launch {
            val ok = dshManager.retryPendingRevoke()
            local.value = local.value.copy(
                toast = if (ok) "服务端已确认撤销" else "服务端还没确认，请检查网络后重试",
            )
        }
    }

    fun showToast(message: String?) {
        local.value = local.value.copy(toast = message)
    }

    // ---- 后台存活 ----

    fun setKeepAliveMode(mode: String) {
        viewModelScope.launch {
            settingsStore.update { it.copy(keepAliveMode = mode) }
            keepAliveManager.applyMode(mode)
            refreshKeepAliveInfo()
            local.value = local.value.copy(toast = "后台保活：${keepAliveModeLabel(mode)}")
        }
    }

    fun refreshKeepAliveInfo() {
        viewModelScope.launch {
            val stats: KeepAliveStats = keepAliveManager.stats()
            keepAliveInfo.value = KeepAliveInfo(
                batteryWhitelisted = keepAliveManager.isIgnoringBatteryOptimizations(),
                lastBeatMs = stats.lastBeatMs,
                beatCount = stats.beatCount,
            )
        }
    }

    fun openBatteryWhitelist() {
        val opened = keepAliveManager.requestIgnoreBatteryOptimizations()
        local.value = local.value.copy(
            toast = if (opened) "请在系统页面允许后台运行" else "无法打开电池优化设置",
        )
        refreshKeepAliveInfo()
    }

    fun openAutoStart() {
        val opened = keepAliveManager.openAutoStartSettings()
        local.value = local.value.copy(
            toast = if (opened) "请在系统页面允许自启动" else "无法打开自启动设置，请手动在系统设置中查找",
        )
    }

    fun openKeepAliveChannel() {
        keepAliveManager.openNotificationChannelSettings(KeepAliveManager.CHANNEL_KEEPALIVE)
    }

    private fun keepAliveModeLabel(mode: String): String = when (mode) {
        KeepAliveModes.OFF -> "关闭"
        KeepAliveModes.SERVICE -> "常驻服务"
        else -> "心跳（推荐）"
    }

    companion object {
        val themeOptions = listOf(ThemeModes.LIGHT, ThemeModes.DARK, ThemeModes.OLED, ThemeModes.SYSTEM)
        val themeLabels = listOf("浅色", "深色", "纯黑", "跟随系统")
        val startupLabels = listOf("主界面", "上次")
        val startupValues = listOf(StartupModes.MAIN, StartupModes.LAST)
    }
}
