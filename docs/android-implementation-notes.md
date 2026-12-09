# Android 实现说明与验收记录

> 对照 `docs/安卓端设计文档.md`（内嵌 4 份子规格）与 `docs/android-ui-demo.html`。本文件记录**已完成**、**偏差**与**未完成**，避免后续重复讨论。

## 一、已完成（P1）

### 领域层 `core/domain`（纯 JVM，Konsist 等价门禁）
- `Hlc`（`next` / `observe`，observe 与 Windows `storage.rs::observe_hlc` 同构）、`HlcClock`。
- `Op` 全序 `(physicalMs, counter, nodeId, opId)`；`MergeState` 字段 LWW + `__tag`/`__subtask` OR-Set（add-wins）+ 子任务字段 LWW。
- `Projection`：工作区/成员/清单/标签/任务，`tagIds` 不按标签删除过滤；`Timeline`（`__undo_of` 判 undone）。
- `RestorePlanner`：快照恢复意图（只恢复目标中存在的实体）。
- `TaskScoping`：今天=已开始、全部、清单、标签、搜索；分组只看开始时间，另加已完成。

### 数据层 `core/data`
- Room v1：`op_log`（18 列 + `op_id` 唯一索引 + 3 条复合索引）、`meta`、`preferences`、`local_prefs`、`task_local`、`local_hlc`（schema 入仓 `core/data/schemas`）。
- `OpRepository.appendOps` 单事务；重复 `op_id` 幂等；`load_ops` 过滤 rejected；pull 落库与 cursor 同事务。
- `TaskCommands`：任务/字段/标签/子任务/清单/工作区（新工作区含 4 个清单、2 个附加标签）/撤销。
- `SettingsStore`：单条 JSON，新增字段有默认值。

### 同步层 `core/sync` + `core/network`
- Retrofit `v1/auth|sync` 接口；自定义 kotlinx.serialization 转换器（无 Moshi）。
- `BaseUrl.normalize` + `BaseUrlInterceptor` 运行时改写服务器地址（接口路径写 `v1/...`，不会 `/v1/v1`）。
- `SessionManager`：60 秒预刷新、Mutex 单飞、refresh token 轮换即存；`TokenAuthenticator` 401 重放一次。
- 令牌：Keystore AES/GCM 加密后写 DataStore，不进 SQLite/日志/备份。
- `SyncEngine.runOnce()`：Mutex；先 push（批 100，413 减半）后 pull（页 200，单轮 ≤20 页，不带 workspace_id）；`server_hlc` → `observeHlc`；错误按 `code` 分支。
- `SyncNotifier`：前台 SharedFlow、后台 OneTimeWork(REPLACE)、周期 15 分钟；`@HiltWorker` + `HiltWorkerFactory`。

### UI
- 设计令牌与四档主题（浅色/深色/纯黑 OLED/跟随系统），减少动效开关。
- S5：工作区切换、问候语、进度卡、快速添加两条路径（`+` 打开新建详情；回车按 `开始=创建时刻 / 截止=+7 天 / 优先级中 / 当前清单` 创建）、今天/全部、搜索、空态、骨架屏、同步提示条。
- 工作区 BottomSheet：切换 / 新建（1–24）/ 重命名 / 删除（最后一个禁用并提示）/ 角色徽章 / 成员数。
- S6：编辑/新建双模式、优先级/开始/截止/提醒/清单/标签、子任务增删勾选、备注、历史入口、底部操作栏。
- 清单页「标签」提供可见附加标签的筛选和未完成计数，并联动日历、统计和进度卡。筛选中快速添加或打开新建详情时默认附加当前标签；全局搜索不受标签限制。当前标签被隐藏、删除或切换工作区后回到「今天」。
- 「管理标签」列出当前工作区的全部附加标签：owner 可新建、删除；owner/editor 可改名、改色和控制筛选入口显隐；viewer 只读。隐藏不影响任务选标，删除只写标签墓碑。普通标签与清单派生的分类分开管理。
- 标签手动验收：新建一个标签并选中，分别用回车和「＋」新建任务；将其中一条推迟开始，确认它仍在标签的「即将到来」且计入待办数；切到日历和统计确认范围跟随。再隐藏标签，确认清单退回「今天」、编辑任务仍可选该标签；删除后确认任务与分类仍在，标签不再显示。
- S7：任务时间线（操作者/AI 徽章、diff 旧值删除线、op_id/model/source、撤销按钮）。
- 日历（按 dueAt 排布 + 逾期 banner + 只显示当前范围）、统计（环/数字卡/优先级与清单分布/7 日趋势，同一范围视图）。
- 设置：通用（账户/工作区/语言/启动）、外观（四档主题/减少动效）、同步（状态/cursor/待推送/立即同步/间隔）；登录/注册对话框。

## 二、与设计文档的偏差（有意为之，已评估）

