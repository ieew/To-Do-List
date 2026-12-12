# Windows 客户端接入服务端同步

> 权威实现：`windows/src-tauri/src/sync/`。协议本身见 [`server-protocol.md`](./server-protocol.md)，本文只描述客户端如何落地。

## 一、总体结构

```mermaid
flowchart LR
    UI[Svelte 组件 / store.svelte.ts] -->|invoke| CMD[commands.rs]
    CMD -->|append op| DB[(本地 SQLite op_log)]
    CMD -->|notify| W[sync/worker.rs]
    W --> E[sync/engine.rs]
    E -->|pending_ops| C[sync/client.rs]
    C -->|HTTP /v1| S[FastAPI 服务端]
    S -->|ops + next_seq| E
    E -->|insert_pulled_ops| DB
    E -->|projection-updated / sync-status-changed / sync-notice| UI
```

- 同步循环在 Rust 后台任务中运行，前端不直接发 HTTP。
- 领域层 `core_domain.rs` 与 IPC 类型不变；wire 转换只发生在 `sync/wire.rs`。
- 本地写入成功后通过 `Notify` 立即唤醒一次同步；正常轮询间隔取 `Settings.sync_interval`（最小 1 分钟）。

## 二、模块

| 文件 | 职责 |
| --- | --- |
| `sync/wire.rs` | `Op`（camelCase、扁平 HLC）与 wire（snake_case、嵌套 `hlc`、`source_meta`）双向映射；错误信封类型 |
| `sync/client.rs` | reqwest 客户端：register/login/refresh/logout/push/pull/members/invite/role/remove；统一 `ApiError`；`normalize_base` 容忍尾部 `/` 与 `/v1` |
| `sync/session.rs` | 账户快照（preferences `sync_account`）+ 令牌（Windows 凭据管理器，service `com.todo.windows.session`）；`TODO_SYNC_MEMORY_TOKENS=1` 时仅内存存储（测试用） |
| `sync/engine.rs` | push/pull 一轮、token 刷新、批量拆分、错误归类、HLC 校正、活动工作区兜底 |
| `sync/worker.rs` | 后台循环：Notify / 轮询间隔 / 指数退避（1→2→4…60s） |
| `sync/mod.rs` | `SyncState`、`SyncStateDto`、事件广播、通知去重 |
| `commands.rs` | 账户命令、`sync_now`、`sync_preflight`、清单/标签 CRUD、成员命令双模式 |

同步相关状态：

| 位置 | 内容 |
| --- | --- |
| `op_log.sync_state` | `pending` / `synced` / `rejected`；本地新建默认 `pending` |
| `op_log.server_seq` | 服务端确认后写入的全局序号 |
| `op_log.sync_error` | 被拒原因（`code: message`） |
| `meta.sync_cursor` | 已完整应用的 pull 游标 |
| `meta.sync_account` | `{serverUrl,userId,username,displayName}` JSON 快照 |
| `preferences.current_user_id` | 登录后等于服务端 `user_id` |
| `preferences.active_workspace_id` | 登录后切到服务端返回的工作区 |

`load_ops` 会过滤 `sync_state = 'rejected'`：被服务端拒绝的 op 保留在库中供导出，但不参与投影与历史。`load_all_ops` 包含被拒 op。

## 三、同步一轮

`engine::run_once` 先 push 后 pull，`tokio::sync::Mutex` 防重入。

### push

1. 取 `pending_ops`，每批最多 100 条，按 `created_at, rowid` 排序。
2. 发送 `POST /v1/sync/push`（顶层 `device_id` + `ops`）。
3. `accepted` / `duplicate` → 标记 `synced` 并写入 `server_seq`。
4. `rejected` → 标记 `rejected`，不自动重试；`workspace_access_revoked` / `forbidden` 生成红色提示，`hlc_too_far_ahead` 生成黄色提示。
5. 401 → 刷新 token 后重试一次；刷新失败进入 `auth_required`。
6. 413 → 批次减半重试；单条仍 413 时按 rejected 处理。
7. 整批 400/403 → 整批标记 rejected（服务端返回的 `results` 即使存在，也全部不可接受）。
8. 网络错误 / 5xx → 保留 pending，状态 `retrying`，由 worker 指数退避。

### pull

1. `GET /v1/sync/pull?since_seq=<cursor>&limit=200`，不带 `workspace_id`，一次拉取当前用户全部工作区。
2. 每页在单个 SQLite 事务内 `insert_pulled_ops` 并推进 `sync_cursor=next_seq`。
3. `server_hlc` 通过 `observe_hlc` 合并进本地 HLC（只前进，不回退）。
4. `has_more=true` 继续，单轮最多 20 页，避免长时间占用。
5. 拉取落库后修正 `active_workspace_id`：不存在则回落到投影中的第一个工作区。

## 四、账户生命周期

### 登录 / 注册

1. 调用 `/v1/auth/login` 或 `/v1/auth/register`。
2. 若本地 `sync_account` 与目标账户不同：
   - 用 `VACUUM INTO` 把整库备份到 `<data>\backups\todo-<时间戳>.sqlite3`；
   - 清空 `op_log` 与 `sync_*` meta；
   - 重置 `local_hlc` 的物理时间与计数器，保留 `node_id`。
