# 复杂任务 · 实施进度与验收记录

本文记录 `docs/complex-tasks-design.md` 与 `docs/complex-tasks-implementation-guide.md` 的实际落地情况、验证命令与真实结果。设计口径以那两份文档为准；本文只记录「做到哪里、怎么验证、还剩什么」。

## 当前状态（已完成）

> 本文件记录设计 §1–§6 的实施结果。**实现已完成**，剩余项均为设计允许的后续增强，列在最后。

### 一句话结论

复杂任务树、任务模板、重演计划（服务端执行 + 指定设备执行）已在服务端、Windows、Android 三端落地，协议层包含原子组、v2 入口与能力协商；全部验收通过。

### 最终验收（真实执行）

| 端 | 命令 | 结果 |
| --- | --- | --- |
| 服务端 | `./.venv/bin/python -m pytest` | **265 passed** |
| 服务端 | `./.venv/bin/python -m ruff check app tests` | `All checks passed!` |
| Windows 前端 | `cd windows && npm test` | **12 + 50 passed** |
| Windows 前端 | `npm run check` | `svelte-check found 0 errors and 0 warnings` |
| Windows Rust | 容器 `todo-windows-cross:rust1.95-xwin0.23.1` 内 `cargo test --lib --no-default-features` | **170 passed** |
| Android | 六模块 `test` + `app:compileDebugKotlin`（`--offline --rerun-tasks`，168 tasks 真实执行） | **287 passed**（六模块），全仓 **405 passed / 0 failed** |

Android 各模块：`core:domain 144`、`core:data 76`、`core:sync 42`、`feature:recurrence 15`、`feature:detail 7`、`feature:tasks 3`；全仓另含 `core:ai 40`、`core:reminder 8`、`core:network 25`、`core:designsystem 14`、`feature:calendar 19` 等。

### 本轮（收尾轮）补齐的内容

| 端 | 内容 |
| --- | --- |
| Windows | `CreateTaskInput` 支持 `parent_task_id`/`branch_order`（新建即挂到父任务，缺省排在父项末尾）；模板实例化服务层 + 「从模板新建」对话框（标题/笔记/优先级/跳过节点/关闭节点）；手动请求排队态（请求执行方运行、等待提示、取消） |
| Android | 新建页「所属任务」选择（候选 = 有效启用任务，按标题排序，跟随父任务清单）；「从模板新建」底部弹层（模板列表 → 覆盖项 → 节点勾选跳过）；详情与列表的「请求执行方运行」+ 排队/取消 |
| 服务端 | 生成位置挂到挂载分支；设备计划暂停先 `pause_requested`、确认走 `ack_pause`（新增 `pause_not_pending`） |

### 设计章节对照

| 设计章节 | 落地情况 |
| --- | --- |
| §1 复杂任务树模型 | 六个字段与值域、树投影（`tree.py`，三端同向量）、绑定/解绑、启用关闭、步骤提升、两种删除、进度 |
| §2 任务分支的界面 | 两端详情树、列表/图形切换、拖拽或菜单排序、关闭分支的显示开关 |
| §3 任务模板实例化 | 模板实体与版本、定义校验、原子实例化、`overrides`、相对日期、两端对话框 |
| §4 重演计划的服务器执行 | 计划/轮次/控制三类记录、Cron 解析、调度器、额度与停止水位、暂停恢复、提交广播 |
| §5 指定设备执行 | Ed25519 持有证明、执行方交接、离线候选、两端本地调度与检查点、手动请求队列 |
| §5.1 协议边界 | 原子组登记与整组安装、v2 入口、能力协商与严格模式拦截 |
| §6 验收与文档 | `server-protocol.md` 第十九章、两端同步指南、README、本文档 |

### 环境注意事项（复验时必读）

