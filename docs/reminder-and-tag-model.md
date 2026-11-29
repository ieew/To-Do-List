# 提醒与标签建模规格

> 已裁定：Windows 端采用 Tauri 2 + Rust 后端 + 前端界面，撤销早期 WinUI 3 方案。

## 一、提醒落地口径

### 数据模型

- `remind_at` 挂在 `task` 实体上，`operation="set"`，UTC 毫秒，字段级 LWW。
- `last_fired_at`、`snooze_until` 仅存客户端本地表，不进入 `op_log`，不参与同步。
- MVP 只支持单次绝对时间提醒。重复规则作为后续迭代，升级为独立 `reminder` 实体。

### Android 调度

- 声明 `USE_EXACT_ALARM`（普通权限，安装即授予），优先使用 `setAlarmClock()`。
- 每条提醒使用唯一 data URI 的 `PendingIntent`，避免互相覆盖。
- 处理 `BOOT_COMPLETED`：从本地 SQLite 读取未来 `remind_at` 并重建 Alarm。
- 调度前检查 `canScheduleExactAlarms()`，不可用时降级为非精确提醒并提示用户。
- **冷启动兜底**：闹钟把进程拉起来时投影还没加载，`ReminderReceiver` 不能拿「投影里找不到任务」
  当任务不存在。`PendingIntent` 里随身带 `title`，找不到投影任务时按「未完成」处理并用快照标题
  弹通知；否则会「闹钟响了、进程也起了，但通知没弹，还记了 last_fired_at」→ 永久丢一条提醒。

### Windows 调度（已实现）

- 关闭主窗口默认隐藏到**系统托盘**（可在设置中关闭），Rust 进程与提醒循环常驻；托盘菜单提供「显示主窗口 / 打开便利贴 / 立即同步 / 退出」。
- 提醒循环每 **30 秒** tick 一次，并用 `Notify` 在本地写入、设置变更、稍后提醒、同步拉回变更时立即唤醒；睡眠唤醒与修改系统时间由 tick 自然覆盖。
- **扫描全部工作区**（不只是当前工作区）：逐 workspace 走增量投影缓存，按 `task_id` 去重。否则切到别的工作区后旧提醒会静默失效。
- 生效时刻 = `remind_at - reminder_lead`，与 `snooze_until` 取较晚者；每条 `remind_at` 只触发一次。
- `last_fired_at` 保存**已触发过的 `remind_at` 值**（不是触发时刻），所以修改提前量不会重复提醒。
- 幂等判定用 **`last_fired_at == remind_at`**（不是 `>=`）：远端把 `remind_at` 改早时，旧的更大值不会永久压制新提醒。
- 修改或删除任务时会清空该任务的本地提醒态；修改 `remind_at` 也会重置触发记录，避免旧记录压制新提醒。
- 通知直接调用 Windows WinRT Toast，并在启动时注册 AUMID（`HKCU\Software\Classes\AppUserModelId\com.todo.windows`）；自定义 AUMID 失败回落 PowerShell AUMID。点击通知会恢复主窗口并定位到任务。
- **展示成功后才写 `last_fired_at`**；发送失败只记日志、下一轮重试，不再出现「一次失败 = 永久丢失」。
- 免打扰（`dnd_start` / `dnd_end`，支持跨天）期间不发通知，但也不丢弃：写入 `reminder_deferred`，等时段结束后合并补弹一次。
- 通知开关关闭时只更新本地触发记录，不弹系统通知。
- **服务端提醒（可选，默认开）**：见「一之二」，应用完全退出后也能由服务器补推。Windows 端收到 `payload.type=reminder` 时按 `task_id + remind_at` 与本地 `last_fired_at` 去重；本地已触发则跳过，服务端先到则写入本地标记阻止本地补发。免打扰期间的服端提醒同样写入 `reminder_deferred`。


### 本地表

```sql
task_local(task_id PRIMARY KEY, last_fired_at INTEGER, snooze_until INTEGER)
reminder_deferred(task_id, remind_at, deferred_at, PRIMARY KEY(task_id, remind_at))
dsh_seen(msg_id PRIMARY KEY, seen_at INTEGER)   -- dsh 消息去重，7 天清理
```

都不进 `op_log`、不参与同步；换设备不会带过去。

### 错过提醒补发

- 客户端每轮调度（启动、写入、同步后、每 30 秒）都会扫描投影：`remind_at <= now` 且未触发过的活跃任务会补发提醒。
- 补发窗口为 **60 分钟**；超出窗口只更新本地触发记录，不再弹通知（避免开机后一次性轰炸）。
- 客户端仍是纯本地逻辑；服务端只做「另一条腿」的补位（见「一之二」）。

## 一之二、服务端提醒推送（dsh 通道，2026-11 新增）

> 这是后来加的：用户要求「待办提醒也能推到手机」，所以服务器从「完全不介入」变成
> 「可选的第二通道」。客户端本地调度不变，两者互不依赖。
> **目标口径是「单一展示者 + 去重」而不是接受重复**：Windows 已按
> `task_id + remind_at` 与本地 `last_fired_at` 去重；Android 的设计见
> [`android-ime-dsh-channel.md`](./android-ime-dsh-channel.md)（App 为单一展示者，
> 输入法通道只提供 nudge；实现前仍可能有短暂的重复提醒）。

