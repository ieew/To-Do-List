# Android core-domain 与数据层规格

> 本文件是 Android 端 `core/domain` 与 `core/data` 的唯一权威。与 `conventions.md` 冲突时以 `conventions.md` 为准。
> 不描述 UI 与 HTTP；同步见 `android-sync-integration.md`，界面见 `android-ui-spec.md`。

## 一、硬约束（CI 强制）

| 编号 | 约束 | 检查方式 |
|---|---|---|
| C1 | `core/domain` 不得 import `android.*`、`androidx.*`、`retrofit2.*`、`okhttp3.*` | Gradle 模块类型为 `java-library`；Konsist 断言无禁止 import |
| C2 | `core/domain` 不得读取物理时钟：禁止 `System.currentTimeMillis()`、`System.nanoTime()`、`java.time.*`、`kotlinx.datetime.Clock` | CI 静态扫描 |
| C3 | `core/domain` 只接受和返回纯数据结构；错误用 `sealed class DomainError` | 代码评审 + 单测 |
| C4 | `feature/*` 不得直接 import `core/data/dao/*` 或 `core/network/api/*` | Konsist 规则 |
| C5 | 所有业务写操作必须经 `OpRepository.appendOps(...)`，同一 Room 事务内完成 | 单测断言事务 |
| C6 | `op_id` 全局唯一；重复 `appendOps` 必须幂等 | 单测 |

## 二、模块结构

```text
android/
├── core/
│   ├── domain/        # java-library，纯 Kotlin，无 Android 依赖
│   ├── data/          # Room + DataStore + OpRepository
│   ├── network/       # Retrofit + TokenAuthenticator
│   ├── sync/          # SyncEngine / Worker
│   ├── ai/            # AI 客户端 + 意图 schema
│   ├── reminder/      # AlarmScheduler + BootReceiver
│   └── designsystem/  # Tokens / Theme / Components
├── feature/           # tasks / detail / history / settings / ai
└── app/               # MainActivity / 导航 / Glance widget
```

依赖方向**只允许单向**：

```text
feature/*        → core/designsystem
feature/*        → core/sync | core/ai | core/reminder
feature/*        → core/data 的 Repository 接口（不依赖 DAO）
core/sync        → core/network + core/data
core/data        → core/domain
core/network     → core/domain（只用 Op 类型）
core/ai          → core/network + core/domain
core/reminder    → core/data
core/designsystem → （无）
core/domain      → （无）
```

## 三、领域类型（必须字段齐全，命名一致）

### Hlc

- 字段：`physicalMs: Long`、`counter: Long`、`nodeId: String`
- 全序：`(physicalMs, counter, nodeId)`；比较 Op 时追加 `opId`
- `next(local, nowMs, nodeId)`：`nowMs > local.physicalMs` 时 `(nowMs, 0, nodeId)`，否则 `(local.physicalMs, local.counter+1, nodeId)`
- `observe(local, remote)`：只前进不回退；公式必须与 Windows `core_domain.rs` 完全一致
- **禁止**用 `toString()`、`hashCode()` 做排序

### Op

- 字段：`opId`、`workspaceId`、`entityType`、`entityId`、`actorId`、`deviceId`、`operation`、`field`、`value`、`hlc`、`source`、`model`
- `entityType ∈ {WORKSPACE, LIST, TAG, TASK, MEMBERSHIP, USER}`
- `operation ∈ {SET, ADD, REMOVE}`
- `source ∈ {HUMAN, AI, IMPORT, SYSTEM}`
- 领域类型 camelCase；wire（snake_case + 嵌套 hlc + source_meta）只在 `core/sync/wire` 转换

### State 与合并规则

- 字段单元格：`set` 按四元组 `(physicalMs, counter, nodeId, opId)` 取最大者（LWW）
- 集合元素（`__tag`、`__subtask`）：`add` / `remove` 各自记录最大四元组，`add >= remove` 时存活（add-wins）
- 子任务字段：`__subtask:<subtaskId>:text|done|order` 走 LWW
- `applyAll(ops)` 必须先按四元组排序再逐条 apply；收敛性由排序保证
- **禁止**为任何字段新增第三种合并方式（取最小值、取并集等）

### Projection

字段与 `server-protocol.md` 9.3 完全一致：`lists[]`、`tags[]`、`members[]`、`tasks[]`。
`tasks[].tagIds` 直接输出 OR-Set 存活元素，**不按** `tag.__deleted` 过滤（UI 结合 `tags` 列表隐藏）。
`Projection.build` 是确定性纯函数：任意 op 顺序 → 相同投影。

### Timeline

`buildTimeline(ops, workspaceId, taskId?, beforeSeq?, limit, nowMs)`：`nowMs` 由调用方传入。排序：`atMs` 降序，同毫秒按 `opId` 降序。`undone` 判定：存在更高四元组的 `task.__undo_of = opId`。

## 四、Room Schema（必须字段齐全）

### `op_log`