- **Android**：必须设 `JAVA_HOME`/`ANDROID_HOME`/`ANDROID_SDK_ROOT`/`ANDROID_USER_HOME`/`GRADLE_USER_HOME`/`XDG_DATA_HOME`/`TODO_TEST_HOME` 全部指向 `.toolchain/`（`~/.android` 与 `$HOME` 只读）；离线加 `--offline`；要真实重跑加 `--rerun-tasks`（否则 `FROM-CACHE`/`UP-TO-DATE` 会让 `test-results` 为空）。
- **Windows Rust**：本机 rustc 1.63 低于要求、`~/.cargo` 只读，验收走容器；容器内临时把 `specta` 移入 `[dependencies]`、挂载 `shared/`，**跑完必须还原 `Cargo.toml`**。依赖缓存可以复用 `.toolchain/win-build/cargo`（599M），但新依赖（`ed25519-dalek`）仍需联网解析，网络不稳时用 `CARGO_HTTP_TIMEOUT=300 CARGO_NET_RETRY=5`。
- **磁盘**：根分区长期偏紧。可安全删除的只有可重建缓存（`.toolchain/win-build/build/src-tauri/target`、`windows/src-tauri/.tmp-target`、`.tmp-cargo-home`）；不要删源码、`.toolchain/gradle-home`、`.toolchain/win-build/cargo`。
- **绑定生成**：`npm run gen:bindings` 需要 PowerShell，本机不能跑，`ipc-bindings.generated.ts` 是手工补的，应在 Windows 上复核一次。

### 登录失效后的恢复流程修复（2026-12-12）

Windows 客户端登录过期后出现过三种互相矛盾的表现，根因分别是：

| 现象 | 根因 | 修复 |
| --- | --- | --- |
| 输入正确密码仍报「待恢复操作无效」 | 服务端 `start_merge` 对整批操作严格校验（actor/device/时钟/值域），**任何一条不合法就整批 400**；客户端反复重试同一批坏操作，永远失败 | 改为**逐条隔离**：不合法操作以 `discarded` 回执返回（带 `reason`），合法操作照常合并；客户端收到 `reauth_invalid_op` 时清掉旧恢复请求，可重新输入密码重试，并在成功后提示被丢弃的条数 |
| 点「放弃数据」提示「登录状态已失效，请重新登录」 | 后台同步在过期状态下返回 `auth_required`，worker 把它写进 `last_error`，设置页横幅把恢复流程的真实错误盖住 | 过期是状态不是故障：worker 不再为 `auth_required` 写 `last_error`，改由专门的「登录已过期」提示承担 |
| 取消后点「退出登录」提示不能跳过恢复 | `auth_logout` 在 `is_expired` 时直接拒绝，过期账号被锁死在本机 | 允许过期账号退出（清凭据与恢复状态、保留本地数据库），退出前确认会放弃未同步修改 |

界面：重新验证从设置面板内嵌区块改为**独立小弹窗** `windows/src/components/ReauthDialog.svelte`——密码恢复、逐条冲突裁决、放弃本机数据、取消四条出路都在弹窗内完成，关闭即丢弃密码，不在设置页残留。

验收：服务端 `pytest` **266 passed**（新增 `test_invalid_ops_are_discarded_instead_of_failing_the_batch`）；Windows 前端 `npm test` **62 passed**、`npm run check` **0 错 0 警**、`npm run build` 通过；容器内 `cargo test --lib --no-default-features` **170 passed**。

**Android 端排查结论**：恢复界面本来就是独立的 `RecoveryDialog`（不是内嵌设置页），也没有「过期横幅盖住恢复错误」的问题（过期提示是状态文案，弹窗错误走独立 toast）。但有两处与 Windows 同源的缺陷，已一并修掉：

1. 恢复失败后不清除当前尝试——`reauth_expired` 才清，`reauth_invalid_op` 会一直复用同一条恢复记录被反复拒绝；现在两者都清，下次重新输入密码会用新请求 ID 重建。
2. 云端恢复中途（已取快照令牌、尚未激活）时拒绝退出登录。现在允许退出并放弃半成品恢复（清令牌），提示「未完成的云端恢复已放弃」。
3. 顺带对齐：恢复成功时若服务端隔离了无法恢复的操作，toast 会带上丢弃条数（`RecoveryOutcome.Success.discarded`）。