| 项 | 文档 | 实现 | 原因 |
|---|---|---|---|
| 周期 Worker 网络约束 | `NetworkType.CONNECTED` | 不设约束 | 模拟器/内网常缺 `NET_CAPABILITY_VALIDATED`，Worker 会永不执行；离线由 SyncEngine 判 `offline/retrying` |
| 投影时间字段 | 与服务端 9.3 完全一致（字符串） | 额外提供 `startAtMs/dueAtMs/remindAtMs/createdAtMs/completedAtMs` | 领域层禁止 `java.time`，毫秒由数据层补齐，格式化在 UI 层 |
| 架构门禁 | Konsist | 等价的源码扫描 JUnit（`ArchitectureTest`） | 避免新依赖与 Kotlin 版本对齐风险，断言内容一致（C1/C2） |
| 日历/统计模块 | 文档模块树未列举 | 独立 `feature:calendar` / `feature:stats` | 单屏单模块，避免 `feature` 互相引用 |
| 搜索入口 | demo 无搜索栏，但要求 `search` 状态 | 顶栏加搜索图标 + 内联搜索行 | 满足空态文案与搜索能力 |
| 深色主题 | design-tokens 标「MVP 预留」 | 实现深色 + 纯黑 OLED 档 | 用户要求 OLED 省电配色 |

## 三、未完成（P2）

- AI 助手（`core/ai` + `feature/ai`）：API 直连、草案预览、≥10 条确认摘要、密钥管理。
- 提醒/通知：`AlarmScheduler`（精确闹钟降级）、`BootReceiver` 重建、pull 后补发、免打扰跨天。
- Glance 桌面卡片三尺寸。
- 设置「数据」：导出 zip、导入摘要 + `importOps`、清缓存。
- 成员管理页：目前只保留入口 Toast（文档本身无页面规格）。
- 代码风格门禁：`ktlint` 插件尚未接入（当前以编译 + 单测为准）；接入时补 `.editorconfig` 与 CI。

## 三（补充）、P2 实际完成情况（2026-11-11 追加）

- **AI 助手**：`core/ai`（OpenAI 兼容客户端、意图 schema、清单/标签解析与字段告警、`source=ai` 写入）+ `feature/ai`（API 直连 / 网页桥接占位、图片最多 5 张、草案预览、批量确认、写入）。设置「AI」分页可配置端点/模型/阈值/密钥（Keystore 加密）。
- **提醒/通知**：`core/reminder`（精确闹钟可用性检查 + `setWindow` 降级、唯一 data URI 的 PendingIntent、开机重建、免打扰跨天静默仍记 `last_fired_at`）；启动、同步成功、设置变更都会重建提醒；API 33+ 启动时申请通知权限。
- **桌面卡片**：`feature/widget` 已实现三种尺寸自适应（2×2 / 4×2 / 4×4 同一 Provider）、今天未完成进度、勾选走 op、点任务深链详情、点添加打开 App、数据变更后自动刷新。
  - **偏差**：Glance 1.2/1.3-alpha 与当前 Compose 运行时在编译期不兼容（`CompositionLocal.getCurrent` 内联方法缺失），改用 **RemoteViews** 实现，功能等价。
- **备份/导入**：`core/data/backup/BackupService` 导出 `manifest.json + workspace/ops.jsonl + projection.json`，导入走 SAF 摘要对话框 → `importOps`（重复 op_id 跳过、不覆盖本地、不删除数据）；设置「数据」分页已接入，含数据库大小与清缓存。
- **图标**：`android/tools/generate-icon.ps1` 生成各密度 PNG；自适应图标为渐变底 + 白色对勾 + 提醒点（`drawable/ic_launcher_foreground.xml`）。

## 四、2026-11-12 交互与设置迭代

### 字号与任务行
- `Tokens.Type` 除清单页标题外整体 +1sp；新增 `taskTitleList`（16/24）只用于清单页；`TaskRow` 增加 `titleStyle` 参数，日历/统计/详情仍 14sp。标题保持 `maxLines = 2`。
- `TaskRow` 内容改为垂直居中（原顶对齐），上下内边距 4→10dp、卡高 `heightIn(min = 58.dp)`、复选框 22dp。

### 左右滑快捷操作
- `core/designsystem/SwipeTaskRow`（`SwipeToDismissBox`，阈值 0.32，两向均回弹）：右滑=切换完成状态，左滑=呼出快捷操作面板。
- `feature/tasks/TaskQuickActionSheet`：删除任务 / 优先级 低中高 / 标签多选。
- 删除写 `__deleted=true` 墓碑，Toast 提供「撤销」（**仅 3 秒可点**，写回 `__deleted=false`）。

### 日历月视图
- `feature/calendar/MonthGrid`：6×7 周一起始的月网格（纯函数，时间与时区由调用方注入；放 UI 层是因为 `core/domain` 架构门禁禁止 `java.time`）。附 `MonthGridTest` 3 项。
- 手势：使用 `nestedScroll` 累积列表溢出滚动，在顶部继续下拉 >72dp 展开、展开状态下上推 >72dp 收起；点月份标题同样可切换。展开时左右箭头改为按月翻页，点日格选中并收回周视图。
- 左右滑切换日期：整页 `detectHorizontalDragGestures`，累计横向位移超过 72dp 即翻一天（左滑 = 后一天，右滑 = 前一天），对应 `CalendarViewModel.shiftDay`。与顶部箭头刻意不同粒度——箭头在周视图里按周跳（7 天），滑动是逐天浏览。只在横向拖动时累积位移，垂直滚动与点按不受影响。

