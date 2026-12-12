# Android 客户端接入服务端同步

> 协议见 `server-protocol.md`；Windows 落地见 `client-sync-integration.md`。本文件只描述 Android 落地，语义必须与 Windows 一致。

## 一、总体结构

```text
UI ──observe──> SyncStateFlow / ProjectionFlow
 │
 └─call─> OpRepository.appendOps ──> SyncNotifier.requestSync()
                                       ├─ 前台：SharedFlow 即时触发 SyncEngine.runOnce()
                                       ├─ 后台：OneTimeWorkRequest(REPLACE) → SyncWorker
                                       └─ 周期：PeriodicWorkRequest(15min) 兜底
```

- 同步只在 `core/sync` 内运行；UI 不直接发 HTTP
- `SyncEngine.runOnce()` 唯一入口，**先 push 后 pull**，`Mutex` 防重入
- 领域 `Op` 与 wire 转换只在 `core/sync/wire`

## 二、wire 映射

| `Op`（camelCase） | wire（snake_case） |
|---|---|
| `opId` | `op_id` |
| `workspaceId` | `workspace_id` |
| `entityType` | `entity_type` |
| `entityId` | `entity_id` |
| `actorId` | `actor_id` |
| `deviceId` | `device_id` |
| `operation` | `operation` |
| `field` | `field` |
| `value` | `value` |
| `hlc.physicalMs` | `hlc.physical_ms` |
| `hlc.counter` | `hlc.counter` |
| `hlc.nodeId` | `hlc.node_id` |
| `source` | `source` |
| `model` | `source_meta.model` |
| — | `source_meta.prompt_hash`（固定 `null`） |

**禁止**：wire 层改写值、补默认值、裁剪字段。未知字段一律拒绝。

## 三、网络层

### Retrofit 接口

```kotlin
interface AuthApi {
    @POST("/v1/auth/register") suspend fun register(@Body body: RegisterRequest): RegisterResponse
    @POST("/v1/auth/login") suspend fun login(@Body body: LoginRequest): LoginResponse
    @POST("/v1/auth/refresh") suspend fun refresh(@Body body: RefreshRequest): RefreshResponse
    @POST("/v1/auth/logout") suspend fun logout(@Body body: LogoutRequest): Unit
}

interface SyncApi {
    @POST("/v1/sync/push") suspend fun push(@Body body: PushRequest): PushResponse
    @GET("/v1/sync/pull") suspend fun pull(@Query("since_seq") sinceSeq: Long, @Query("limit") limit: Int = 200): PullResponse
}
```

- base URL 由设置提供；归一化规则与 Windows 一致：容忍尾部 `/` 与 `/v1`，统一追加 `/v1/...`
- 所有请求带 `Authorization: Bearer <access_token>`，`register/login/refresh/health` 除外
- 超时：连接 10s、读 60s、写 30s

### 错误信封

```kotlin
data class ApiErrorEnvelope(val error: ApiErrorBody)
data class ApiErrorBody(
    val code: String,
    val message: String,
    val retryable: Boolean,
    val details: JsonElement? = null,
    val server_hlc: WireHlc? = null,
)
```

客户端**只按 `code` 分支**，禁止解析 `message` 做业务判断。`server_hlc` 存在时调用 `OpRepository.observeHlc(...)`。

## 四、令牌

- access/refresh token 存 **Keystore 加密后的 DataStore**，禁止进 SQLite、日志、备份
- 请求前 60 秒主动刷新；`401 token_expired` 时刷新一次并重放
- refresh token 每次刷新都会轮换，**必须保存新值**
- 刷新必须**单飞**：`Mutex` 包住刷新逻辑，多并发共享同一次刷新结果
- `invalid_refresh_token` → 清除登录态，状态转 `auth_required`，UI 提示重新登录

**禁止**：token 进明文 SharedPreferences、`Log.d`、Crashlytics 自定义键。

## 五、同步一轮（`runOnce`）

`Mutex` 保证同时只有一轮；顺序：**先 push 后 pull**。

### push