Android 验收：`:app:compileDebugKotlin` 通过，全仓 `./gradlew test` **405 passed / 0 failed**。

### 已知限制（设计允许的后续增强，非缺陷）

1. 两端 UI 只验证到编译与单测，**未做真机/桌面实机走查**（本机无显示与 Android 设备）。
2. `ipc-bindings.generated.ts` 是手工补的（`npm run gen:bindings` 需要 PowerShell），应在 Windows 上跑一次 `npm run check:bindings` 复核。
3. Android 计划列表的「最近一轮」仍是逐计划请求（`runs?limit=1`），服务端没有批量 runs 端点；`requests` 的 N+1 已消除。
4. 客户端调度不承诺后台准点（Android WorkManager 15 分钟下限）；服务端调度器每 30 秒一轮。
5. 统计页没有逐条任务行，因此「显示已关闭」只改变统计口径并标出关闭分支贡献，不做逐行灰显（日历行已灰显）。

### 收尾补齐（2026-12-12 第二轮）

原「已知限制」里的四项已补齐：

| 项 | 落地 |
| --- | --- |
| 模板复制（设计 §3） | 服务端 `POST /v1/templates/{template_id}/copy`：复制定义与名称（缺省「原名（副本）」），`command_id` 幂等，**不复制**引用它的重演计划；两端各有「复制」入口，Android 还会选中新副本 |
| 手动请求轮询 | Windows 计划面板每 25 秒刷新待处理请求，`$derived` 收成布尔依赖避免计时器被反复重建；Android 改用批量端点 |
| Android 列表 N+1 | 服务端新增 `GET /v1/recurrence/requests?workspace_id=`（按 `plan_id` 分组），计划列表一次取回，请求数从 `1+N` 降到 `1` |
| 日历/统计「显示已关闭」 | 两端都加了开关：日历行半透明 + 徽标，统计在分布图上用半透明段标出关闭分支贡献并说明口径 |

顺带修掉一个真实缺陷：Android `CalendarSnapshot.build` 内层调用 `tasksOn` 时漏传 `showClosed`，导致「开关打开但当天列表仍不显示已关闭任务」——新加的用例先红后绿。

验收：服务端 **272 passed**、`ruff check` 全绿；Windows 前端 **12 + 60 passed**、`svelte-check` 0 错 0 警、容器内 `cargo test --lib` **174 passed**；Android 全仓 **417 passed / 0 failed**。

### 关键文件索引

| 关注点 | 入口 |
| --- | --- |
| 树投影与规则 | `server/app/core_domain/tree.py`、`shared/testvectors/tree_{structure,cycle}.json` |
| 字段与值域 | `server/app/core_domain/op.py` |
| 树命令 | `server/app/features/task_tree/usecase.py` |
| 模板 | `server/app/features/task_template/usecase.py` |
| 重演计划与调度 | `server/app/features/recurrence/usecase.py`、`app/db/sql/0014–0018` |
| 设备身份 | `server/app/infra/ed25519.py`、`server/app/features/device/usecase.py` |
| 原子组与拉取 | `server/app/db/groups.py`、`server/app/features/sync_pull/usecase.py` |
| 能力与兼容 | `server/app/features/workspace_capability/usecase.py`、`server/app/api/v2.py` |
| 两端同步 | `docs/client-sync-integration.md`、`docs/android-sync-integration.md` |

---

## 已完成

### 阶段 1：协议与纯模型

