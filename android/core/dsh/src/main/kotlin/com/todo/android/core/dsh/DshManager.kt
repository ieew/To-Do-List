package com.todo.android.core.dsh

import android.content.Context
import android.provider.Settings
import com.todo.android.core.data.db.DshClaimDao
import com.todo.android.core.data.db.DshClaimEntity
import com.todo.android.core.data.db.MetaDao
import com.todo.android.core.data.db.MetaEntity
import com.todo.android.core.data.settings.SettingsStore
import com.todo.android.core.network.ApiResult
import com.todo.android.core.network.api.DshApi
import com.todo.android.core.network.apiCall
import com.todo.android.core.network.session.SessionManager
import com.todo.android.core.network.wire.DshAckRequest
import com.todo.android.core.network.wire.DshAppCreateRequest
import com.todo.android.core.network.wire.DshMessage
import com.todo.android.core.network.wire.DshRegisterRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * 新数据通道（dsh）在 Android 端的唯一入口。
 *
 * 职责边界：
 * - **设备与凭证**：App 自己的 `dsh-app-*` 设备用账号 Bearer 续期；输入法插件用
 *   `dsh-ime-*` 设备 + 设备级凭证，由 App 首次签发、插件自主续期（见 server-protocol §15.12）。
 * - **消息**：pull → 发到 [messages] → ack → 推进游标。通知/提醒如何展示由 `core:reminder` 决定。
 * - **通道选择**：输入法是默认输入法且开关打开 → 插件负责实时 nudge，App 只做安全轮询；
 *   否则 App 自建 MQTT；再不行退化为轮询。
 * - **去重**：`dsh_claim` 表做「单一展示者」，App 与插件都通过同一个 provider 认领。
 */