### 后台保活（三层 + 提醒缺陷修复）
- L1 `KeepAliveManager.scheduleHeartbeat()`：15 分钟链式 `setAndAllowWhileIdle`，`HeartbeatReceiver` 醒来重建提醒、记账并续订；关闭开关后自我停止。
- L1b `KeepAliveWorker`：15 分钟 Periodic（无网络约束），进程被杀/重启后由系统恢复调度。
- L2 `KeepAliveService`：`service` 模式启用，`START_STICKY`，`onTaskRemoved` 后 **2 秒**用精确闹钟经 `KeepAliveRestartReceiver` 重拉（吞掉 Android 12+ 后台启动限制异常）。
- 常驻通知走独立渠道 `keepalive`（IMPORTANCE_MIN + 静音 + ongoing），设置页提供跳转渠道设置，可单独关闭该渠道隐藏通知、服务继续运行。
- L3 引导：电池优化白名单（申请 → 列表 → 应用详情三级回退）与厂商自启页（小米/华为/荣耀/OPPO/vivo/三星/魅族/一加，探测失败回退应用详情）。
- 自愈：`BootReceiver` 增加 `MY_PACKAGE_REPLACED` / `TIME_SET` / `TIMEZONE_CHANGED`。
- 可观测：`local_prefs` 记录 `keepalive_last_beat` / `keepalive_beat_count`，设置页显示上次心跳与累计次数。
- 设置项 `keepAliveMode`：`off` / `heartbeat`（默认）/ `service`。
- **修 `rescheduleAll` 漏提醒**：原实现对 `remindAt <= now` 直接跳过，进程死亡、Doze 延迟、改系统时间、开机重建时已过点的提醒会永久丢失。现抽出 `ReminderNotifier` 统一发通知；逾期 ≤60 分钟补发「补发提醒 · 已逾期 X」，超窗只静默记账；免打扰/通知关闭时同样静默记账；幂等靠 `last_fired_at`。
- **修 `cancelAll`**：原用 `pendingIntent(taskId, 0L)` 与已排的 `todo://reminder/$taskId/$remindAt` 不相等，实际取消不掉；改为按任务真实 `remindAtMs` 取消。
- 边界：系统设置里「强行停止」应用后广播/闹钟/Job 全被冻结，只能下次手动打开恢复（设置页以普通说明文字提示，无红色警示）。

### 设置页结构
- 取消「同步」Tab，5 个分页：通用 / 外观 / AI / 提醒 / 数据；`HorizontalPager` 支持左右滑动，点击标签与滑动双向同步。
- 原同步分页的状态行、立即同步、同步间隔并入通用页；**删除同步页的「登录 / 注册」行**，只保留通用页「我的账号」唯一登录入口。
- 提醒页新增「后台存活」分组：保活方式、电池白名单、自启动权限、常驻通知设置、心跳记录。

### 成员管理
- `core/network`：`MemberApi`（`GET v1/workspace/members`、`POST invite`、`PATCH role`、`POST remove`）+ wire DTO；`MemberApiTest` 覆盖路径/蛇形字段/204/403。
- `core/sync/MembersManager`：写成功后立刻 `engine.runOnce()`，把服务端生成的 membership/user op 拉回本地投影再刷新。
- 新模块 `feature:members`：成员列表（首字母头像 + 账号 + 角色徽章）、邀请对话框、角色修改与移除（仅 owner，自己不可移除）、未登录空态。
- 导航：`Screen.Members(workspaceId)`；入口为设置 → 通用 →「工作区与成员」，以及工作区抽屉的「管理成员」（原 Toast 占位已移除）。

### 仍未完成
- ktlint/format 门禁未接入 CI。
- `SwipeToDismissBox` 的 `confirmValueChange` 在新版 Compose 被标记弃用（仅警告，行为正确）。

### 真机/模拟器冒烟中发现并修复的两个问题（2026-11-12）
1. **APK 能编过但一启动就崩**：`Cannot create an instance of class com.todo.android.feature.tasks.TasksViewModel`
   （`Caused by: NoSuchMethodException: TasksViewModel.<init> []`）。
   根因是 `:feature:tasks:clean` 之后 KSP 任务仍被判为 UP-TO-DATE，`build/generated/ksp` 为空，
   Hilt 生成的 `TasksViewModel_HiltModules` / `_Factory` 丢失，运行时退化成反射无参构造。
   修复：`.\gradlew.bat :feature:tasks:kspDebugKotlin --rerun-tasks --no-build-cache` 后重新打包；
   交付前自检 `Test-Path feature\tasks\build\generated\ksp\debug\java` 应为 True。
2. **日历下拉展不开月视图**：原先用 `onPostScroll` 判溢出，且当日没有任务时列表被 `EmptyState` 替换，
   整个子树没有可滚动节点，嵌套滚动事件根本不会派发。改为：空态也放进 `LazyColumn` 里（列表始终存在），
   并在 `onPreScroll` 里按 `listState.canScrollBackward` 判断到顶后累计位移、直接消费掉（避免被 overscroll 拉伸吞掉）。
   展开态标题不再重复显示年份。