| 范围 | 位置 | 结果 |
| --- | --- | --- |
| 任务新增字段与值域 | `server/app/core_domain/op.py` | `parent_task_id / branch_enabled / branch_order / branch_view_default / assignee_id / recurrence_run_id` 六个字段；新增 `parent_ref / view_or_null / id_or_null` 值域；`RESERVED_TASK_FIELDS` + `is_reserved_field` 标记执行命令专属字段 |
| 确定性树投影 | `server/app/core_domain/tree.py` | 父边过滤（self / missing / tombstoned / cross_workspace）、按父字段写入键 `(physical_ms, counter, node_id, op_id)` 查环丢边、迭代 `effective_enabled`、启用直接子项进度 |
| 投影接入 | `server/app/core_domain/projection.py`、`server/app/features/projections/schemas.py` | 工作区投影与响应模型输出 11 个树字段；树计算先于日期与完成态过滤 |
| 契约与向量 | `shared/protocol/task_tree.schema.json`、`shared/testvectors/tree_structure.json`、`shared/testvectors/tree_cycle.json` | 三端共读的树向量；含关闭分支、解绑、混排步骤、环裁决、自引用、墓碑、跨工作区 |
| Android 纯模型 | `android/core/domain/.../Projection.kt`、`MergeState.kt`、`Op.kt` | `TreeInfo` + `buildTaskTree` + 11 个 `TaskItem` 字段；`TestVectorTest` 读同一组向量；2000 层深树迭代测试 |
| Rust 纯模型 | `windows/src-tauri/src/core_domain.rs` | `State::field_cell`、`TreeInfo`、`build_task_tree` 与 11 个 `Task` 字段；`testvectors::assert_tree` 断言两个向量 + 投影填充测试 |

### 阶段 2：任务分支纵向切片（服务端）

| 能力 | 位置 | 说明 |
| --- | --- | --- |
| 父引用即时校验 | `server/app/features/sync_push/usecase.py::_guard_task_parent` | 自引用、跨工作区、成环即时拒绝；分布式并发的无效边仍由投影裁决兜底 |
| 保留字段与来源 | `op.py::validate_semantics`、`sync_push/usecase.py` | 普通 push 拒收 `recurrence_run_id`；拒收 `source=system`，系统来源只允许服务端内部命令 |
| 步骤提升 | `POST /v1/tasks/{task_id}/promote-step` | 原子生成新任务并移除原步骤；`command_id` 幂等，重试返回同一任务 |
| 删除分支 | `POST /v1/tasks/{task_id}/delete-branch` | `mode=promote` 只墓碑当前任务并提升直属子任务；`mode=cascade` 删整棵子树；`expected_child_ids` 校验预期范围，不一致返回 `tree_conflict` |
| 提醒过滤 | `server/app/features/dsh/reminder.py` | 到期提醒按「自身与祖先分支开关」过滤；投递前再用最新状态二次确认（存活、未完成、时间未变、仍有效启用）；关闭分支期间不发、恢复后按补发窗口触发 |

### 阶段 2 界面（Windows）

| 能力 | 位置 | 说明 |
| --- | --- | --- |
| 本地命令 | `windows/src-tauri/src/services/tasks.rs`、`commands.rs` | 设置/解除父归属、切换分支开关、提升清单步骤、两种删除分支、设置默认视图；10 个单元测试 |
| IPC 与状态 | `windows/src/lib/{types,ipc,store.svelte,selectors}.ts` | 树字段类型、命令封装、视图偏好（上次使用 > 任务默认 > 全局默认）、按 `effective_enabled` 过滤 |
| 界面 | `windows/src/components/{TaskTreePanel.svelte,DetailDrawer.svelte,TaskList.svelte,TaskRow.svelte,Toolbar.svelte}` | 详情子任务树、所属任务、开关、提升、删除确认、列表/图形视图切换与「显示已关闭」 |
| 子项排序 | `windows/src-tauri/src/services/tasks.rs`、`TaskTreePanel.svelte` | `move_branch_child` 命令：相邻中间值 + 精度不足批量等距重排；详情树支持拖拽与 Alt+↑/↓ |
| 本地提醒过滤 | `windows/src-tauri/src/reminder/{scheduler,runner,notifier}.rs` | 候选与投递按 `effective_enabled` 派生，关分支立即取消预约、点击时再查最新投影 |