1. 取 `loadPendingOps(100)`，按 `createdAt, rowId` 排序
2. `POST /v1/sync/push`，顶层 `device_id` + `ops`
3. `accepted` / `duplicate` → `markSynced(opIds, serverSeq)`
4. `rejected` → `markRejected(opId, "code: message")`，**不自动重试**；`workspace_access_revoked` / `forbidden` 红条；`hlc_too_far_ahead` 黄条 + `observeHlc`
5. 401 → 刷新 token 后重试一次；刷新失败 → `auth_required`
6. 413 → 批次减半重试；单条仍 413 → rejected
7. 整批 400/403 → 整批 rejected
8. 网络错误 / 5xx → 保留 pending，状态 `retrying`，指数退避

### pull

1. `GET /v1/sync/pull?since_seq=<cursor>&limit=200`，**不带** `workspace_id`（拉全部工作区）
2. 每页在**单个 Room 事务**内落库并推进 `meta.sync_cursor = next_seq`
3. `server_hlc` 调 `observeHlc`（只前进）
4. `has_more=true` 继续，单轮最多 20 页
5. 拉取落库后修正 `active_workspace_id`：不存在则回落到投影中第一个工作区

**禁止**：先 pull 后 push；pull 中途崩溃后 `sync_cursor` 超过已应用页；在 pull 事务内做网络请求。

## 六、触发与调度

| 触发源 | 实现 |
|---|---|
| 本地写入后 | `SyncNotifier.requestSync()`：前台 `SharedFlow.tryEmit`；后台 `OneTimeWorkRequest` + `ExistingWorkPolicy.REPLACE` |
| 前台常驻 | `SharedFlow` 在 `MainActivity` 生命周期内收集，直接 `runOnce()` |
| 周期兜底 | `PeriodicWorkRequest(15min)`，`Constraints: NetworkType.CONNECTED` |
| 下拉刷新 | 直接 `runOnce()` |
| 登录成功 | 立即 `runOnce()` 全量 pull |

退避：网络错误 / 5xx 用 `1s → 2s → 4s → … → 60s`，由 `SyncWorker` 的 `BackoffPolicy.EXPONENTIAL` 或 `SyncEngine` 内部维护。

`SyncWorker` 用 `CoroutineWorker`；不强制 `setForeground`（避免常驻通知），但长时间同步（>10min）需降级分页 pull。

**禁止**：用 `PeriodicWorkRequest` 作为唯一触发；`Worker` 内 `runBlocking` 整个同步。

## 七、状态与事件

```kotlin
sealed class SyncStatus {
    data object SignedOut : SyncStatus()
    data object Syncing : SyncStatus()
    data object Synced : SyncStatus()
    data object Offline : SyncStatus()
    data object Retrying : SyncStatus()
    data object AuthRequired : SyncStatus()
}

data class SyncState(
    val status: SyncStatus,
    val account: AccountSnapshot?,
    val pendingCount: Int,
    val rejectedCount: Int,
    val lastSyncedAt: Long?,
    val lastError: String?,
    val cursor: Long,
)
```

- `SyncStateFlow: StateFlow<SyncState>` 是 UI 唯一读取源
- `bootstrap` 响应携带同一 DTO，首帧即可显示真实状态
- 通知去重：按 `kind:code`
- `projection-updated` 对应 `ProjectionCache.invalidate(workspaceId)`；工作区级变更（`workspace.__deleted`、`membership`）用 `workspaceId = null` 触发全量刷新

## 八、账户生命周期

### 登录 / 注册

1. 调 `/v1/auth/login` 或 `/v1/auth/register`
2. 若本地 `sync_account` 与目标账户不同：
   - Room 备份到 `filesDir/backups/todo-<timestamp>.db`
   - 清空 `op_log` 与 `sync_*` meta
   - 重置 `local_hlc` 物理时间与计数器，保留 `node_id`
3. 同账户再次登录不清库
4. 写 `current_user_id`、`active_workspace_id`、`sync_account`，保存令牌
5. 状态置 `Offline` 后立即 `runOnce()` 全量 pull

### 登出