@Singleton
class DshManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: DshApi,
    private val sessionManager: SessionManager,
    private val settingsStore: SettingsStore,
    private val metaDao: MetaDao,
    private val claimDao: DshClaimDao,
    private val inboxDao: com.todo.android.core.data.db.DshInboxDao,
    private val mqtt: DshMqtt,
    private val json: Json,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow(DshStatus())
    val status = _status.asStateFlow()

    private val _messages = MutableSharedFlow<DshMessage>(extraBufferCapacity = 128)
    val messages = _messages.asSharedFlow()

    /** 「其它设备写了数据」的信号：上层收到后立即 `syncEngine.runOnce()`。 */
    private val _syncSignals = MutableSharedFlow<DshSyncSignal>(
        extraBufferCapacity = 8,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val syncSignals = _syncSignals.asSharedFlow()

    private var started = false
    private var pollJob: Job? = null
    /** 上次判活时间与「连续几次 ping 成功」——让出主通道要求连续 N 次（§6.7）。 */
    private var lastProbeAt = 0L
    /** 本轮连接生命周期开始时刻：决定「冷启动补投」窗口（§6.4）。 */
    private var startedAt = 0L
    private var lastPullPersistAt = 0L
    private var imeProbeOkStreak = 0
    /** 连续几次 ping 失败才认定主通道不在了（进程被 ping 唤醒需要时间）。 */
    private var imeProbeFailStreak = 0
    private var stateReceiver: android.content.BroadcastReceiver? = null
    /** boot() 可能被多处并发触发；注册/签凭证串行化，避免一次启动注册出两个设备。 */
    private val deviceLock = Mutex()
    private var appTicket: String = ""
    /** §5.3：自管重连的退避状态。 */
    private var reconnectJob: Job? = null
    @Volatile
    private var failStreak: Int = 0
    private var appTicketExpiresAt: Long = 0L

    /** 由 Application / KeepAliveService 调用；重复调用只会重新确认一次状态。 */
    @Synchronized
    fun start() {
        started = true
        startedAt = System.currentTimeMillis()
        registerImeStateReceiver()
        scope.launch { runGuarded { boot() } }
    }

    @Synchronized
    fun stop() {
        started = false
        stateReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        stateReceiver = null
        pollJob?.cancel()
        pollJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        failStreak = 0
        mqtt.disconnect()
        _status.value = _status.value.copy(enabled = false, mode = DshMode.OFF, connected = false)
    }

    /** 账号切换 / 退出登录时清空通道状态（凭证哈希已在服务端随吊销/重新注册失效）。 */
    suspend fun reset() {
        runGuarded {
            mqtt.disconnect()
            listOf(
                APP_DEVICE_ID,
                IME_DEVICE_ID,
                IME_CREDENTIAL,
                IME_CREDENTIAL_EXP,
                IME_APP_TOKEN,
                CURSOR,
                LAST_PULL_AT,
                IME_STATUS,
                IME_REVOKED_AT,
                IME_REVOKE_PENDING,
            ).forEach { metaDao.delete(it) }
            _status.value = DshStatus()
        }
    }

    fun refreshNow() {
        // 用户点「重建」就是想要最新结论，别等下一个兜底周期
        scope.launch { runGuarded { probeAndAdjust(trusted = true) } }
        scope.launch { runGuarded { boot(forceReconnect = true) } }
    }

    /** 插件发来 nudge / 用户手动刷新时调用。 */
    fun pullNow(source: String = "manual") {
        scope.launch {
            runGuarded {
                if (source == "nudge") {
                    _status.value = _status.value.copy(lastNudgeAt = System.currentTimeMillis())
                }
                pullUntilIdle()
            }
        }
    }

    /** 数据变更信号：让 op 同步立即跑一轮（由 AppViewModel 收集）。 */
    fun requestDataSync(seq: Long = 0L, workspaces: List<String> = emptyList()) {
        _syncSignals.tryEmit(DshSyncSignal(seq = seq, workspaces = workspaces))
    }

    /**
     * 单一展示者：`INSERT OR IGNORE` 成功才返回 true。
     * 输入法插件通过 provider 调用到这里，App 内部也走这里。
     */
    /**
     * 通用消息的跨端认领（§8.1）：同一条 msg_id 只允许一端展示。
     *
     * 返回 true 表示「我抢到了，可以展示」；false 表示另一端已经在展示。
     * 认领是去重优化：读不到、异常、超时都按 true 处理（宁可重复一次，也不要都不弹）。
     */
    suspend fun claimMessage(msgId: String, source: String): Boolean {
        if (msgId.isBlank()) return true
        return try {
            val rowId = claimDao.claim(
                DshClaimEntity(
                    dedupeKey = "msg|$msgId",
                    claimedAt = System.currentTimeMillis(),
                    source = source,
                ),
            )
            claimDao.prune(System.currentTimeMillis() - CLAIM_TTL_MS)
            rowId > 0
        } catch (_: Throwable) {
            true
        }
    }

    suspend fun claimReminder(
        workspaceId: String,
        taskId: String,
        remindAt: Long,
        source: String,
    ): Boolean {
        if (taskId.isBlank() || remindAt <= 0) return false
        val key = "$workspaceId|$taskId|$remindAt"
        val rowId = claimDao.claim(
            DshClaimEntity(dedupeKey = key, claimedAt = System.currentTimeMillis(), source = source),
        )
        claimDao.prune(System.currentTimeMillis() - CLAIM_TTL_MS)
        return rowId > 0
    }

    // ------------------------------------------------------------ 撤销输入法通道（§5.5）

    /**
     * 撤销输入法通道。权威在服务端：本地先停发、再调 revoke。
     *
     * 顺序不能反：先断本地（清凭证、写 pending）再请求服务端，这样即使请求失败，
     * 插件也拿不到新凭证；失败时状态停在 [DshStatus.imeRevokePending]，由下次联网补调。
     *
     * **绝不删除 [IME_DEVICE_ID]**：删了下次启动会造一台全新设备并重新签发，撤销当场失效。
     */
    suspend fun revokeIme(): Boolean {
        val deviceId = metaDao.get(IME_DEVICE_ID).orEmpty().takeIf { it.isNotBlank() }
        stopImeLocally()
        metaDao.put(MetaEntity(IME_REVOKE_PENDING, "1"))
        refreshRevokeState()
        if (deviceId == null) {
            // 本地没有设备记录时没有可吊销的远端对象，但用户的意图是「关掉这条通道」：
            // 必须落 revoked_at，否则 authorizePayload 的 closed 判断不成立，
            // 插件下一个 dsh_authorize 还能拿到新凭证 —— 点了撤销却什么都没停。
            metaDao.delete(IME_REVOKE_PENDING)
            metaDao.put(MetaEntity(IME_REVOKED_AT, System.currentTimeMillis().toString()))
            refreshRevokeState()
            return true
        }
        return when (val result = apiCall(json) { api.revoke(deviceId) }) {
            is ApiResult.Success -> {
                metaDao.delete(IME_REVOKE_PENDING)
                metaDao.put(MetaEntity(IME_REVOKED_AT, System.currentTimeMillis().toString()))
                refreshRevokeState()
                true
            }
            is ApiResult.Failure -> {
                // 服务端大概率已经有这条设备，404 说明它本来就不存在 —— 也算撤干净。
                if (result.failure.httpStatus == 404) {
                    metaDao.delete(IME_REVOKE_PENDING)
                    metaDao.put(MetaEntity(IME_REVOKED_AT, System.currentTimeMillis().toString()))
                    refreshRevokeState()
                    true
                } else {
                    _status.value = _status.value.copy(lastError = result.failure.message)
                    false
                }
            }
        }
    }

    /** 断网撤销的补调入口；成功后才落 revoked_at，进而在界面上从「待同步」变「已撤销」。 */
    suspend fun retryPendingRevoke(): Boolean {
        if (metaDao.get(IME_REVOKE_PENDING) != "1") return false
        val deviceId = metaDao.get(IME_DEVICE_ID).orEmpty().takeIf { it.isNotBlank() } ?: run {
            metaDao.delete(IME_REVOKE_PENDING)
            refreshRevokeState()
            return true
        }
        return when (val result = apiCall(json) { api.revoke(deviceId) }) {
            is ApiResult.Success -> {
                metaDao.delete(IME_REVOKE_PENDING)
                metaDao.put(MetaEntity(IME_REVOKED_AT, System.currentTimeMillis().toString()))
                refreshRevokeState()
                true
            }
            is ApiResult.Failure -> {
                if (result.failure.httpStatus == 404) {
                    metaDao.delete(IME_REVOKE_PENDING)
                    metaDao.put(MetaEntity(IME_REVOKED_AT, System.currentTimeMillis().toString()))
                    refreshRevokeState()
                    true
                } else {
                    false
                }
            }
        }
    }

    /**
     * 重新启用：旧的 `dsh-ime-*` 已 revoked 且不能再次注册（409），所以必须换新 device_id。
     * pending 期间禁止调用 —— 否则会出现「旧设备没撤干净又发了一张新凭证」的空档。
     */
    suspend fun reenableIme(): Boolean {
        // 注意：不要在这里拿 deviceLock —— ensureImeDevice() 自己会拿，Mutex 不可重入。
        if (metaDao.get(IME_REVOKE_PENDING) == "1") return false
        metaDao.delete(IME_DEVICE_ID)
        metaDao.delete(IME_REVOKED_AT)
        metaDao.delete(IME_CREDENTIAL)
        metaDao.delete(IME_CREDENTIAL_EXP)
        metaDao.delete(IME_APP_TOKEN)
        metaDao.delete(IME_STATUS)
        refreshRevokeState()
        ensureImeDevice()
        return metaDao.get(IME_CREDENTIAL)?.isNotBlank() == true
    }

    /** 撤销时本地先停：凭证、过期时间、状态一律清掉；device_id 保留。 */
    private suspend fun stopImeLocally() {
        metaDao.delete(IME_CREDENTIAL)
        metaDao.delete(IME_CREDENTIAL_EXP)
        // 应用令牌不在这里删：authorizePayload 用 imeChannelClosed() 统一拦，
        // closed 期间下发的就是空串。令牌要留到服务端吊销成功后再清，否则 app_id 一丢
        // 就永远无法回收那条服务端记录。
        metaDao.delete(IME_STATUS)
        _status.value = _status.value.copy(connected = false)
    }

    /**
     * 吊销插件用的应用令牌：App 保留随时回收推送权限的能力。
     *
     * 失败时本地仍然清掉——设备本身已撤销，插件拿不到新凭证，留着旧令牌也无用。
     * 服务端可能残留一条已失效的 app 记录，但**当前没有任何「应用凭证」界面**可以清理它
     * （`GET /v1/dsh/apps` 在安卓与 Windows 都还没有消费方），所以这里不做无限重试，
     * 只把失败原因留给设置页的 lastError。将来若补该界面，删除动作必须同步清掉
     * IME_APP_ID / IME_APP_TOKEN，否则插件会拿着已吊销的令牌反复 401。
     */
    private suspend fun revokeAppToken() {
        val appId = metaDao.get(IME_APP_ID).orEmpty()
        if (appId.isNotBlank()) {
            when (val result = apiCall(json) { api.deleteApp(appId) }) {
                is ApiResult.Success -> Unit
                is ApiResult.Failure -> if (result.failure.httpStatus != 404) {
                    // 404 表示服务端已经没有这条，与成功等价。
                    _status.value = _status.value.copy(lastError = result.failure.message)
                }
            }
        }
        metaDao.delete(IME_APP_ID)
        metaDao.delete(IME_APP_TOKEN)
    }

    private suspend fun refreshRevokeState() {
        _status.value = _status.value.copy(
            imeRevokedAt = metaDao.get(IME_REVOKED_AT)?.toLongOrNull() ?: 0L,
            imeRevokePending = metaDao.get(IME_REVOKE_PENDING) == "1",
        )
    }

    private suspend fun imeChannelClosed(): Boolean {
        val pending = metaDao.get(IME_REVOKE_PENDING) == "1"
        val revoked = (metaDao.get(IME_REVOKED_AT)?.toLongOrNull() ?: 0L) > 0L
        return pending || revoked
    }

    /**
     * 当前是否由主通道（输入法插件）承担实时投递。
     *
     * 展示侧用它决定「要不要让插件先认领」：两条通道都会收到同一条消息，
     * 认领是先到先得，App 抢到就会变成「App 弹、插件不弹」——而用户的预期
     * 恰恰相反（插件常驻、通知更及时）。所以 App 认领前先等一小会儿。
     */
    fun isImeModeActive(): Boolean {
        val s = _status.value
        return s.enabled && s.mode == DshMode.IME && s.imeAlive
    }

    /** 插件授权信息（provider 的 `dsh_authorize` 直接拿这个）。 */
    suspend fun authorizePayload(): Map<String, Any?> {
        runGuarded { ensureImeDevice() }
        val settings = settingsStore.current()
        val session = sessionManager.load()
        val closed = imeChannelClosed()
        return mapOf(
            DshContract.EXTRA_AVAILABLE to (
                !closed && session?.hasCredentials == true && _status.value.imeDeviceId.isNotEmpty()
                ),
            DshContract.EXTRA_SERVER to (session?.serverUrl ?: settings.serverUrl),
            DshContract.EXTRA_USER_ID to (session?.userId ?: ""),
            DshContract.EXTRA_DEVICE_ID to _status.value.imeDeviceId,
            DshContract.EXTRA_CREDENTIAL to if (closed) "" else (metaDao.get(IME_CREDENTIAL) ?: ""),
            DshContract.EXTRA_CREDENTIAL_EXP to if (closed) {
                0L
            } else {
                metaDao.get(IME_CREDENTIAL_EXP)?.toLongOrNull() ?: 0L
            },
            DshContract.EXTRA_APP_TOKEN to if (closed) "" else (metaDao.get(IME_APP_TOKEN) ?: ""),
            DshContract.EXTRA_DND_ENABLED to settings.dndEnabled,
            DshContract.EXTRA_DND_START to settings.dndStart,
            DshContract.EXTRA_DND_END to settings.dndEnd,
            DshContract.EXTRA_REMINDER_LEAD to settings.reminderLead,
            DshContract.EXTRA_NOTIFICATIONS to settings.notifications,
        )
    }

    /** 插件续期后回写轮换后的凭证；只接受更晚的过期时间，避免旧请求覆盖新值。
     *  空凭证表示「插件明确报告失效」，此时清掉映射，下次 authorize 会重新签发。 */
    suspend fun updateImeCredential(credential: String, expiresAt: Long) {
        if (credential.isBlank()) {
            metaDao.delete(IME_CREDENTIAL)
            metaDao.delete(IME_CREDENTIAL_EXP)
            return
        }
        val currentExp = metaDao.get(IME_CREDENTIAL_EXP)?.toLongOrNull() ?: 0L
        if (expiresAt in 1 until currentExp) return
        metaDao.put(MetaEntity(IME_CREDENTIAL, credential))
        metaDao.put(MetaEntity(IME_CREDENTIAL_EXP, expiresAt.toString()))
    }

    /** 插件把 MQTT 连接状态回写，设置页据此显示「已连接 / 未连接」。 */
    suspend fun noteImeStatus(
        connected: Boolean,
        error: String,
        version: String = "",
        protocol: Int = 0,
    ) {
        metaDao.put(
            MetaEntity(
                IME_STATUS,
                json.encodeToString(
                    ImeStatus.serializer(),
                    ImeStatus(connected, error, version, protocol),
                ),
            ),
        )
        _status.value = _status.value.copy(
            connected = connected,
            lastError = if (connected) "" else error,
            imeVersion = version,
            imeProtocol = protocol,
        )
    }

    // ------------------------------------------------------------ 内部

    private suspend fun boot(forceReconnect: Boolean = false) {
        val settings = settingsStore.current()
        val session = sessionManager.load()
        if (!settings.dshChannelEnabled || session?.hasCredentials != true) {
            mqtt.disconnect()
            _status.value = _status.value.copy(
                enabled = false,
                mode = DshMode.OFF,
                connected = false,
                // 通道关着也要显示真实的设备号：否则界面上永远是「未授权」，
                // 撤销时到底有没有可吊销的对象就看不出来了。
                appDeviceId = metaDao.get(APP_DEVICE_ID).orEmpty(),
                imeDeviceId = metaDao.get(IME_DEVICE_ID).orEmpty(),
            )
            // 通道关着也可能已经撤销过（撤销是终态），界面要能显示出来。
            refreshRevokeState()
            return
        }
        val cursor = metaDao.get(CURSOR)?.toLongOrNull() ?: 0L
        // §6.7：不能只看「trime 是不是默认输入法」——设成默认 ≠ 插件活着。
        // 插件 dex 没加载、通道开关关了、崩了没重启，都会让 App 一直等一个不存在的通道，
        // 结果是两边都不工作且没有任何提示。所以直接问它：800ms 没应答就自己接管。
        val probed = if (settings.dshPreferIme) ImeProbe.probe(context) else null
        val imeMode = settings.dshPreferIme && probed?.healthy == true
        if (probed != null) {
            _status.value = _status.value.copy(imeAlive = probed.alive)
            if (probed.alive) {
                _status.value = _status.value.copy(
                    imeVersion = probed.version,
                    imeProtocol = probed.protocol,
                )
            }
        }
        _status.value = _status.value.copy(
            enabled = true,
            mode = if (imeMode) DshMode.IME else DshMode.SELF,
            cursor = cursor,
            lastPullAt = metaDao.get(LAST_PULL_AT)?.toLongOrNull() ?: 0L,
        )
        // 断网撤销的补调：先于任何签发动作，避免在「服务端还没吊销」时又续出一张新凭证。
        runGuarded { retryPendingRevoke() }
        refreshRevokeState()

        // 无论哪种形态，App 都要自己 pull/ack（插件只提供 nudge 与剪贴板）。
        ensureAppDevice()
        if (imeMode) {
            // 输入法负责实时推送；App 仍保留 60s 安全轮询，防止插件被系统冻结。
            mqtt.disconnect()
            // IME 模式下 App 自己不建长连接，connected 只由插件回写（dsh_status）而来；
            // 进程重启后先恢复最后已知状态，否则界面会一直显示「未连接」。
            val known = lastImeStatus()
            _status.value = _status.value.copy(
                connected = known?.connected == true,
                lastError = known?.error.orEmpty(),
                imeVersion = known?.version.orEmpty(),
                imeProtocol = known?.protocol ?: 0,
            )
            runGuarded { ensureImeDevice() }
        } else if (forceReconnect || !mqtt.connected) {
            connectMqtt()
        }
        startPolling()
        runGuarded { pullUntilIdle() }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                val wait = DshPollPolicy.intervalMs(
                    now = System.currentTimeMillis(),
                    startedAt = startedAt,
                    online = _status.value.connected || mqtt.connected,
                    lastNudgeAt = _status.value.lastNudgeAt,
                )
                delay(wait)
                // §6.4：新鲜信号期内不主动拉，只把计时器往后推——活跃期完全靠推送
                if (!DshPollPolicy.shouldPoll(
                        System.currentTimeMillis(),
                        _status.value.connected || mqtt.connected,
                        _status.value.lastNudgeAt,
                    )
                ) {
                    continue
                }
                runGuarded { pullUntilIdle() }
                // 主通道「看起来在线」时每 15 分钟确认一次（§6.7 的 ping 时机之一）
                if (System.currentTimeMillis() - lastProbeAt >= PROBE_INTERVAL_MS) {
                    lastProbeAt = System.currentTimeMillis()
                    runGuarded { probeAndAdjust() }
                }
            }
        }
    }

    /**
     * 判活后的互斥调整（§6.7）。
     *
     * 宁可短暂双连，也不要出现两条通道都沉默的空档：插件一没应答就立刻接管，
     * 但接管之后要连续 3 次 ping 成功才让回去——单次成功可能只是它刚重连上。
     */
    /**
     * 插件状态一变就立刻复判，不用等 60 秒轮询——这把「插件回来了 App 多久知道」
     * 从最长 3 分钟压到一个广播的时间。插件只在结论变化时发一次，不是心跳。
     */
    private fun registerImeStateReceiver() {
        if (stateReceiver != null) return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, intent: android.content.Intent?) {
                // trusted：这是插件自己报的结论，比 800ms 的 ping 权威
                scope.launch { runGuarded { probeAndAdjust(trusted = true) } }
            }
        }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                context,
                r,
                android.content.IntentFilter(DshContract.ACTION_IME_STATE),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            stateReceiver = r
        }.onFailure { _status.value = _status.value.copy(lastError = "无法监听插件状态通知") }
    }

    /**
     * @param trusted 这次探活由插件主动上报触发（`com.todo.android.dsh.STATE`）。
     *   ping 是被动的、只有 800ms；插件自己说「我连上了」比 ping 更权威，不需要再等
     *   连续 3 次成功才让出——否则一次误判要 15 分钟才能收敛回来。
     */
    private suspend fun probeAndAdjust(trusted: Boolean = false) {
        val settings = settingsStore.current()
        if (!settings.dshChannelEnabled || !settings.dshPreferIme) return
        val r = ImeProbe.probe(context)
        _status.value = _status.value.copy(imeAlive = r.alive)
        if (r.alive) {
            _status.value = _status.value.copy(
                imeVersion = r.version,
                imeProtocol = r.protocol,
            )
        }
        when {
            !r.healthy && _status.value.mode == DshMode.IME -> {
                imeProbeOkStreak = 0
                imeProbeFailStreak += 1
                // ping 会把 idle 的输入法进程拉起来，而 Kit 与会话要几百毫秒才建好：
                // 单次超时很可能只是「刚醒还没答上话」。立刻切走会白丢一次主通道，
                // 还要连续 3 次成功才能收回。所以给它一次机会。
                if (imeProbeFailStreak >= PROBE_FAIL_STREAK) {
                    imeProbeFailStreak = 0
                    _status.value = _status.value.copy(mode = DshMode.SELF)
                    connectMqtt()
                }
            }

            r.healthy && _status.value.mode == DshMode.SELF -> {
                imeProbeFailStreak = 0
                imeProbeOkStreak = if (trusted) PROBE_OK_STREAK else imeProbeOkStreak + 1
                if (imeProbeOkStreak >= PROBE_OK_STREAK) {
                    imeProbeOkStreak = 0
                    _status.value = _status.value.copy(mode = DshMode.IME, connected = r.connected)
                    mqtt.disconnect()
                }
            }

            else -> {
                imeProbeOkStreak = 0
                imeProbeFailStreak = 0
            }
        }
    }

    private suspend fun ensureAppDevice() {
        deviceLock.withLock {
            val storedId = metaDao.get(APP_DEVICE_ID)
            val deviceId = storedId ?: "dsh-app-" + randomSuffix()
            val result = apiCall(json) {
                api.register(
                    DshRegisterRequest(name = androidDeviceName(), platform = "android", deviceId = deviceId),
                )
            }
            when (result) {
                is ApiResult.Success -> {
                    metaDao.put(MetaEntity(APP_DEVICE_ID, result.value.deviceId))
                    metaDao.put(
                        MetaEntity(
                            APP_MQTT,
                            json.encodeToString(
                                com.todo.android.core.network.wire.DshMqttEndpoint.serializer(),
                                result.value.mqtt,
                            ),
                        ),
                    )
                    appTicket = result.value.ticket
                    appTicketExpiresAt = result.value.ticketExpiresAt
                    _status.value = _status.value.copy(appDeviceId = result.value.deviceId)
                }

                is ApiResult.Failure -> {
                    _status.value = _status.value.copy(lastError = result.failure.message)
                }
            }
        }
    }

    /**
     * 供「重演计划的设备执行」使用：确保 App 设备已在服务端登记，并返回它的 `device_id`。
     *
     * 服务端 `/v1/devices/key` 只接受属于当前账号、未吊销的 `dsh_devices` 记录，
     * 所以这里复用同一台安装身份而不另外造一个。失败时返回 null，
     * 调用方据此降级为「只能管理计划 / 手动请求」。
     */
    suspend fun ensureRegisteredDeviceId(): String? {
        ensureAppDevice()
        return metaDao.get(APP_DEVICE_ID)?.takeIf { it.isNotBlank() }
    }

    /** 输入法设备：App 首次注册 + 签发凭证；之后插件自主续期，App 只在过期时补签。 */
    private suspend fun ensureImeDevice() = deviceLock.withLock {
        // 已撤销（或撤销待同步）的设备不能再签发：服务端会 409，本地也不该留凭证。
        if (imeChannelClosed()) {
            // 通道已关闭：顺手把应用令牌也从服务端吊销。幂等——appId 已清就直接返回，
            // 因此放在这里而不是 revoke() 的每个成功分支里，天然覆盖「离线撤销、事后补调」。
            revokeAppToken()
            _status.value = _status.value.copy(imeDeviceId = metaDao.get(IME_DEVICE_ID).orEmpty())
            return@withLock
        }
        val storedId = metaDao.get(IME_DEVICE_ID)?.takeIf { it.isNotBlank() }
        val deviceId = storedId ?: "dsh-ime-" + randomSuffix()
        val session = sessionManager.load() ?: return@withLock
        if (storedId == null) {
            when (val registered = apiCall(json) {
                api.register(
                    DshRegisterRequest(name = "输入法", platform = "android-ime", deviceId = deviceId),
                )
            }) {
                is ApiResult.Success -> metaDao.put(MetaEntity(IME_DEVICE_ID, registered.value.deviceId))
                is ApiResult.Failure -> {
                    _status.value = _status.value.copy(lastError = registered.failure.message)
                    return@withLock
                }
            }
        }
        val credential = metaDao.get(IME_CREDENTIAL)
        val expiresAt = metaDao.get(IME_CREDENTIAL_EXP)?.toLongOrNull() ?: 0L
        val needIssue = credential.isNullOrBlank() ||
            expiresAt - System.currentTimeMillis() < CREDENTIAL_RENEW_MARGIN_MS
        if (needIssue && session.userId.isNotBlank()) {
            val target = metaDao.get(IME_DEVICE_ID).orEmpty().ifBlank { deviceId }
            when (val issued = apiCall(json) { api.issueCredential(target) }) {
                is ApiResult.Success -> {
                    metaDao.put(MetaEntity(IME_CREDENTIAL, issued.value.credential))
                    metaDao.put(MetaEntity(IME_CREDENTIAL_EXP, issued.value.credentialExpiresAt.toString()))
                }

                is ApiResult.Failure -> {
                    _status.value = _status.value.copy(lastError = issued.failure.message)
                }
            }
        }
        // 应用令牌：由 App 代插件申请（§5.5 原始设计——插件不持有账号密码，需要推送
        // 能力时由 App 申请 dshapp_ 令牌再经 provider 转发）。只在缺失时创建：创建接口
        // 一次性返回明文、服务端只存 hash，重复申请既回收不了旧令牌，也会堆满凭证列表。
        if (metaDao.get(IME_APP_TOKEN).isNullOrBlank() && session.userId.isNotBlank()) {
            when (val created = apiCall(json) {
                api.createApp(DshAppCreateRequest(name = "输入法插件", scope = "notify"))
            }) {
                is ApiResult.Success -> {
                    metaDao.put(MetaEntity(IME_APP_ID, created.value.appId))
                    metaDao.put(MetaEntity(IME_APP_TOKEN, created.value.token))
                }
                is ApiResult.Failure -> _status.value =
                    _status.value.copy(lastError = created.failure.message)
            }
        }
        val finalId = metaDao.get(IME_DEVICE_ID).orEmpty()
        _status.value = _status.value.copy(imeDeviceId = finalId)
    }

    private fun connectMqtt() {
        scope.launch {
            runGuarded {
                if (!started) return@runGuarded
                // 每次重连前先看票还在不在：Paho 不会替我们续期，带着过期票一定是 421/401
                if (appTicket.isBlank() || appTicketExpiresAt - System.currentTimeMillis() < TICKET_MARGIN_MS) {
                    ensureAppDevice()
                }
                if (appTicket.isBlank()) {
                    scheduleReconnect()
                    return@runGuarded
                }
                val endpoint = lastEndpoint() ?: return@runGuarded
                mqtt.connect(
                    endpoint = endpoint,
                    clientId = _status.value.appDeviceId,
                    ticket = appTicket,
                    keepAliveSeconds = 60,
                    onNudge = { pullNow("nudge") },
                    onSync = { signal -> requestDataSync(signal.seq, signal.workspaces) },
                    onState = { connected, detail ->
                        _status.value = _status.value.copy(
                            connected = connected,
                            lastError = if (connected) "" else detail,
                        )
                        if (connected) {
                            failStreak = 0
                            reconnectJob?.cancel()
                            reconnectJob = null
                        } else if (started) {
                            scheduleReconnect()
                        }
                    },
                )
            }
        }
    }

    /**
     * §5.2/§5.3：自己接管重连。
     *
     * delay = min(2s * 2^n, 60s) * (0.7 + random*0.6)。jitter 不是装饰：服务端重启时所有设备
     * 会在同一秒掉线，没有抖动就会在同一秒一起回来，把一次重启放大成一次雪崩。
     */
    @Synchronized
    private fun scheduleReconnect() {
        if (!started) return
        if (reconnectJob?.isActive == true) return
        val base = 2_000L * (1L shl failStreak.coerceIn(0, 5))
        val delayMs = (minOf(base, 60_000L) * (0.7 + kotlin.random.Random.nextDouble() * 0.6)).toLong()
        failStreak += 1
        reconnectJob = scope.launch {
            delay(delayMs)
            connectMqtt()
        }
    }

    private suspend fun pullUntilIdle() {
        if (!_status.value.enabled) return
        val deviceId = _status.value.appDeviceId.ifBlank { metaDao.get(APP_DEVICE_ID).orEmpty() }
        if (deviceId.isBlank()) return
        var cursor = metaDao.get(CURSOR)?.toLongOrNull() ?: 0L
        var pages = 0
        while (pages < MAX_PAGES) {
            val result = apiCall(json) { api.pull(deviceId = deviceId, since = cursor, limit = PAGE_SIZE) }
            val page = when (result) {
                is ApiResult.Success -> result.value
                is ApiResult.Failure -> {
                    _status.value = _status.value.copy(lastError = result.failure.message)
                    if (result.failure.httpStatus == 401) {
                        // Bearer 失效由 authenticator 负责；设备侧则重新注册一次。
                        ensureAppDevice()
                    }
                    return
                }
            }
            if (page.messages.isNotEmpty()) {
                // §6.1 先落库，再 ack。落库失败就整页不 ack —— 服务端会重投，
                // 而「ack 了却没存下来」是唯一不可恢复的错。
                val now = System.currentTimeMillis()
                val rows = page.messages.map { m ->
                    com.todo.android.core.data.db.DshInboxEntity(
                        msgId = m.msgId,
                        seq = m.seq,
                        kind = m.kind,
                        payload = m.payload?.let { json.encodeToString(JsonElement.serializer(), it) }
                            .orEmpty(),
                        receivedAt = now,
                        expiresAt = if (m.expiresAt > 0) m.expiresAt else now + INBOX_TTL_MS,
                    )
                }
                // §8.2：只看这一批里最慢的一条——平均值会掩盖长尾，而用户感受到的是长尾。
                val nowMs = System.currentTimeMillis()
                page.messages.maxOfOrNull { (nowMs - it.createdAt).coerceAtLeast(0) }?.let { lag ->
                    _status.value = _status.value.copy(lastDeliverLagMs = lag)
                }
                val inserted = runCatching { inboxDao.insertIgnore(rows) }
                if (inserted.isFailure) {
                    _status.value = _status.value.copy(lastError = "本地队列写入失败，暂停拉取")
                    return
                }
                // 落库成功才把消息交给「新消息提示」：这条流现在只是提示，丢了不影响正确性，
                // 真正的展示由 presenter 从 dsh_inbox 里读。
                page.messages.forEach { _messages.tryEmit(it) }
                // dsh_inbox 只增不减会长到几十万行（每 20 秒一轮拉取），此前没有任何清理调用。
                // 按 **expires_at 已过期** 判断而不是固定时间窗：服务端允许 ttl_s 长达 30 天
                // （schemas.py le=30*24*3600），用固定窗口会误删尚未过期的消息。
                // 展示端只取 `displayed_at IS NULL AND expires_at > now`，所以已过期的
                // 记录不可能再被展示，删之安全。失败不影响本轮接收。
                runCatching { inboxDao.purgeExpired(now) }
            }
            val accepted = page.messages.map { it.seq }
            if (accepted.isNotEmpty()) {
                when (val ack = apiCall(json) { api.ack(DshAckRequest(deviceId, accepted)) }) {
                    is ApiResult.Success -> Unit
                    is ApiResult.Failure -> {
                        _status.value = _status.value.copy(lastError = ack.failure.message)
                        return
                    }
                }
            }
            // A4：没有新消息就不写游标——否则每次空轮询都要落一次盘（30 秒一次的写放大）。
            if (accepted.isNotEmpty()) {
                cursor = maxOf(cursor, page.nextSeq)
                metaDao.put(MetaEntity(CURSOR, cursor.toString()))
            }
            val pulledAt = System.currentTimeMillis()
            _status.value = _status.value.copy(
                cursor = cursor,
                lastPullAt = pulledAt,
                lastError = "",
            )
            // lastPullAt 只用于展示与判活，没必要每次落库：内存态为主，每 5 分钟最多写一次。
            if (pulledAt - lastPullPersistAt >= LAST_PULL_PERSIST_MS) {
                lastPullPersistAt = pulledAt
                metaDao.put(MetaEntity(LAST_PULL_AT, pulledAt.toString()))
            }
            pages += 1
            if (!page.hasMore) break
        }
    }

    private suspend fun lastImeStatus() = runCatching {
        metaDao.get(IME_STATUS)?.let { json.decodeFromString(ImeStatus.serializer(), it) }
    }.getOrNull()

    private suspend fun lastEndpoint() = runCatching {
        metaDao.get(APP_MQTT)?.let {
            json.decodeFromString(com.todo.android.core.network.wire.DshMqttEndpoint.serializer(), it)
        }
    }.getOrNull()

    private fun isTrimeDefaultIme(): Boolean = runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            .orEmpty()
            .contains(DshContract.IME_HOST_PACKAGE)
    }.getOrDefault(false)

    /** 登录会话展示用的设备名：与推送设备注册时用同一来源，避免面板里出现随机 id。 */
    fun deviceDisplayName(): String = androidDeviceName()

    private fun androidDeviceName(): String =
        (Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            ?: android.os.Build.MODEL ?: "Android").take(48)

    private fun randomSuffix(): String {
        val bytes = ByteArray(4)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private suspend inline fun runGuarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            // 通道是旁路：任何异常都不能影响主流程（尤其不能闪退）。
        }
    }

    @Serializable
    private data class ImeStatus(
        val connected: Boolean,
        val error: String,
        /** 旧版本存下来的记录没有这两个字段，给默认值才能反序列化（协议只增不改）。 */
        val version: String = "",
        val protocol: Int = 0,
    )
    companion object {
        const val APP_DEVICE_ID = "dsh_app_device_id"
        const val IME_DEVICE_ID = "dsh_ime_device_id"
        const val IME_CREDENTIAL = "dsh_ime_credential"
        const val IME_CREDENTIAL_EXP = "dsh_ime_credential_exp"
        /**
         * 插件用的应用令牌（`dshapp_`），由 App 代为申请后经 provider 转发（§5.5 原始设计）。
         *
         * 创建接口只返回一次明文、服务端只存 hash，所以必须持久化复用：每次授权都新建会让
         * 用户的「应用凭证」列表不断堆积，也会让旧令牌永远无法回收。
         */
        const val IME_APP_TOKEN = "dsh_ime_app_token"
        /** 与应用令牌配套的 app_id：撤销时靠它去服务端吊销，避免令牌留在服务端无法回收。 */
        const val IME_APP_ID = "dsh_ime_app_id"
        const val CURSOR = "dsh_cursor"
        const val LAST_PULL_AT = "dsh_last_pull_at"
        const val IME_STATUS = "dsh_ime_status"
        const val IME_REVOKED_AT = "dsh_ime_revoked_at"
        const val IME_REVOKE_PENDING = "dsh_ime_revoke_pending"
        const val APP_MQTT = "dsh_app_mqtt"

        /** §5.3：票据剩余不足这么久就先续期，留出一次握手的时间。 */
        const val TICKET_MARGIN_MS = 60_000L

        /** 未展示记录的保留时长：超过就不再弹（开机补显时只记为 skipped）。 */
        const val INBOX_TTL_MS = 24L * 3600_000L



        /**
         * 5 分钟一次兜底。
         *
         * 及时性不靠它：插件状态一变会主动发 `com.todo.android.dsh.STATE`，App 收到立刻复判。
         * 之所以不能更勤——ping 是广播，会把处于 idle 的 Trime 进程从零拉起
         * （logcat 里能看到 `SmartPower: com.nirenr.trime … broadcast start Intent { act=com.dshkit.CMD }`）。
         * 为了探活反而叫醒最该省的那个进程，方向是错的。
         */
        private const val PROBE_INTERVAL_MS = 5L * 60_000L

        private const val LAST_PULL_PERSIST_MS = 5L * 60_000L
        private const val PROBE_OK_STREAK = 3

        /** 连续两次失败才切降级：单次超时可能只是「刚被这次 ping 唤醒，还没初始化完」。 */
        private const val PROBE_FAIL_STREAK = 2
        private const val PAGE_SIZE = 100
        private const val MAX_PAGES = 20
        private const val CREDENTIAL_RENEW_MARGIN_MS = 3L * 86_400_000L
        private const val CLAIM_TTL_MS = 7L * 86_400_000L
    }
}