### 阶段 2 界面（Android）

| 能力 | 位置 | 说明 |
| --- | --- | --- |
| 本地命令 | `core/data/.../repository/TaskCommands.kt` | `setParent`、`setBranchEnabled`、`setBranchViewDefault`、`promoteSubtask`、`deleteBranch`；创建时可带父引用与位置；12 项命令测试 |
| 错误类型 | `core/domain/.../DomainError.kt` | 新增 `parent_cycle`、`task_tree_conflict`、`subtask_changed` 等不可重试错误 |
| 视图偏好 | `core/data/.../settings/TaskViewPreferences.kt` | 按账号/工作区/任务隔离的本机视图偏好，优先级 上次使用 > 任务默认 > 个人全局（3 项测试） |
| 界面 | `feature/detail/{TaskDetailScreen,TaskDetailViewModel,TaskTreeUi}.kt`、`feature/tasks/{TasksScreen,TasksViewModel}.kt` | 详情子任务树、所属任务选择、开关、提升、两种删除确认、列表/图形视图切换、关闭分支过滤与「显示已关闭」（7 项布局测试） |
| 子项排序 | `core/domain/BranchOrdering.kt`、`TaskCommands.moveBranchChild`、`TaskDetailScreen` | 菜单（置顶/上移/下移/置底）与**长按拖拽**两个入口共用同一命令；按相邻中间值或批量重排写 `branch_order` / `__subtask:order`，带兄弟快照冲突检测（11 项用例） |
| 本地提醒过滤 | `core/reminder/ReminderPlanner.kt`、`ReminderScheduler/Receiver/DshReminderBridge` | 关闭分支不预约、已预约取消且不记账；回调再查最新投影（8 项用例） |

### 阶段 3：模板实例化（服务端）

| 能力 | 位置 | 说明 |
| --- | --- | --- |
| 模板实体 | `op.py`（`task_template`）、`POST /v1/templates`、`GET /v1/templates` | 版本化 `definition` LWW 文档 + `revision`；结构编辑带 `expected_revision`，过期写入返回 `revision_conflict` |
| 定义校验 | `server/app/features/task_template/usecase.py::validate_definition` | 单根、无环、父存在、深度 ≤ 20、节点 ≤ 200、定义 ≤ 64KB；时间支持 `unset / absolute / relative` |
| 原子实例化 | `POST /v1/templates/{template_id}/instantiate` | 单事务写完整棵树（任务 + 清单步骤混排），父先子后；`command_id` 幂等；`activate=false` 可整棵关闭 |
| 相对日期 | 同上 | 相对偏移基于请求的 `reference_ms`（缺省为提交时刻），输出仍为 RFC 3339 |

### 阶段 4：重演服务器执行（服务端）

| 能力 | 位置 | 说明 |
| --- | --- | --- |
| 计划与轮次实体 | `op.py`（`recurrence_plan` / `recurrence_run` / `recurrence_control`） | 定义走普通同步 LWW；轮次与控制记录是保留实体，普通 push 拒收 |
| 控制记录与调度水位 | `app/db/sql/0014_recurrence.sql`、`features/recurrence/usecase.py` | `recurrence_control`（状态、执行方、执行版本、配置修订、下次触发、已用额度）与 `recurrence_run_key`（唯一键） |
| 计划管理 | `GET/POST /v1/recurrence/plans`、`PATCH`、`POST .../status`、`POST .../quota`、`DELETE` | 创建（模板 / 任务快照 / 内联定义）、按修订更新、暂停与恢复、追加额度、删除 |
| 手动触发 | `POST /v1/recurrence/plans/{id}/run` | 手动与定时成功生成都计入额度；`request_id` 幂等，重复提交返回原轮次 |
| 定时提交 | `scheduler_tick(services, now=...)` + `run_scheduler` | 到点计划整轮生成；跨过的分钟跳过、不补建；额度或截止耗尽转入 `exhausted`；挂载分支关闭转入 `blocked` |
| 轮次读取 | `GET /v1/recurrence/plans/{id}/runs` | 返回历次轮次的触发方式、触发键、来源修订、根任务与提交结果 |
| 同步可见 | 控制记录快照写成 `recurrence_control` op | 状态、额度、下次触发与执行版本随普通 pull 送达其他设备 |
| 分支联动 | `sync_push` 树 op 落库后调用 `reconcile_after_tree_change` | 分支关闭立刻暂停挂载计划（原因「挂载分支已关闭」），重新启用按新生效时间恢复；用户主动暂停的计划不自动恢复 |
| 生命周期 | `main.py` lifespan | 调度器随 `recurrence_scheduler_enabled` 启动，停机时随 background 任务取消 |