- 调 `/v1/auth/logout`（失败忽略），清 Keystore 令牌
- 保留本地数据与 `sync_account`，状态 `SignedOut`

## 九、错误映射

| 服务端 code | HTTP | 客户端处理 | UI |
|---|---|---|---|
| `workspace_access_revoked` / `forbidden` | 200/403 | 标记 rejected，不重试 | 红条「权限已变更，此操作未生效」 |
| `hlc_too_far_ahead` | 200 | `observeHlc(server_hlc)` | 黄条「本机时间偏差较大，已按服务器时间校正」 |
| `actor_mismatch` / `unauthorized` / `token_expired` | 200/401 | 刷新或转 `auth_required` | 红条，重新登录 |
| `invalid_refresh_token` | 401 | 清除登录态 | 同上 |
| `payload_too_large` | 413 | 批次减半重试 | 无（内部处理） |
| `rate_limited` | 429 | 按 `Retry-After` 退避 | 无（内部处理） |
| 网络错误 / 5xx | — | 保留 pending，`retrying` | 标题栏「重试中」 |

## 十、常见 bug 对照表

| # | 错误写法 | 正确做法 | 后果 |
|---|---|---|---|
| 1 | 先 pull 后 push | 先 push 后 pull | 本地改动延迟一轮才上传 |
| 2 | pull 每页不落库就推进 cursor | 每页事务内落库 + 推进 cursor | 崩溃后丢 op |
| 3 | 并发刷新 token 不单飞 | `Mutex` 包刷新 | refresh 家族被吊销 |
| 4 | 把 rejected 当可重试 | rejected 是终态 | 无限重试、日志爆炸 |
| 5 | 把 `message` 当判断依据 | 只按 `code` 分支 | 文案改动导致逻辑失效 |
| 6 | 用 `PeriodicWorkRequest` 作为唯一触发 | 写后 OneTimeWork + 前台 SharedFlow | 同步延迟 15min |
| 7 | 在 Worker 里 `runBlocking` 整个同步 | `suspend` 直接调用 | ANR |
| 8 | token 存明文 SharedPreferences | Keystore + DataStore | 安全合规失败 |
| 9 | pull 带 `workspace_id` 却只拉一个 | 不带，拉全部 | 漏拉其他工作区 |
| 10 | `server_hlc` 不推进本地 HLC | `observeHlc` | 下一批 op 被拒 |

## 十一、复杂任务树与重演计划（Android）

- **树字段**：`TaskItem` 已含 `parentTaskId`、`parentId`、`parentStatus`、`branchEnabled`、`effectiveEnabled`、`branchOrder`、`branchViewDefault`、`assigneeId`、`recurrenceRunId`、`progressDone`、`progressTotal`；纯模型 `buildTaskTree` 与服务端逐条对齐，共享向量 `shared/testvectors/tree_{structure,cycle}.json`。
- **写入**：绑定/解绑/移动 = 写 `parent_task_id`；启停 = 写 `branch_enabled`；步骤提升与删除分支走 `core/data/.../repository/TaskCommands.kt` 的新命令（单事务写组 op）。`recurrence_run_id` 不得由普通编辑写入。
- **计划数据不走 op_log**：通过 `core/network` 的 `RecurrenceApi` / `DeviceApi` 访问 `/v1/recurrence/*` 与 `/v1/devices/*`；控制状态另有 `recurrence_control` op 随 pull 下发，界面只读。
- **设备执行**：`AndroidKeystoreDeviceSigner` 用 Keystore Ed25519（API 33+，私钥不可导出）；`DeviceExecution` 在低版本直接判不可用，界面隐藏「本机提交」与「切换到本机」。证明链：登记公钥 → 挑战 → `Signature("Ed25519")` 签 `"{device_id}:{nonce}"` → `proof_token` 缓存。
- **提交**：`RecurrenceManager.submitDeviceRun` 带 `X-Device-Proof`；定时轮次 `trigger_key = "sched:{next_due_ms}"`（服务端会校验与调度水位一致），手动用 `manual:{uuid}`。
- **调度**：前台可见时按分钟检查；后台受系统限制，只做兜底并遵守「不补建历史触发点」。