### 厂商 ROM（小米实测闪退）加固
- `TodoApplication.onCreate` 只保留"建通知渠道"这一件事（且 `runCatching` 包裹）；
  同步排程与后台保活改到首帧之后由 `AppViewModel.bootstrap()` 触发，避免启动期就触碰 WorkManager / AlarmManager。
- `BootReceiver` / `ReminderScheduler` 补发提醒 / `KeepAliveManager` 的 WorkManager 与通知操作全部 `runCatching`，
  厂商限制只降级功能，不带崩进程。
- 新增 `CrashLogger`：`attachBaseContext` 里安装 `Thread.setDefaultUncaughtExceptionHandler`，
  堆栈写入 `files/last_crash.txt`；下次启动时 `TodoApp` 弹出「上次运行遇到问题」对话框，
  可滚动查看并「复制」，便于在无法连接 adb 的手机上反馈闪退原因。

## 五、验证记录

- `android> .\gradlew.bat :app:assembleDebug` → **BUILD SUCCESSFUL**，产物 `app/build/outputs/apk/debug/app-debug.apk`。

## 六、2026-11-15 追加：任务时间自由到分钟

### 问题
详情页的开始/截止/提醒原先共用 `DateOptionDialog`，只有「今天 18:00 / 明天 09:00 / 3 天后 / 7 天后 / 清除」5 个固定项，
无法设置「明天 14:35」这类真实场景需要的时间；且非近三天日期在字段行只显示「M月d日」，看不到分钟。

### 改动
- 新增 `core/designsystem/DateTimePicker.kt` → `DateTimePickerDialog`：
  - 快捷日期 chip（今天 / 明天 / 3 天后 / 下周）只改日期，时间保持当前值；
  - 「日期」行打开 Material3 `DatePickerDialog`（任意日期），「时间」行打开 `TimePicker`（24 小时，可切键盘输入，任意分钟）；
  - 确认时用 `TimeText.isoAt(date, hour, minute)` 合成带时区偏移的 ISO（秒/纳秒归零），「清除」回传 `null`。
- `TimeText` 新增 `localDateTime(raw)`、`isoAt(date, hour, minute)`、`clock(hour, minute)`、`fullLabel(raw)`；
  删除只服务旧选项的 `isoTodayAt` / `isoTomorrowAt`。
- 详情页 `FieldCard` 三个时间行改用 `fullLabel`，远期日期也显示 `HH:mm`；`DateOptionDialog` 已移除。
- 新增 `core/designsystem/src/test/.../TimeTextTest.kt`（任意日期分钟往返、秒/纳秒归零、空值容错、补齐两位、远期日期带分钟）。
- `core/designsystem/build.gradle.kts` 增加 `testImplementation(libs.junit)`。

### 验证
- `:core:designsystem:testDebugUnitTest` → BUILD SUCCESSFUL（6 项）。
- `:feature:detail:compileDebugKotlin`、`:app:assembleDebug` → BUILD SUCCESSFUL。
- `feature/detail/build/generated/ksp/debug/java` 存在（Hilt 产物齐全，避免运行时实例化失败）。

## 七、2026-11-17 Phase E 第一批（统计 / 日历 / 提醒）

### 统计时间范围
- `StatsRange`：今天 / 本周 / 本月 / 近 30 天 / 全部，**按 `due_at` 归属**，与 Windows `statsRange` 一致；没有截止时间的任务只在「全部」出现。
- 本周以**周一**为起点；本月取 1 号到月末；近 30 天为「今天往前 29 天 ~ 今天」。
- 原先的「今天 / 全部」二元 scope 移除；最近 7 天趋势与日均仍固定按近 7 天完成数计算。
- 代码：`feature/stats/StatsViewModel.kt`（`StatsRange` / `tasksInRange`）、`StatsScreen.kt`（横向滚动 pill）。

### 日历改期
- 移动端没有桌面拖拽，改为**长按任务卡 → 日期选择器 → 改期**（`TaskRow` 新增可选 `onLongClick`）。
- 只写 `due_at`：保留原 HH:mm，无截止时间落 09:00，不联动 `remind_at`，与 Windows `rescheduleTask` 语义一致。
- 代码：`feature/calendar/CalendarViewModel.kt`（`reschedule`）、`CalendarScreen.kt`（`RescheduleDialog`）。

### 提前提醒
- `AppSettings.reminderLead`（分钟，默认 0），设置页「提醒 → 提前提醒」可选 准点 / 5 分 / 15 分 / 30 分。
- `ReminderScheduler.rescheduleAll`：`fireAt = remind_at - lead`，**幂等键仍是 `remind_at`**，因此 `PendingIntent` data URI 与 `cancelAll` 不受影响。
- 补发窗口（60 分钟）按 `fireAt` 计算逾期。

### 稍后提醒
- 通知新增两个 action：「稍后 10 分钟」「稍后 1 小时」→ `ReminderSnoozeReceiver` → `ReminderScheduler.snooze`。
- 只写本地 `task_local.snooze_until = now + minutes` 并清空 `last_fired_at`，**不写 op、不改 `remind_at`**；重排时 `snooze_until` 优先于其它判断，响铃后一并清空。
- Manifest 注册 `ReminderSnoozeReceiver`（`exported=false`）。