### 阶段 5：指定设备执行（服务端）

| 能力 | 位置 | 说明 |
| --- | --- | --- |
| Ed25519 验签 | `app/infra/ed25519.py` | 纯 Python 实现（RFC 8032），含签名生成用于互操作自证；`tests/test_ed25519.py` 跑官方向量 |
| 设备身份 | `app/db/sql/0015_device_identity.sql`、`features/device/` | 公钥登记、一次性挑战（5 分钟）、持有证明（10 分钟 JWT）；挑战不可重放 |
| 执行方交接 | `POST /v1/recurrence/plans/{id}/executor` | `request` → `transferring`（停调度）、`confirm` → 切换并 `executor_epoch + 1`、`abort` 放弃；仅 owner 可操作 |
| 设备提交轮次 | `POST /v1/recurrence/plans/{id}/runs` + `X-Device-Proof` | 只有当前绑定设备能提交；服务器不再为设备计划生成；同一触发键幂等 |
| 能力协商与兼容边界 | `GET/PATCH /v1/workspace/capabilities`、`workspace_feature` 表、push 的 `X-Protocol-Version` | 服务端权威能力清单；owner 可开严格模式，届时低于 1.1 的客户端写入返回 `426 client_upgrade_required`，默认放行 |
| Windows 本地调度 | `windows/src-tauri/src/recurrence/scheduler.rs` | 45 秒一轮：读检查点→取计划→纯函数判定→提证明→`sched:{next_due_ms}` 提交；失败按错误码分类与指数退避；29 个纯函数用例 |
| Windows 离线候选 | `recurrence/candidates.rs`、`scheduler.rs`、`flow.rs` | 本地展开树并生成 `id_map`，提交带 `candidates`/`candidate_revision`；`revision_conflict` 重拉模板重试一次、`candidate_conflict` 存草稿不自动重试；21 个用例 |
| Android 本地调度 | `core/domain/RecurrenceSchedule.kt`、`core/sync/DeviceScheduleRunner.kt`、`RecurrenceScheduleWorker.kt` | 前台每分钟 + WorkManager 15 分钟兜底；Room 检查点；只补当前触发点不补历史；22+11 个用例 |
| Android 离线候选 | `core/domain/RecurrenceCandidate.kt`、`RecurrenceManager`、`RecurrenceCandidateStore` | 领域层纯函数展开（不依赖 UUID/时钟），提交带候选；冲突留草稿；模板来源每次拉取模板修订；15+3 个用例 |
| 离线候选受理 | `submit_run` 的 `candidates`/`candidate_revision`/`id_map`、`instantiate_tx` 的 `id_map` | 设备可提交本地展开的任务树与 ID 映射；服务端校验结构、来源修订与 ID 占用后采纳候选 ID，重试仍幂等 |
| 备份/导入防护 | `list_plans`、`recurrence_control` | 只有计划定义、缺少控制记录时显式显示 `paused`（原因「等待重新授权」）且不调度，避免恢复出的服务器与原执行设备同时生成 |
| 原子组记录与拉取边界 | `0016_atomic_group.sql`、`app/db/groups.py`、`sync_pull/usecase.py` | 复合命令的 op 登记为连续 seq 区间；pull 页尾落在组中间时**一律补齐整组**（单组硬上限 10000，超限报 `atomic_group_too_large`），并按实际最后序号重算 `has_more`；响应新增 `groups` |
| v2 入口 | `app/api/v2.py` | `/v2/sync/push` 强制 `X-Protocol-Version`，`/v2/sync/pull` 必带 `groups`；行为与 v1 等价，作为后续协议演进入口 |
| 客户端整组安装 | Windows `storage::install_pulled_page` + `sync/engine.rs`；Android `AtomicGroupInstall` + `AtomicGroupPullInstaller` | 组内 op 与普通 op 同事务落库后才推进游标；组不完整时只装安全前缀、不越组，重拉超限则以可识别错误停止本轮 |
| Windows 密钥与证明 | `windows/src-tauri/src/recurrence/` | Ed25519 密钥文件（原子写、Unix 0600）、`/v1/devices/*` 客户端、证明缓存（临期刷新）、11 条 Tauri 命令与 `RecurrencePanel.svelte` |
| Windows 计划界面 | `windows/src/components/RecurrencePanel.svelte` | 本机设备卡与计划卡：状态/原因、执行方、额度、下次触发、最近轮次，暂停恢复、手动运行、本机提交、追加额度、交接、删除 |
| Android 密钥与证明 | `core/sync/.../{DeviceSigner,RecurrenceManager}.kt` | Keystore Ed25519（API 33+），低版本按 `DeviceExecution` 降级为只读管理；证明链与缓存、幂等触发键 |
| Android 计划界面 | `feature/recurrence/` | 计划列表与详情、按钮可用性策略、错误码中文映射、本机设备提交 |