3. 同一账户再次登录不清库，保留离线期间生成的 op 与游标。
4. 写入 `current_user_id`、`active_workspace_id`、`sync_account`，保存令牌。
5. 状态置为 `offline` 后立刻执行一次全量 pull（`since_seq=0` 或本地游标）。

`sync_preflight` 返回本地 op 总数与备份目录，设置页在有本地数据时要求二次确认。
备份路径要展示给用户；确认框的默认动作是「取消」，不是「仍然切换」。

### 登出

- 调用 `/v1/auth/logout`（失败忽略），清除凭据管理器令牌。
- 保留本地数据与 `sync_account`，状态 `signed_out`；同账户再次登录继续使用本地库。

### 令牌

- access/refresh token 只存 Windows 凭据管理器，不写 SQLite、日志或备份。
- 请求前 60 秒主动刷新；**只有** `invalid_refresh_token` 才清除登录态并提示重新登录。
- refresh token 每次刷新都会轮换，客户端必须保存新值。

### 账号态的五条硬规则（App 与桌面端同构，见设计文档 §9）

1. **清库与记住账户同事务**：换账户时把新 `sync_account` 写进清库的同一个事务。
   分两次写会留下「库已清空、`sync_account` 仍为空」的中间态，下次登录再清一遍，
   把用户换回来时重新同步的数据也一起清掉（A15）。
2. **只在服务端明确失效时清凭证**：`token_expired` / `unauthorized` 不清 refresh token；
   拿不到新 access token 时让这次请求失败并保留登录态，不要回落使用已过期的 token 去换 401（A18）。
3. **被拒的 op 只标记不删除**：`sync_state='rejected'` 的行留在 `op_log` 里，记 `sync_error`，
   提供「重试被拒操作」入口把它们放回 `pending`。只有确定不可恢复的错误（字段越界、schema 校验失败）
   才允许丢弃，并且要给用户可见的提示（A19）。
4. **登录过期必须常驻可见**：状态为 `auth_required` 时在界面常驻一条「登录已过期 · N 条修改待推送」，
   N 取真实待推送计数；不要只用一次性 Toast（A17）。
5. **过期只作废令牌、保留账号身份**：服务端判定 refresh token 失效时，把 access/refresh token
   与两个过期时间清空，但保留 `user_id`、`server_url`、`username`、`device_id`。
   整个会话删掉会让客户端判成「未登录」（`signed_out`），第 4 条的横幅就失去依据，
   用户也看不到还有多少改动没推上去。判定「是否已登录」看的是**有没有可用令牌**，
   不是会话记录在不在（App 侧即 `SessionTokens.hasCredentials`）。

## 五、事件与 DTO

| 事件 | payload | 触发 |
| --- | --- | --- |
| `sync-status-changed` | `SyncStateDto` | 每轮同步开始/结束、登录、登出、手动同步 |
| `sync-notice` | `SyncNoticeDto` | 权限拒绝、时钟偏差、登录失效、op 级错误（按 `kind:code` 去重） |
| `projection-updated` | `{ workspaceId: string \| null }` | 拉取到新 op 或被拒 op 退出投影；工作区/成员变更用 `null` |

`SyncStateDto` 字段：`status`（`signed_out` / `syncing` / `synced` / `offline` / `retrying` / `auth_required`）、`account`、`pendingCount`、`rejectedCount`、`lastSyncedAt`、`lastError`、`cursor`。

`BootstrapResponse.sync` 携带同一 DTO，窗口首帧即可显示真实状态。

## 六、清单与标签

| 操作 | 命令 | 权限（服务端规则） |
| --- | --- | --- |
| 新建清单 | `create_list` | owner |
| 改名 / 改色 / 排序 | `update_list_field` | owner、editor |
| 删除清单 | `delete_list` | owner；`*-today` 智能清单禁删 |
| 新建标签 | `create_tag` | owner |
| 改名 / 改色 / 侧栏显示 | `update_tag_field` | owner、editor |
| 删除标签 | `delete_tag` | owner |

删除清单前会先把该清单下任务的 `list_id` 迁移到当前工作区的 `*-today` 智能清单，再写 `list.__deleted`。删除标签不清理任务上的 `tag_ids`，与共享 testvector 和服务端投影一致。

## 七、成员

- 已登录：邀请 / 改角色 / 移除分别调用 `POST /v1/workspace/invite`、`PATCH /v1/workspace/role`、`POST /v1/workspace/remove`，成功后立即 pull 一次。
- 未登录：保持本地 op 行为，用于单机模式。
- 邀请参数 `account` 优先取邮箱，其次取用户名；目标账号必须已注册。
- 服务端错误直接展示中文 `message`（`account_not_found`、`last_owner`、`cannot_remove_self`、`forbidden` 等）。

## 八、错误与提示