### 验证
- `:core:reminder:compileDebugKotlin`、`:feature:stats:compileDebugKotlin`、`:feature:calendar:compileDebugKotlin`、`:feature:settings:compileDebugKotlin`、`:app:assembleDebug` → BUILD SUCCESSFUL。
- 真机（小米 23127PN0CC）：统计「本周 4 项 → 全部 5 项」切换正确；日历长按 11月21日任务改期到 11月24日，列表 2 项 → 1 项，详情显示 `11月24日 11:23`（**时间保留**）；设置页「提前提醒」切换后描述即时更新。
- 未实测：真实到点后的通知按钮（需等闹钟触发），仅代码审查 + 编译验证。

### 未做（下一批）
- AI 意图契约对齐：Android 仍是「一次性生成草案（create only）」，缺 `update_fields / add_subtasks / set_subtask_done / add_tags / remove_tags / set_status / delete_task` 与批量撤销、图片输入。

## 八、2026-11-17 Phase E 第二批（AI 意图契约）

### 契约与解析（`core/ai`）
- 新增 `AiIntent.kt`：
  - `AiOperation` 密封类型：`create_task` / `update_fields` / `add_subtasks` / `set_subtask_done` / `add_tags` / `remove_tags` / `set_status` / `delete_task`，与 Windows `ai-core/src/intent.rs` 的 op 名和字段一致。
  - `AiIntentParser.buildPrompt(projection, now)`：输出工作区快照 JSON（`now` / `lists` / `tags` / 最多 120 条未完成任务及其子任务 id）+ 规则文本；模型只能引用快照里出现过的 `task_id` / `subtask_id`。
  - `AiIntentParser.parse`：容错解析。未知 `op`、非法 `task_id`、越界字段、非法时间/优先级/状态都只产生 warning 并跳过；兼容旧 `{"tasks":[...]}` 格式（全部按新建处理）；单批上限 50 条。
  - 危险操作标记：`delete_task` 与 `set_status(done)` 的 `dangerous = true`。
- `AiClient.generateIntent(...)`：与 `generate` 同一条 HTTP 链路，但 system prompt 换成快照 + 规则，返回原始 JSON 文本（`AiRawResult`）。
- `AiIntentApplier.apply(...)`：把操作转成普通 op（全部 `source=ai`），返回 `opIds` / `taskIds` / 成功条数 / 失败告警；单条失败不影响后续。

### 数据层
- `TaskCommands` 的写方法统一返回 `List<String>`（本次写入的 opId），新增 `createTaskWithOps(...)` 返回 `(taskId, opIds)`；原有调用点按语句使用，行为不变。
- 目的：AI 写入后可定位这批 op（后续可接批量撤销；当前撤销走任务历史页逐条撤销）。

### UI（`feature/ai`）
- 预览从「任务草案卡片」改为「操作列表」：每条显示中文摘要，危险操作加「危险」徽章与红色描边。
- 底部按钮 `执行 N 条操作`；包含危险操作时**无条件**弹二次确认（其余仍按 `aiConfirmThreshold`）。
- 执行完成 toast：`已执行 X 条操作，Y 条被跳过；可在任务历史里逐条撤销`。

### 验证
- 新增 `core/ai/src/test/.../AiIntentParserTest.kt`（8 项）：创建解析清单/标签名、旧格式兼容、越界字段过滤、未知 task_id、危险标记、子任务校验、非法状态、坏 JSON 不崩。
- `:core:ai:testDebugUnitTest` → tests=8 failures=0；`:app:assembleDebug`、全模块 `test` → BUILD SUCCESSFUL。
- 真机：AI 页正常打开，`mark KEEP1 …` 触发真实请求，返回服务端错误「接口不存在」并正确展示在 UI（说明请求/错误解析链路可用；该 404 与设置里的 AI 端点/密钥有关，与本次改造无关）。

### 与 Windows 的差异
- Android 暂未把 `opIds` 做成「一次性批量撤销」按钮，撤销仍走任务历史（每条 op 可单独撤销）。
- 图片输入已对齐压缩规则：`feature/ai/ImageCompressor.kt` 先按 2 的幂降采样解码，再等比缩放到最长边 ≤1568，JPEG 质量从 85 递减直到 ≤5MB，最多 5 张（纯计算部分有单测）。未处理 EXIF 旋转。

### 修复：AI 请求被业务拦截器改写（2026-11-17）
- 现象：AI 生成总是返回「接口不存在」。
- 根因：`AiClient` 注入的是 Hilt 共享的 `OkHttpClient`，它挂着 `BaseUrlInterceptor`——会把**任何**请求的 scheme/host/port 改写成设置里的待办服务器地址，AI 请求因此被发到 `todo.ieew.cc:8001`；同时 `AuthInterceptor` 还会把业务 token 带上。
- 修法：`AiClient` 自己建独立 `OkHttpClient`（不经过 `BaseUrlInterceptor` / `AuthInterceptor` / `TokenAuthenticator`），超时 15s/90s/30s。
- 默认模型改为 `deepseek-flash`（`AppSettings.aiModel` 与设置页占位符）。
- 空结果诊断：解析出 0 条操作时，warning 里附带 `message` 与原始返回前 160 字，便于区分「模型没理解」和「解析层丢掉了」。
- 真机闭环验证：`mark AITEST done` → 预览「把「AITEST」标记为已完成 + 危险徽章」→ 二次确认 → 执行 → 列表变为「AITEST / 已完成 · 22:23」。