### 阶段 4 基础：Cron 纯模型

`server/app/core_domain/cron.py`：五段式解析（整数、`*`、枚举、范围、步进）、日与星期同时受限取「或」、`0/7` 等价、IANA 时区求候选、DST 跳过分钟不生成、重复分钟只取第一次、恢复点严格排他。域层不读系统时钟。

## 验收命令与真实结果

| 命令 | 结果 |
| --- | --- |
| `cd server && ./.venv/bin/python -m pytest` | **222 passed**，1 条既有 `httpx` 弃用告警 |
| `cd server && ./.venv/bin/python -m ruff check app tests` | `All checks passed!` |
| `cd server && ./.venv/bin/python -m ruff format --check app tests` | 改动文件已格式化（基线既有格式差异未一并处理） |
| `cd android && ./gradlew test --offline` | **BUILD SUCCESSFUL**；全仓 **366** 个测试结果、0 失败（`core:domain` 112、`core:data` 76、`core:sync` 35、`feature:recurrence` 15 等） |
| `cd android && ./gradlew :app:assembleDebug --offline` | **BUILD SUCCESSFUL**（需既有 `DSH_KEYSTORE` 前置条件） |
| `cd server && ./.venv/bin/python -m pytest`（第 8 轮后） | **261 passed**，含设计文档第 6 节的验收场景 2 个、重演计划 17 个、设备身份 5 个、Ed25519 向量 5 个、能力协商与兼容边界 4 个、原子组 3 个、v2 入口 2 个、提醒二次确认 1 个用例 |
| `cd windows && npm test` | **49 passed**（12 task-creation + 37 lib） |
| `cd windows && npm run check` | `svelte-check found 0 errors and 0 warnings` |
| `cd windows/src-tauri && cargo test --lib --no-default-features` | 镜像 `todo-windows-cross:rust1.95-xwin0.23.1` 容器内：**158 passed; 0 failed**（含树命令、重演设备、调度、候选、整组安装、排序与提醒过滤用例），无告警 |
| `cargo xwin check --lib --target x86_64-pc-windows-msvc` | **Finished**（desktop 特性代码的编译验证） |