| 错误码 | UI |
| --- | --- |
| `workspace_access_revoked` / `forbidden` | 红色提示条「权限已变更，此操作未生效」，不自动重试 |
| `hlc_too_far_ahead` | 黄色提示条「本机时间偏差较大，已按服务器时间校正」 |
| `actor_mismatch` / `unauthorized` / `token_expired` | 红色提示条，状态转 `auth_required` |
| 其他 op 级错误 | 红色提示条（按 `kind:code` 去重） |
| 网络错误 / 5xx | 标题栏「重试中」，worker 指数退避 |

## 九、验证

```powershell
# 纯逻辑单测（不链接 Tauri）
cd windows\src-tauri
cargo test --lib --no-default-features

# 真实服务端端到端（自动起临时 uvicorn）
cd windows
npm run verify:sync
```

`tests/sync_e2e.rs` 覆盖：

1. 注册后首次全量拉取（种子工作区 + 4 清单 + 5 标签）。
2. 本地建任务 → push → 第二设备 pull 可见。
3. 双端并发改标题 → LWW 取 HLC 更大者。
4. 非成员推送 → 逐 op 拒绝、红色提示、被拒 op 不进投影。

## 十、已知服务端行为

- 重新邀请已移除成员只写 `__role`，不写 `__removed=false`，因此不要依赖「重新邀请恢复访问」。
- `workspace.__deleted` 不阻止 pull/push；客户端把已删工作区视为不可见并停止写入。
- `server_hlc` 不会因客户端 push 前进，只能 `max(local, server_hlc)`。
- 被拒 op 会在本地长期保留（含 `sync_error`），可通过 SQLite 导出排查。
- 每轮 refresh 仍会全量读取 op_log 重建投影；op 数量增长后需要增量投影优化。

## 十一、复杂任务树与重演计划

### 11.1 树字段在投影里

任务树不需要新协议：父引用是 `task.parent_task_id` 的普通字段 op，服务端在投影里派生 `parent_id`、`parent_status`、`branch_enabled`、`effective_enabled`、`branch_order`、`branch_view_default`、`assignee_id`、`recurrence_run_id`、`progress_done`、`progress_total`（契约见 `shared/protocol/task_tree.schema.json`）。

- 客户端写 `parent_task_id`（绑定/解绑/移动）、`branch_enabled`（启停）、`branch_view_default`（任务默认视图）即可，服务端会即时校验自引用、跨工作区与成环。
- **不要把派生字段写回 op**：`parent_id`、`parent_status`、`effective_enabled`、`progress_*` 都是投影结果。
- `recurrence_run_id` 是保留字段：普通 push 会被 `reserved_field` 拒绝，只有执行命令能写。

### 11.2 复合命令

| 命令 | 路由 | 幂等键 |
| --- | --- | --- |
| 提升清单步骤 | `POST /v1/tasks/{id}/promote-step` | `command_id` |
| 删除任务分支 | `POST /v1/tasks/{id}/delete-branch`（`mode` = `promote` / `cascade`） | `command_id` + `expected_child_ids` |
| 模板保存 / 实例化 | `POST /v1/templates`、`POST /v1/templates/{id}/instantiate` | `command_id` + `expected_revision` |

复合命令由服务端在单事务内写完整组 op 并进入同一 `op_log`，客户端正常 pull 即可；离线时也可以自行组合普通 op（客户端本地实现），但要注意本地缺少环检测，提交后仍需服务端裁决。

### 11.3 重演计划

计划定义（`recurrence_plan`）走普通同步；**控制状态**（状态、额度、下次触发、执行版本）以 `recurrence_control` op 随 pull 下发，客户端只读。计划的增删改与暂停/恢复/手动/额度/执行方切换走 HTTP：

- `GET /v1/recurrence/plans?workspace_id=`、`POST /v1/recurrence/plans`、`PATCH ...`、`POST .../status`、`POST .../quota`、`DELETE ...`
- 手动触发：`POST .../run`（`request_id` 幂等）
- 执行方交接：`POST .../executor`（`request` → `confirm`/`abort`，仅 owner）
- 设备提交：`POST .../runs` + `X-Device-Proof`

Windows 端实现见 `windows/src-tauri/src/recurrence/`（`flow.rs` 不依赖 tauri，便于单测）与 `windows/src/components/RecurrencePanel.svelte`。

### 11.4 设备执行与本地调度

1. 本地生成 Ed25519 密钥对，私钥只留本机；用 dsh 设备注册拿 `device_id`，再 `POST /v1/devices/key` 登记公钥。
2. 需要提交轮次时：`POST /v1/devices/challenge` 取 nonce → 对 `"{device_id}:{nonce}"` 签名 → `POST /v1/devices/prove` 换 `proof_token`（10 分钟），缓存到临期再刷新。
3. 定时轮次只用服务端返回的 `next_due_ms` 构造 `trigger_key = "sched:{next_due_ms}"`；服务端会校验它等于当前调度水位，防止用旧键提前消耗额度。手动轮次用 `manual:{uuid}`。
4. 同一触发键重试返回原轮次（`created: false`），所以进程重启、网络重试都不会产生第二棵树。
5. 设备本地调度建议：前台可见时每分钟检查、后台用系统允许的周期任务兜底；只提交当前 `next_due_ms`，不补建历史触发点。