### 交互：警告弹窗改为行内红色提示（2026-11-17）
- 新增 `core/designsystem/InlineWarning.kt`：红底描边的一条提示，放在触发按钮**上方**；配合按钮文案切换实现两步确认，与 Windows 详情抽屉的 `delete-hint` 行为一致。
- 已替换的弹窗（不再打断操作）：
  - 任务详情底部「删除」→ 「确认删除」（上方提示「再次点击…可在历史里撤销」）
  - 工作区面板「删除工作区」→ 该工作区行下方提示 + 「确认删除」
  - AI 危险操作（删除 / 标记完成）→ 底部提示「再次点击「确认执行」生效」，按钮文案同步切换
- 保留的弹窗：纯输入类（新建/重命名工作区、服务器地址、登录注册、API 密钥、邀请成员、添加子任务）、选择类（优先级、清单、标签、日期时间）、导入备份预览、崩溃报告。
- 真机验证：详情页点删除出现红条与「确认删除」；AI 执行「删除 AIDEL」时无弹窗，出现红条与「确认执行」，二次点击后任务被移除。



- `android> .\gradlew.bat test` → **BUILD SUCCESSFUL**（领域层含架构门禁、Room Robolectric、网络层含新增 `MemberApiTest` 4 项、日历 `MonthGridTest` 3 项）。
- 测试向量：`shared/testvectors` 下 5 个 JSON 由 Gradle `Copy` 同步并做 SHA-256 一致性校验（禁止手抄）。
- 按用户要求，保活与手势均在真机手动验证，本轮**不启用模拟器**、不做截图对比。

### 模拟器闪退冒烟（2026-11-12，用户授权后执行）
设备：`Medium_Phone_API_37.0`（1080×2400）。手法：`adb install -r` + `am start` + 每步后 `adb logcat -b crash -d`，
并用 `uiautomator dump` 取节点坐标点击（脚本 `android/tools/smoke-ui.ps1`）。

| 场景 | 结果 |
|---|---|
| 冷启动首屏（清单） | 正常，无崩溃 |
| 底部四 Tab：日历 / 统计 / 我的 | 正常，无崩溃 |
| 输入标题回车快速创建 | 任务落库，进度 0/1，无崩溃 |
| 右滑任务行 | 切换完成，进度 1/1，无崩溃 |
| 左滑任务行 | 弹出面板（优先级 / 标签 / 删除），无崩溃 |
| 面板改优先级 | 写 op 成功，无崩溃 |
| 删除 + 撤销 | Toast 显示「撤销」并成功恢复任务，无崩溃 |
| 日历下拉展开月视图 / 上推收起 / 点月份标题 | 修复后均正常，无崩溃 |
| 设置 5 个分页左右滑动 | 正常翻页并同步高亮 |
| 工作区与成员 | 未登录空态正常，无崩溃 |
| 电池优化白名单 / 自启动入口 | 分别跳到系统申请页与应用详情，无崩溃 |
| 保活切「常驻」 | `KeepAliveService` 前台运行，通知渠道 `keepalive`（IMPORTANCE_MIN、静音、ONGOING） |
| 心跳调度 | `dumpsys alarm` 可见 `HeartbeatReceiver` 的 RTC_WAKEUP（约 15 分钟后） |
| 任务详情页 | 正常渲染 |

未逐项点击验证：历史时间线（坐标定位不稳）、外观页四档主题切换（分段控件坐标未命中）。
`logcat -b crash` 全程为空，`AndroidRuntime:E` 无 `todo` 记录。

## 九、2026-11-17 Phase E 第三批（AI 任务召回）

### 为什么需要
之前每次请求都把「最多 120 条未完成 + 20 条已完成」全量塞进提示词，任务越多 token 越贵，
而且 `take(120)` 相当于随机截断——用户提到某条任务时模型可能根本没看到（会回答「快照里没有」）。

### 设计
- 新增 `core/ai/TaskRetriever.kt`：
  - **相关性筛选**：中文按 bigram、英文/数字按词切分（零依赖），命中标题 3 分 / 子任务 1.5 / 标签与清单名 1.2 / 备注 1.0，只有 `score > 0` 的任务才进入召回集合。
  - **时间排序**：相关任务按「截止时间升序 → 创建时间降序」排序，取前 N 条（N = 设置里的召回条数，默认 20，范围 5–200）。
  - **兜底**：无任何关键词命中（如「帮我规划今天」）时，改召回「逾期 / 今天到期 / 本周到期 / 高优先级」+ 最近 10 条已完成。
  - **规模摘要**：无论是否截断，都附带 `open_total / overdue / due_today / due_this_week / done_total`，让模型知道总量而不必逐条读。
