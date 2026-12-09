# Android 前端架构、导航与启动

> 技术栈锁定、模块依赖、状态分层、自定义状态导航、启动与首屏。UI 细节见 `android-ui-spec.md`。

## 一、技术栈锁定

| 项 | 选择 | 说明 |
|---|---|---|
| 最低 SDK | **26（Android 8.0）** | `java.time` 可直接用；`NotificationChannel` 必须创建；`setAlarmClock` 可用 |
| targetSdk | 最新稳定版 | 处理 API 31+ 精确闹钟、API 33+ 通知权限、API 34 前台服务类型 |
| 语言 | Kotlin | 协程 + `Flow` |
| UI | Jetpack Compose | BOM 按 Android Studio 版本目录锁定 |
| DI | **Hilt** | ViewModel、Worker、Repository 全部注入 |
| 导航 | **自定义状态导航** | **不使用** Navigation Compose |
| 本地存储 | Room + DataStore | Room 存 op_log/meta/preferences；DataStore 存加密令牌与少量偏好 |
| 网络 | Retrofit + OkHttp | 见 `android-sync-integration.md` |
| 后台 | WorkManager | 常驻 + OneTimeWork + Periodic 兜底 |
| 桌面卡片 | Glance | 三种尺寸 |
| 图标 | Material Symbols | 映射表见 `design-tokens.md` 七 |

**禁止**：引入 Navigation Compose、Koin、Moshi（统一 kotlinx.serialization）、RxJava。

## 二、模块依赖方向

```text
app → feature/* → core/designsystem
feature/* → core/data(Repository 接口) + core/sync(StateFlow) + core/ai + core/reminder
app → core/*（仅 Hilt 装配）
```

**禁止**：
- `feature` 之间横向 import ViewModel / Composable
- `feature` 直接 import `core/data/dao/*`、`core/network/api/*`
- Composable 内直接 `collectAsState` 一个 Room `Flow<Entity>`；必须经 ViewModel 暴露 `UiState`

## 三、状态分层

### 投影与同步状态

- `ProjectionHolder` 由 Hilt 注入，暴露 `projection: StateFlow<WorkspaceProjection>` 与 `syncState: StateFlow<SyncState>`
- 投影与同步状态**只读**；任何业务写操作通过 `OpRepository.appendOps`
- 禁止 UI 直接改 `StateFlow`

### 每个屏幕一个 `UiState`

- ViewModel 持有 `MutableStateFlow<UiState>`
- 由投影 + 本地偏好派生
- **禁止**在 Composable 内做过滤/分组逻辑；全部在 ViewModel 内用纯函数完成（可单测）

### 自定义状态导航

```kotlin
sealed interface Screen {
    data object Tasks : Screen
    data object Calendar : Screen
    data object Stats : Screen
    data object Settings : Screen
    data class TaskDetail(val taskId: String?) : Screen   // null = 新建模式
    data class History(val taskId: String?) : Screen
}
```

- 全局 `MutableStateFlow<Screen>` 在 `AppViewModel` 中
- 底部 4 Tab 切换即 `Screen` 切换；Tab 仅在 `Tasks` / `Calendar` / `Stats` 显示
- `Settings` / `TaskDetail` / `History` 隐藏 Tab，顶部返回
- 返回键：`BackHandler` 判断 `Screen` 深度，`Tasks` 时交给系统
- **切换工作区 / 删除工作区 / 登出**：`Screen` 强制重置为 `Tasks`，同时重置 `activeListId`、`activeTagId`、`search`
- **禁止**：用 `NavHost` / `NavController`；禁止把 `Screen` 存进 `SavedStateHandle` 之外的持久层

## 四、启动与首屏

- 使用 `androidx.core.splashscreen`
- `MainActivity` 在 `setContent` 前完成：
  1. 创建 `NotificationChannel`（提醒、同步）
  2. `bootstrap()`：读投影 + 同步状态，上限 3 秒
  3. 失败进入可重试错误页（`UiError.Bootstrap`），不渲染演示数据
- 首屏骨架：任务列表 3 条、进度卡 1 块，颜色 `border-2` 到 `border` 脉冲，1.2 秒
- **禁止**：先渲染种子数据再被真实投影覆盖；全屏 spinner

## 五、Hilt 模块（必须）

- `AppModule`：提供 `Room`、`OpRepository`、`SyncEngine`、`SyncNotifier`、`ProjectionHolder`、`SecureTokenStore`
- `NetworkModule`：提供 Retrofit、OkHttp、`TokenAuthenticator`、`AuthApi`、`SyncApi`
- `AiModule`：提供 `AiClient`、`AiKeyStore`
- `ReminderModule`：提供 `AlarmScheduler`
- Worker 用 `@HiltWorker` + `HiltWorkerFactory`；`Application` 实现 `Configuration.Provider`

## 六、`SyncNotifier` 契约（关键）

```kotlin
interface SyncNotifier {
    /** 前台共享流；MainActivity 生命周期内收集，直接触发 runOnce */
    val foregroundRequests: SharedFlow<Unit>
    /** 请求同步：前台发流；后台排 OneTimeWork(REPLACE) */
    fun requestSync()
}
```

- 前台收集必须用 `repeatOnLifecycle(STARTED)`，避免后台无谓触发
- 同一时刻只允许一轮 `runOnce`（`SyncEngine` 内 `Mutex`）

## 七、常见 bug 对照表

| # | 错误写法 | 正确做法 | 后果 |
|---|---|---|---|
| 1 | 用 Navigation Compose 做页面栈 | 自定义 `Screen` 状态导航 | 导航栈与投影状态不同步 |
| 2 | Composable 直接 collect Room `Flow` | 经 ViewModel 派生 `UiState` | UI 无法单测、依赖方向错误 |
| 3 | 切换工作区只换数据不重置 `search`/`activeTagId`/`Screen` | 统一 `resetWorkspaceScopedState()` | UI 显示旧筛选 |
| 4 | 先渲染种子数据再覆盖 | 启动占位到 `bootstrap` 完成 | 首屏闪变 |
| 5 | `BackHandler` 在所有屏幕都拦截 | 仅详情/历史/设置拦截，`Tasks` 交系统 | 无法退出 App |
| 6 | 同步状态直接在 Composable 里 `LaunchedEffect` 调用 `runOnce` | 由 `SyncNotifier` / 下拉刷新触发 | 重复触发、生命周期泄漏 |
| 7 | Worker 不用 `@HiltWorker` | `@HiltWorker` + `HiltWorkerFactory` | 依赖注入失败 |
| 8 | `SyncNotifier` 前台流不 `repeatOnLifecycle` | `repeatOnLifecycle(STARTED)` | 后台无谓同步 |