主键 `rowId` 自增；唯一索引 `op_id`；索引 `(sync_state, created_at)`、`(workspace_id, server_seq)`、`(entity_type, entity_id, physical_ms, counter, node_id, op_id)`。

字段：`op_id`、`workspace_id`、`entity_type`、`entity_id`、`actor_id`、`device_id`、`operation`、`field`、`value_json`、`physical_ms`、`counter`、`node_id`、`source`、`model`、`created_at`、`sync_state`、`server_seq`、`sync_error`。

- `sync_state ∈ {pending, synced, rejected}`
- `load_ops`（参与投影）过滤 `rejected`；`load_all_ops`（导出/排查）包含全部
- **禁止**另建 `pending_ops` 表；pending 即 `sync_state='pending'`
- **禁止**物理删除 `op_log` 行；删除实体写 `__deleted=true` 墓碑 op

### 其它表

| 表 | 主键 | 用途 |
|---|---|---|
| `meta` | `key` | `sync_cursor`、`sync_account`、`local_hlc`、`device_id` |
| `preferences` | `key` | `active_workspace_id`、`theme` |
| `local_prefs` | `key` | 便利贴布局、`current_user_id` |
| `task_local` | `task_id` | `last_fired_at`、`snooze_until`（提醒本地态） |

### 迁移

- Room `version` 从 1 开始；每次 schema 变更必须写 `Migration` 并附迁移测试
- `exportSchema = true`，schema JSON 入版本库，CI 校验无 diff

## 五、OpRepository 事务语义

`OpRepository` 是 `core/data` 唯一写入口，接口至少包含：

- `appendOp(workspaceId, build: (Hlc) -> Op): Op`
- `appendOps(workspaceId, build: (Hlc) -> List<Op>): List<Op>`
- `observeProjection(workspaceId): Flow<WorkspaceProjection>`
- `loadAllOps()` / `loadPendingOps(limit)` / `markSynced` / `markRejected` / `observeHlc(remote)`
- `importOps(ops): ImportResult`（走 appendOps，source=import，重复 op_id 跳过）

`appendOps` 的原子性（最容易被写错）：

1. 开启 Room `@Transaction`
2. 读 `meta.local_hlc`
3. 调用方基于当前 HLC 构建 op；如需多条，调用方负责逐条推进（`HlcClock.next`）
4. 逐条写 `op_log`，`sync_state='pending'`，`server_seq=null`
5. 写回 `meta.local_hlc`
6. 提交事务
7. **事务外**：`SyncNotifier.requestSync()` + `ProjectionCache.invalidate(workspaceId)`

**禁止**：
- 事务内调用网络或同步
- 事务内 emit StateFlow
- UI 层自己推进 HLC 或生成 op_id 后绕过 appendOps
- 「先写业务表再写 op_log」两步走：**没有业务表，只有 op_log**

## 六、三端一致性门禁

- Kotlin 读 `shared/testvectors/*.json`，放在 `core/domain/src/test/resources/testvectors/`，用 Gradle `Copy` 任务从仓库根同步，**禁止手抄**
- 测试断言 `State.applyAll(ops).projection(workspaceId)` 与 `expect.projection` 一致
- 必须覆盖：`lww.json`、`orset_add_wins.json`、`subtask_fields.json`、`tag_association.json`、`restore.json`
- Property-based（kotest-property）断言：收敛性、幂等性、平局确定性

CI 静态门禁：

| 门禁 | 实现 |
|---|---|
| `core/domain` 无 Android 依赖 | Gradle `java-library` + Konsist |
| `core/domain` 无物理时钟 | CI grep 禁止符号 |
| `feature` 不依赖 DAO | Konsist |
| testvectors 无手抄 | 校验测试资源与仓库根哈希一致 |

## 七、常见 bug 对照表

| # | 错误写法 | 正确做法 | 后果 |
|---|---|---|---|
| 1 | 用 `updatedAt` 或 `rowId` 做 LWW | 只用四元组 | 三端分叉 |
| 2 | domain 里 `System.currentTimeMillis()` | physicalMs 由 OpRepository 传入 | CI 失败 |
| 3 | 把业务表当真相 | op_log 是唯一真相 | 历史撤销失效 |
| 4 | 另建 `pending_ops` 表 | `sync_state='pending'` 即 pending | 双写不一致 |
| 5 | appendOps 分两步写 | 单事务 | 崩溃后分叉 |
| 6 | `Op` 直接序列化成 wire | Op 与 wire 分离 | 字段命名错乱 |
| 7 | OR-Set 用「最后操作」裁决 | add/remove 各自最大四元组，add-wins | 并发结果错误 |
| 8 | `applyAll` 不排序 | 先按四元组排序 | 非确定性 |
| 9 | 用 `HashMap` 做集合元素 | 有序结构 + 四元组比较 | 平局不确定 |
| 10 | `load_ops` 不过滤 rejected | 投影过滤，导出包含全部 | 被拒 op 混入 UI |