- 新增 `core/ai/AiPromptBuilder.kt`：
  - **规则前置、快照后置**：稳定规则放最前，可命中 DeepSeek/OpenAI 的前缀缓存；动态快照在后。
  - 返回 `AiPromptResult(prompt, recalledCount, totalCount, usedFallback)` 便于后续观测。
- 设置：`AppSettings.aiRecallLimit`（默认 20），设置 → AI → 「任务召回 / 召回条数」可选 20 / 50 / 100 / 200。

### 效果
| 场景 | 改前 | 改后 |
| --- | --- | --- |
| 140 条任务的工作区 | 每次约 8k–15k tokens | 默认 20 条 + 摘要，约 1.5k–2.5k tokens |
| 「把 X 改到周五」 | 可能被截断漏掉 | 标题命中必进召回 |
| 「把 Y 改回未完成」 | 已完成任务看不见 | 命中即召回（不再限制只看最近完成） |

### 验证
- 新增 `TaskRetrieverTest`（7 项）：相关召回 + 按截止排序、无关任务排除、limit 生效、limit 夹取、无命中兜底、bigram 切分、摘要计数。
- `core:ai` 单测 16 项全绿；`:app:assembleDebug` 通过；已 `adb install -r` 到真机，设置页「召回条数」显示 20 并可选 20/50/100/200。

## App 后台写入后界面不刷新（2026-11-27 修复）

### 现象

App 在后台时插件写入任务，切回前台**看不到**，下拉刷新（跑一轮 sync）后才出现；
前台写入则立即出现。

### 根因（不是数据问题）

数据层完全正常：op 全在库、全部 synced、投影算得出来、provider 也注册着。
问题在 Compose 的状态收集方式：

```kotlin
val state by viewModel.state.collectAsStateWithLifecycle()   // TasksScreen.kt:86
```

`collectAsStateWithLifecycle()` 在 `STOPPED` 时**取消收集**。于是后台期间：

1. `TasksViewModel.state`（`SharingStarted.Eagerly`）已经跟到最新值；
2. 但 Compose 的 `mutableState` 停在取消收集前那一帧；
3. 恢复时重新订阅，读到的「当前值」与缓存画面恰好一致 → **没有值变化 → 不重组**。

关键判断：根因不是「缺少事件」，而是**后台期间 UI 状态与 StateFlow 脱钩了**。
所以解法不该是加定时器反复核对，而是让它们不脱钩。

### 改法

| 改动 | 作用 |
| --- | --- |
| `TasksScreen.kt` 改 `collectAsState()` | 后台也保持收集，状态永不脱钩；代价只是一次引用赋值（数据本来就在后台变化） |
| `WorkspaceProjection` 加 `revision`（= 参与投影的 op 的最大 `row_id`） | 让「界面渲染的是哪一版」可比较、可计量 |
| `OpRepository` 加 `dataChanges: SharedFlow<Long>` | 低延迟信号：本地写入 / pull 应用 / reset 后 emit，UI 收到就重读 |
| `TasksViewModel` 加 `uiTick`（参与 `combine`）与 `reconcileUi()` | resume 时对账：revision 对不上就 `Log.w("ui-consistency", …)` 记一次，非 0 即为漏信号 |

**明确没有做的事**：不加定时器/心跳、不做全局 DB 轮询、不起后台重算投影。
所有改动要么是「本来就在发生的赋值」，要么是某个事件点上的 O(1) 比较。

### 为什么只改清单页

`collectAsState()` 对 `SharingStarted.WhileSubscribed` 的页面会让 upstream 常驻（真正的资源浪费）。
清单页是 `Eagerly`，改动安全；日历/统计/详情沿用旧机制，等这套验证通过再逐个评估。

### 验证

- `:app:assembleDebug` 通过，已装机。
- 待真机验收：后台 → 插件添加若干任务 → 切回不下拉，应全部出现；
  并且 `logcat -s ui-consistency` **不应有输出**（有输出说明常驻收集没生效）。

### 补充：插件写操作后主动通知 UI（2026-11-28）

上面那套「常驻收集 + resume 对账」是消除脱钩，属于结构性保证。但用户实测后提出的需求
更直接：**插件在别的进程里改完数据，App 的界面应当立刻跟上，而不是等 Room 回调或下拉刷新。**

于是在写入点补一次主动信号：

```kotlin
// ImeTaskProvider.writeTask 里，op 落库之后
runCatching { entryPoint().repository().signalDataChanged() }
```

`signalDataChanged()` 就是往 `dataChanges` 里再 emit 一次（`TasksViewModel` 收到后 `uiTick++`，
`state` 随之重算）。写 op 本身已经发过信号，这里多喊一嗓子的价值在于**不依赖时序**：
Room 事务回调在哪个线程、什么时候到，UI 不必关心。

链路：

```
插件 → provider 调用（跨进程）→ App 内 TaskCommands 写 op → Room 落库
                                    ↓
                        signalDataChanged()
                                    ↓
                    TasksViewModel.uiTick++ → state 重算
                                    ↓
                    Compose collectAsState 重组 → 界面更新
```

注意这里的写入**本来就发生在 App 进程内**（插件通过 provider 调用，不是直接改库），
所以没有「双写」问题，也不需要额外的跨进程广播。
## 分页选中态：既跟手又不闪（2026-12-09）