Android 验收需要额外环境（本机 `~/.android` 只读）：

```bash
export JAVA_HOME=/home/qianxue/To-Do-List/.toolchain/jdk
export ANDROID_HOME=/home/qianxue/To-Do-List/.toolchain/android-sdk
export ANDROID_SDK_ROOT=$ANDROID_HOME
export ANDROID_USER_HOME=/home/qianxue/To-Do-List/.toolchain/android-user-home
export GRADLE_USER_HOME=/home/qianxue/To-Do-List/.toolchain/gradle-home
export XDG_DATA_HOME=/home/qianxue/To-Do-List/.toolchain/xdg-data
export TODO_TEST_HOME=/home/qianxue/To-Do-List/.toolchain/home
```

Rust 复验（容器内）：把 `windows/src-tauri` 与 `shared/` 挂进镜像，并把容器内临时把 `specta`
移入 `[dependencies]`（Linux 目标不编译 Windows-only 依赖），验证后还原 `Cargo.toml`：

```bash
docker run --rm --pull=never --user "$(id -u):$(id -g)" \
  --env HOME=/tmp/h --env CARGO_HOME=/src/.tmp-cargo-home \
  --env CARGO_HTTP_MULTIPLEXING=false --env CARGO_TARGET_DIR=/src/.tmp-target \
  --mount "type=bind,source=$PWD/windows/src-tauri,target=/src" \
  --mount "type=bind,source=$PWD/shared,target=/shared,readonly" \
  --workdir /src todo-windows-cross:rust1.95-xwin0.23.1 \
  cargo test --lib --no-default-features
```

## 设计文档第 6 节验收场景（服务端）

`server/tests/test_acceptance_scenarios.py` 覆盖可在服务端断言的场景：

1. **绑定再解绑**：普通待办挂到复杂任务分支后解除归属，任务 ID、清单、标题、状态、提醒、创建时间与分类都不变，父引用归零；历史时间线能查到 `parent_task_id` 的变更。
2. **关闭分支的启用/停用**：模板生成的关闭分支（含清单步骤）在启用后进入父进度，完成后关闭仍保留已完成状态，只是退出分母；重新启用不丢进度。

第三个场景（每周计划 + 设备绑定 + 额度与恢复）由 `test_recurrence.py` 与 `test_recurrence_device.py` 覆盖。

## 尚未完成

1. **阶段 2 界面**：两端均已接入同父子项排序（Windows 拖拽 + 键盘；Android 菜单 + 长按拖拽）、本地提醒按关闭分支过滤、列表行「已关闭」徽标（Android）；候选草稿在 Android 支持查看/丢弃。
2. **阶段 4 剩余**：执行方切换（`transferring` 与交接确认）、`skip_if_running` 的手动提示细节、计划管理与轮次历史界面。
3. **阶段 5 剩余**：设备时钟回拨只做保守跳过，无可信时钟场景未覆盖；Android 低版本（API < 33）只能降级为管理端；候选草稿目前只展示摘要，没有单独查看/丢弃入口。
4. **阶段 5.1 协议层**：原子组、页尾补齐（含 1040 op 的大组用例）、v2 入口、严格模式拦截与两端整组安装均已完成；单组硬上限 10000，超出时服务端明确报 `atomic_group_too_large`。
5. **阶段 6**：README、协议、各端同步指南与升级说明收尾，灰度开关。

## 已知限制

- 服务端复合命令暂用 v1 风格路由（`/v1/tasks/...`、`/v1/templates`），尚未引入原子组回执；客户端 pull 在整棵树写入期间可能看到中间态（同一事务已保证提交后完整，但拉取分页不识别组边界）。
- 树投影在服务端响应中新增字段，旧客户端按「未知字段忽略」处理；尚未做工作区级能力边界拦截。
- 提醒过滤按候选任务的祖先链实时求值，未在 `dsh_remind_index` 中物化有效开关（避免迁移与索引不一致；如后续调度量大再考虑物化）。