- **账号体系不另起一套**：提醒只认待办自己的 `users` / `memberships`。没有 dsh 账号，
  也没有第二套登录；推送设备必须先在该账号下用待办 JWT 注册。
- **数据来源**：直接读 `op_log` 里 `task` 的 `remind_at` / `status` / `__deleted` / `title`
  的 LWW 最新值（不引入第二份任务表）。
- **触发时刻** = `remind_at - TODO_SERVER_DSH_REMINDER_LEAD_S`（默认 0，准点）。
- **补发窗口** = `TODO_SERVER_DSH_REMINDER_WINDOW_S`（默认 3600 秒）：停机久了只补最近一小时。
- **只推一次**：`dsh_reminder_fires` 记 `(workspace_id, task_id, remind_at, user_id)`；
  改 `remind_at` 视为新记录，会再提醒（与客户端 `last_fired_at` 语义一致）。
- **收件人**：该工作区未移除的成员（每人一条，落到各自设备）。
- **消息形态**：`kind="notify"`、`payload.type="reminder"`、等级默认 6（悬浮+震动），
  `payload` 带 `task_id` / `workspace_id` / `remind_at`。
- **不做的事**：不读客户端本地的 `reminder_lead` / `dnd` / `snooze`（这些不进 op_log），
  所以服务端按准点（或统一提前量）提醒；免打扰还得客户端自己压一层。

## 二、标签落地口径

### 实体与关联分离

- `tag` 是独立实体：`name` / `color` 走 LWW，`__deleted` 墓碑走 LWW。
- `task` 与 `tag` 的关联走 `operation="add"` / `"remove"`，`field="__tag"`，`value="<tag_id>"`，OR-Set，add-wins。
- 禁止在 `task` 表上放 `tags` 数组列，使用 `tag` 表和 `task_tag` 关联表。

### 分类与标签的统一（2026-11-29）

- 任务分类不再是独立的第二种概念，而是标签体系里的**系统级分类**：投影 `tags` 里同时包含
  `kind="category"`（由非 smart 清单派生的分类）与 `kind="tag"`（用户附加标签）。
- 分类可多选、且每个任务**至少一个**分类；任务与分类的关联与标签一致走 `field="__tag"` OR-Set，
  指向分类 id 的关联即分类关联。
- `task.list_id` 保留为「主分类」写入（兼容旧客户端与旧数据）；投影时 `category_ids` = `__tag`
  中属于本工作区分类的项，若为空则回退 `[list_id]`；`tag_ids` 只含非分类标签。
- 标签编辑处（详情抽屉「＋ 标签」、标签管理）只能看到并操作 `kind="tag"`；分类的改名/配色/删除
  只允许在系统级（清单管理）进行，改分类名会同步体现在所有任务上。
- 侧栏保留「分类」「标签」两组：分类组即清单列表，标签组只列 `kind="tag"`。

### 预设分类与预设标签

- 每个工作区创建时铺 4 个预设分类（今天 / 工作 / 生活 / 学习）与 2 个预设标签（重要 / 本周）。
- 「工作」「生活」「学习」历史上同时是清单与标签，2026-11-29 起只保留为分类：服务端启动时
  自动把同名的旧标签合并进分类（任务关联从 `__tag tagId` 转为 `__tag listId`，旧标签写
  `__deleted=true`），并对没有分类关联的旧任务补上其 `list_id`。迁移幂等，标记记录在
  `label_migrations` 表。
- `show_in_sidebar`：仅「重要」「本周」为 `true`；分类的侧栏可见性由清单本身决定。
- 预设定义必须与 Windows `storage::seed_workspace_presets` 及前端 `presetTags()` 保持一致，禁止在多个位置重复写名称与色值字面量。
- 新建工作区的预设标签与预设清单必须在同一事务内随工作区一起写入。

### 删除与恢复

- `tag` 删除 = `__deleted=true` 墓碑，不级联删除 `task_tag` 关联 op。
- 投影时过滤指向已删除 `tag` 的关联；`tag` 恢复后关联自然重新生效。
- `remove` 操作必须携带 `tag_id` 和移除时的 HLC。

### 投影

- 任务的当前标签集合 = `OR-Set(__tag)` 状态 JOIN `tag` 实体状态，过滤 `tag.__deleted=true`；
  `kind="category"` 的项进入 `category_ids`，其余进入 `tag_ids`。
- 投影函数 `resolveTags(taskId, tagOps, tagStates)` 必须是确定性纯函数，与 op 到达顺序无关。

### 测试向量必须覆盖

- 分类与标签在同一任务上共存：`category_ids` 与 `tag_ids` 正确拆分（shared/testvectors/labels.json）。
- 旧数据兼容：只有 `list_id` 的任务按 `[list_id]` 回退分类。
- 并发 `add` 不同标签（都保留）。
- 并发 `add` / `remove` 同一标签（add-wins）。
- 标签删除与任务关联并发（关联 op 保留，投影过滤）。
- 标签恢复后历史关联重新生效。
- `remind_at` 并发修改（LWW）。
- `remind_at` 修改与任务删除并发（`deleted` 与 `remind_at` 独立裁决）。