### 现象

清单页的分类高亮、日历页的日期高亮，切 tab 回来时会来回闪动。修掉闪动之后又冒出两个新问题：
滑页时高亮不跟手（松手前完全不动），切换时高亮是整块瞬切（看着像「闪过去」）。
用户的原话：**「设置里的要跟手很多」「能不能从原来的滑到新的上面去」**。

### 根因：把一个「连续量」当成了「布尔量」

分页的选中态其实有两个来源，之前混在一起：

| 来源 | 变化时机 | 适合干什么 |
| --- | --- | --- |
| `currentPage + currentPageOffsetFraction` | 拖动中每帧都变 | 驱动**视觉**（高亮位置） |
| `settledPage` | 手指松开、吸附完成后才变 | 写回**业务状态** |

旧代码的视觉高亮来自业务状态（`state.scope` / `state.selectedDate`），而业务状态只在
`settledPage` 时更新 —— 于是拖动全程高亮不动，落定瞬间整块跳变。
反过来直接拿 `currentPage` 驱动业务状态又会闪：吸附动画途经的每一页都会回写一次，
两侧互相覆盖。真正的解法不是二选一，而是**分开用**。

### 做法

`core/designsystem/PagerSelection.kt` 里的 `pagerSelection(pagerState): Float`：

```kotlin
@Composable
fun pagerSelection(pagerState: PagerState): Float {
    val selection = remember(pagerState) { Animatable(pagerState.currentPage.toFloat()) }
    LaunchedEffect(pagerState) {
        snapshotFlow {
            pagerState.isScrollInProgress to
                (pagerState.currentPage + pagerState.currentPageOffsetFraction)
        }.collect { (scrolling, position) ->
            if (scrolling) selection.snapTo(position)                     // 拖动：贴着 pager 走
            else selection.animateTo(position, tween(Tokens.Motion.BASE))  // 落定：滑到目标页
        }
    }
    return selection.value
}
```

两条硬约束，都是踩过的坑：

1. **锚点只能有一个**。别在 `settledPage` 和 `currentPage` 之间按滚动状态切换：松手吸附结束的那一帧
   `settledPage` 可能还是旧页，而 `currentPage` 已是目标页 —— 切换会先跳回旧页、下一帧再跳回新页，
   用户看到的就是「闪一下，然后不闪了」。全程只用 `currentPage + currentPageOffsetFraction` 一个锚点。
2. **跟随别用 `animateFloatAsState`**。它每次 target 变化都重启一段 tween，拖动时值一路滞后；
   而滚动中又直接展示原值，松手切回插值时滞后量一次性暴露，又是一闪。改用 `Animatable`：
   滚动中每帧 `snapTo`，内部值与展示值始终一致，没有滞后量可暴露；非滚动时才 `animateTo`，
   `scrollToPage` 瞬移（`isScrollInProgress` 在同一帧内 true→false，composition 观察不到）
   因此在同一帧内把位置从旧页插值到新页，看到的就是「从原来的滑到新的」。

再向上，`positionInGroup(page, groupStartPage, count)` 负责把绝对页号换算成格位
（日历页号是「距今天多少天」，周条只有 7 格 —— 忘了换算，强调值会整条落到 0 之外，高亮凭空消失），
`selectionEmphasis(index, position)` 给出 0..1 的强调度，两处高亮共用，手感才一致。

渲染方式两处不同：

- **日历周条**：等宽 7 格，底板用 `Modifier.drawBehind` 直接画圆角矩形，位置来自连续格位，
  既不用撑覆盖层，也没有「量不出格子高度」的问题；文字与圆点颜色按 `selectionEmphasis` 插值。
- **待办筛选行**：chip 宽度不等，做不了滑动的实体块，于是底色/描边/文字都按强调度插值，
  拖动时高亮在两片之间连续移动，点选时平滑过渡。

### 别把连续量读到顶层

`pagerSelection` 的读取**必须下推到真正需要它的子组件**（`WeekStrip` / `ScopeFilterRow`）：
它拖动时每帧都变，读到屏幕顶层会把整棵子树拖进每帧重组，反而更卡、更不跟手。

### 相邻页才动画，跨多页直接跳

点分类 chip、点日期、点顶部箭头时的反向同步（scope/选中日 → pager）分两种：

```kotlin
if (abs(target - pagerState.settledPage) <= 1) pagerState.animateScrollToPage(target)
else pagerState.scrollToPage(target)
```

跨多页 `animate` 会一路掠过中间页，每页都要现算一次列表（日历每页一个 `LazyColumn`），
既卡顿又没有信息量。跳转时高亮仍由 `pagerSelection` 插值，所以看上去是「高亮滑到新位置」。

### 验证

- `core:designsystem` 新增 `PagerSelectionTest`（5 个用例）：格位换算、跨组夹取、空组、
  强调度连续性与越界保护。
- 安卓全量单测 **184 passed / 0 failed**（`./gradlew test --offline`，需 `TODO_TEST_HOME`）。
- 手感与动画只能真机确认 —— 这两处改动没有可自动化的判据。
