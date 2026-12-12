# 服务端通信协议（v1）

> 状态：待确认（确认后据此实现 `server/`）
> 权威约束：[`docs/conventions.md`](./conventions.md)。若本文件与 `conventions.md` 冲突，以 `conventions.md` 为准并先提出修订。
> 关联文档：[`plans/todo-app-plan.md`](../plans/todo-app-plan.md) 第 2/4 节、[`docs/collaboration-model.md`](./collaboration-model.md)、[`docs/subtask-model.md`](./subtask-model.md)、[`docs/reminder-and-tag-model.md`](./reminder-and-tag-model.md)、[`docs/ai-local-integration.md`](./ai-local-integration.md)。

## 一、范围与版本

- 本协议只描述 **客户端 ⇄ 服务端** 的 HTTP 接口与数据格式，不描述客户端本地 IPC。
- 服务端不感知 AI：`source` 与 `source_meta` 只做审计，**不参与裁决**，服务端不得据 `source="ai"` 放宽或收紧权限。
- 版本：路径前缀 `/v1`；`GET /v1/health` 返回 `protocol_version = "1.0"`。
- 破坏性变更必须开 `/v2`，禁止在同版本内改字段语义。
- 业务同步只有**轮询**（`/v1/sync/*`），不提供 WebSocket。另有一条与业务无关的旁路推送通道 `/v1/dsh/*`（MQTT nudge + HTTP pull，服务手机输入法里的 dsh-kit），见第十五节；它不读写 `op_log`，也不参与投影。**例外**：`/v1/sync/push` 接受 op 后会在 dsh 通道上广播 `{"t":"sync","seq":N,"ws":[...]}` 信号（不落库），客户端收到后立即 pull，用来把多端同步从「分钟级」拉到「秒级」。

## 二、传输约定

### 2.1 基础

| 项目 | 约定 |
| --- | --- |
| Base URL | 客户端设置项 `server_url`，默认 `http://127.0.0.1:8000`，接口路径统一追加 `/v1/...` |
| 编码 | 请求与响应均为 UTF-8 JSON（`application/json`），备份导出为 `application/zip` |
| 鉴权 | `Authorization: Bearer <access_token>`（除 `register` / `login` / `refresh` / `health` 外全部必填） |
| 字段命名 | 英文 `snake_case`（见 `conventions.md` 第五节） |
| 时间 | 业务时间字段（`start_at` / `due_at` / `remind_at` / `__created`）用 **RFC 3339 带时区偏移**字符串；`at_ms` / `received_at` 等协议元数据用 Unix 毫秒（UTC） |
| 批量上限 | 单次 `push` 最多 500 条 op；请求体上限 1 MiB（超出 `413 payload_too_large`） |
| 分页上限 | `pull` / `timeline` 的 `limit` 取 1–1000，缺省 200/100 |

### 2.2 鉴权头

```
Authorization: Bearer eyJhbGciOiJIUzI1NiIs...
```

访问令牌有效期 30 分钟（可配置）。访问令牌过期返回 `401 token_expired`，客户端应先用刷新令牌换新，再重放请求；刷新令牌有效期 30 天，**每次刷新都会轮换**，旧令牌立即失效，重复使用旧刷新令牌视为泄露并按令牌族整体吊销。

### 2.3 统一错误信封

```json
{
  "error": {
    "code": "workspace_access_revoked",
    "message": "权限已变更，此操作未生效",
    "retryable": false,
    "details": null,
    "server_hlc": { "physical_ms": 1762528000000, "counter": 7, "node_id": "srv" }
  }
}
```

- `code`：英文稳定标识，客户端按 `code` 分支，禁止解析 `message`。
- `message`：中文可读文案，可直接展示。
- `retryable`：`true` 表示客户端可重试（网络、429、5xx、`token_expired`）；`false` 表示业务终态，不得自动重试。
- `details`：可选，字段级错误数组 `[{ "field": "ops[3].value", "reason": "..." }]`。
- `server_hlc`：仅时钟与权限类错误携带，用于客户端校正本地 HLC 与展示「已按服务器时间校正」。

### 2.4 通用状态码

| HTTP | 含义 |
| --- | --- |
| 200 / 201 / 204 | 成功 |
| 400 | 请求体或 op 信封不合法（整批未写入） |
| 401 | 未认证 / 令牌过期 / 凭据错误 |
| 403 | 已认证但无权限（含 `workspace_access_revoked`） |
| 404 | 资源不存在 |
| 409 | 状态冲突（重名、最后一个所有者等） |
| 413 | 请求体过大 |
| 429 | 限流（响应带 `Retry-After` 秒数） |
| 500 | 服务端内部错误（可重试） |
| 501 | 协议已定义但本期未实现 |

## 三、op 信封

### 3.1 线上格式（wire）

op 是同步的**唯一载体**，与服务端存储一一对应。字段与 [`plans/todo-app-plan.md`](../plans/todo-app-plan.md) 2.1 一致，命名改为 `snake_case`。

```json
{
  "op_id": "6f1c2f0e-8f0f-4b47-9a1f-2d3f2b4c5d6e",
  "workspace_id": "ws-1a2b3c4d",
  "entity_type": "task",
  "entity_id": "task-9f8e7d6c",
  "actor_id": "u-1a2b3c4d",
  "device_id": "win-7f3a1c2d",
  "operation": "set",
  "field": "title",
  "value": "买牛奶",
  "hlc": {
    "physical_ms": 1762528000000,
    "counter": 3,
    "node_id": "win-7f3a1c2d"
  },
  "source": "human",
  "source_meta": { "model": null, "prompt_hash": null }
}
```

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `op_id` | string(1–64) | 是 | 全局唯一。重复投递按幂等处理，不报错 |
| `workspace_id` | string(1–64) | 是 | 隔离键；必须是已存在且调用者为其成员的工作区 |
| `entity_type` | enum | 是 | `workspace` / `list` / `tag` / `task` / `membership` / `user` |
| `entity_id` | string(1–128) | 是 | 实体 id；`membership` 为 `<workspace_id>:<user_id>` |
| `actor_id` | string(1–64) | 是 | 必须等于访问令牌的 `user_id`，否则 `403 actor_mismatch` |
| `device_id` | string(1–64) | 是 | 设备标识，仅审计与排障 |
| `operation` | enum | 是 | `set` / `add` / `remove` |
| `field` | string(1–128) | 是 | 字段名，见第五节值域表 |
| `value` | JSON | 是 | 字段值；`add` / `remove` 时为集合元素 id 字符串 |
| `hlc` | object | 是 | `{physical_ms:int64, counter:uint64, node_id:string(1–64)}` |
| `source` | enum | 是 | `human` / `ai` / `import` / `system`（`system` 保留给服务端种子与系统生成） |
| `source_meta` | object | 否 | `{model: string|null, prompt_hash: string|null}`，仅审计 |

### 3.2 裁决顺序（全序）

字段单元格与集合元素均由以下四元组比较，**全序且确定性**：

```
(hlc.physical_ms, hlc.counter, hlc.node_id, op_id)
```

- 字段：`set` 取四元组最大的 op（LWW）。
- 集合：`add` / `remove` 分别记录各自最大四元组；`add` 的四元组 ≥ `remove` 的四元组时元素存活（add-wins）。
- 子任务字段复用 `__subtask:<subtask_id>:<field>` 命名，不引入新合并逻辑。

### 3.3 与 Windows 端 `Op` 结构的映射

Windows 的 `Op`（`windows/src-tauri/src/core_domain.rs`）是 IPC 内部类型：HLC 扁平、整体 `camelCase`、没有 `source_meta`。同步层负责双向映射，**不修改客户端领域结构**：

| Windows `Op` 字段 | wire 字段 |
| --- | --- |
| `op_id` | `op_id` |
| `workspace_id` | `workspace_id` |
| `entity_type` | `entity_type` |
| `entity_id` | `entity_id` |
| `actor_id` | `actor_id` |
| `device_id` | `device_id` |
| `operation` | `operation` |
| `field` | `field` |
| `value` | `value` |
| `physical_ms` | `hlc.physical_ms` |
| `counter` | `hlc.counter` |
| `node_id` | `hlc.node_id` |
| `source` | `source` |
| `model` | `source_meta.model` |
| — | `source_meta.prompt_hash`（客户端无此概念，固定 `null`） |
| — | `seq`（仅服务端返回，见 4.2） |

JSON 键名从 `camelCase` 改为 `snake_case`；值不做任何改写。

### 3.4 服务端返回的 op（pull 用）

在 wire 信封基础上追加两个只读字段：

```json
{
  "...": "同 3.1",
  "seq": 132,
  "received_at": 1762528012345
}
```

- `seq`：服务端分配的全局单调递增交付序号（`int64`）。**只表达交付顺序**，因果与冲突一律由 HLC 决定。
- `received_at`：服务端落库时间（Unix 毫秒），仅排障用。

## 四、鉴权接口

### 4.1 `POST /v1/auth/register`

注册并**在同一事务内**由服务端写入默认工作区与预设数据（与 Windows `storage::seed_if_empty` 完全等价）：

- `workspace.<ws_id>.__created` / `name`
- `membership.<ws_id>:<user_id>.__role = owner`
- `user.<user_id>.name` / `initial` / `color` / `email`
- 4 个清单：`<ws_id>-today` / `-work` / `-life` / `-study`
- 5 个标签：`<ws_id>-tag-work` / `-life` / `-study` / `-important` / `-week`
- 以上 op 的 `actor_id = user_id`、`node_id = "srv"`、`source = "system"`

请求：

```json
{
  "username": "alice",
  "password": "correct horse battery",
  "email": "alice@example.com",
  "display_name": "爱丽丝",
  "device_id": "win-7f3a1c2d",
  "workspace_name": "我的空间"
}
```

| 字段 | 规则 |
| --- | --- |
| `username` | 3–32 字符，`[A-Za-z0-9_-]`，大小写不敏感唯一 |
| `password` | 8–128 字符 |
| `email` | 可选；填写时必须合法且大小写不敏感唯一；空字符串视为未填 |
| `display_name` | 可选，1–24 字符，缺省取 `username` |
| `device_id` | 可选，1–64 字符；用于绑定刷新令牌 |
| `workspace_name` | 可选，`trim` 后 1–24 字符，缺省「我的空间」 |
| `invite_code` | 可选；服务端已有用户时必须填写有效邀请码；空库首个注册者免码并成为管理员 |

**邀请制**：`users` 非空后，注册必须在同一事务内消费一个一次性邀请码（长期码无过期，短期码 6 小时）。
码按 `strip().upper()` 归一后匹配，明文存库（管理员需要能再次查看）。空库首个注册者免码、
直接成为管理员；启动时若无任何管理员，按 `TODO_SERVER_BOOTSTRAP_ADMIN` 指定用户名提升，
未配置则提升最早注册的用户。

响应 `201`：

```json
{
  "user": {
    "user_id": "u-1a2b3c4d",
    "username": "alice",
    "display_name": "爱丽丝",
    "email": "alice@example.com",
    "created_at": "2026-11-09T10:00:00+08:00"
  },
  "default_workspace_id": "ws-1a2b3c4d",
  "tokens": {
    "token_type": "Bearer",
    "access_token": "...",
    "access_expires_at": 1762530000000,
    "refresh_token": "...",
    "refresh_expires_at": 1765122000000
  }
}
```

错误：`409 username_taken` / `409 email_taken` / `400 invalid_username` / `400 weak_password` /
`400 invalid_email` / `400 invite_required` / `403 invalid_invite_code` / `403 invite_expired` /
`409 invite_already_used`。

### 4.2 `POST /v1/auth/login`

请求 `{ "username": "alice", "password": "...", "device_id": "win-7f3a1c2d" }`。

响应 `200`：

```json
{
  "user": { "user_id": "u-1a2b3c4d", "username": "alice", "display_name": "爱丽丝", "email": "alice@example.com", "created_at": "..." },
  "workspaces": [
    { "workspace_id": "ws-1a2b3c4d", "name": "我的空间", "role": "owner" }
  ],
  "tokens": { "token_type": "Bearer", "access_token": "...", "access_expires_at": 0, "refresh_token": "...", "refresh_expires_at": 0 }
}
```

错误：`401 invalid_credentials`（用户名不存在与密码错误不区分）。

### 4.3 `POST /v1/auth/refresh`

请求 `{ "refresh_token": "...", "device_id": "win-7f3a1c2d" }` → 响应 `200` `{ "tokens": { ... } }`（轮换后的新令牌对）。

错误：`401 invalid_refresh_token`（不存在、已吊销、已过期、重复使用）。

客户端处理约束（A18）：

- **只有** `invalid_refresh_token` 才表示「这个 refresh token 不能再用」，此时可以清除本地登录态并要求重新登录。
- `token_expired` 表示 access token 过期（`retryable=true`），`unauthorized` 是通用 401 —— 两者都**不得**据此删除 refresh token。
  旧客户端把任意 401 当成登录失效并清空凭证，一次网关误判或网络抖动就会让用户重输密码，
  并连带丢掉了尚未推送的本地修改。
- 调用方在 refresh 返回网络错误 / 5xx / 未知错误时必须保留凭证，退避后重试。

### 4.4 `POST /v1/auth/logout`

请求 `{ "refresh_token": "..." }` → `204`。幂等：未知令牌同样返回 204。

### 4.5 `GET /v1/auth/me`

响应 `200` `{ "user": { ... } }`。

### 4.6 `GET /v1/workspaces`

响应 `200`：

```json
{
  "workspaces": [
    { "workspace_id": "ws-1a2b3c4d", "name": "我的空间", "role": "owner", "member_count": 1, "created_at": "2026-11-09T10:00:00+08:00" }
  ]
}
```

排序：按 `name` 升序。`role` 为调用者在该工作区的当前角色（不返回已移除的成员关系）。

### 4.7 `GET /v1/auth/capabilities`

返回调用者自身的能力标记：`{"user_id","username","is_admin","disabled"}`。
管理员身份**不放进 JWT**：每次请求都查 `users`，降权/禁用即时生效，不需要等 access token 过期。
`disabled=true` 的账号登录与携带旧 token 的请求都会得到 `403 account_disabled`。

### 4.8 `GET /v1/auth/sessions` / `DELETE /v1/auth/sessions/{family_id}`

按刷新令牌家族（= 一次登录/一台设备）聚合的会话列表：

```json
{"sessions":[{"family_id":"rt-…","device_id":"web-…","created_at":"…","last_used_at":"…","expires_at":"…","active":true}]}
```

`DELETE` 撤销整个家族（该设备的所有刷新令牌立即失效，已签发的 access token 最长 30 分钟后过期）。
未知家族返回 `404 session_not_found`。

## 五、同步接口

### 5.1 `POST /v1/sync/push`

请求：

```json
{
  "device_id": "win-7f3a1c2d",
  "ops": [ { "...": "wire 信封，见 3.1" } ]
}
```

#### 5.1.1 处理流程（逐条，按数组顺序）

1. **信封校验**：结构、必填、类型、长度、枚举、体积。任一条不合格 → 整请求 `400 invalid_op_envelope`，**不写入任何 op**。
2. **幂等**：`op_id` 已存在 → `status = "duplicate"`，返回原 `seq`，不写入。
3. **身份**：`actor_id` ≠ 令牌 `user_id` → `rejected / actor_mismatch`。
4. **时钟**：`hlc.physical_ms > server_now + 300_000`（5 分钟）→ `rejected / hlc_too_far_ahead`（带 `server_hlc`）；`physical_ms < 0` → `rejected / invalid_value`。允许历史时间（不做过去方向拒绝）。
5. **工作区与绑定**：`workspace_id` 必须存在；实体首次出现必须绑定到该工作区且首条 op 必须是 `__created`（`membership` 首条必须是 `__role`；`user` 为全局实体，豁免绑定，见 6.3）；已绑定实体不得换工作区。
6. **字段与值域**：见第六节；未知字段 → `rejected / unknown_field`。
7. **授权**：按 op 的 HLC 时刻调用者在该工作区的角色判定（见第八节）→ `rejected / workspace_access_revoked`（无成员关系或被移除）或 `rejected / forbidden`（角色不足）。
8. **写入**：分配 `seq`、落 `op_log`、更新 `entities` / `memberships` 缓存。

#### 5.1.2 响应

部分成功同样返回 `200`：

```json
{
  "server_hlc": { "physical_ms": 1762528100000, "counter": 2, "node_id": "srv" },
  "server_seq": 132,
  "results": [
    { "op_id": "a1...", "status": "accepted", "seq": 131 },
    { "op_id": "a2...", "status": "duplicate", "seq": 120 },
    {
      "op_id": "a3...",
      "status": "rejected",
      "error": {
        "code": "workspace_access_revoked",
        "message": "权限已变更，此操作未生效",
        "retryable": false,
        "server_hlc": { "physical_ms": 1762528100000, "counter": 2, "node_id": "srv" }
      }
    }
  ]
}
```

- `status ∈ {accepted, duplicate, rejected}`，与请求 `ops` 一一对应、顺序一致。
- 若**全部** op 都因权限被拒且无一条 accepted/duplicate → 返回 `403`，响应体为「错误信封 + `results`」的组合：顶层 `error` 取首个拒绝码（通常 `workspace_access_revoked`），`results` 仍逐条列出（`collaboration-model.md` 第四节的 403 口径）。
- 客户端必须把 `rejected` 标记为终态 `REJECTED`：保留在本地供导出、不自动重试、UI 提示权限已变更。
- `server_hlc` 用于客户端校正本地 HLC：`local_hlc.physical_ms = max(local_hlc.physical_ms, server_hlc.physical_ms)`，`counter` 按 HLC 规则推进。

### 5.2 `GET /v1/sync/pull`

查询参数：

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| `workspace_id` | 否 | 指定工作区；缺省返回调用者全部工作区的 op |
| `since_seq` | 否 | 游标，缺省 0；返回 `seq > since_seq` 的 op |
| `limit` | 否 | 1–1000，缺省 200 |

响应 `200`：

```json
{
  "ops": [ { "...": "wire 信封 + seq + received_at，按 seq 升序" } ],
  "next_seq": 132,
  "has_more": false,
  "server_seq": 132,
  "server_hlc": { "physical_ms": 1762528100000, "counter": 2, "node_id": "srv" }
}
```

- `next_seq`：已返回的最后一条 `seq`；无数据时等于请求的 `since_seq`。客户端只能持久化已完整应用的 `next_seq`。
- `has_more = true` 时客户端应立即继续拉取，直到 `false` 或达到本轮时间预算。
- 一次 `pull` 可能返回多于 `limit` 条（同一工作区收尾补齐），客户端不得假设精确条数。
- 非成员访问指定工作区 → `403 workspace_access_revoked`；工作区不存在 → `404 workspace_not_found`。
- 权限变更 op（`membership.*`）与业务 op 走同一管道、同一游标交付；客户端据本地投影刷新成员列表。
- `groups`（可选数组）：本页涉及的**原子组**边界。一次复合命令（步骤提升、删除分支、模板实例化、重演轮次）写入的 op 在 `op_log` 里是连续 `seq` 区间，组内 op 必须整组安装：

  ```json
  "groups": [
    { "group_id": "promote-step:cmd-1", "workspace_id": "ws-1", "kind": "task_tree",
      "start_seq": 41, "end_seq": 48, "op_count": 8 }
  ]
  ```

  旧客户端可忽略该字段（服务端仍逐条返回）；v2 客户端应在同一本地事务里安装整组、再推进游标。服务端在页尾落在组中间时会**自动补齐整组**（单组硬上限 10000 条，超出返回 `409 atomic_group_too_large`），并按实际最后序号重算 `has_more`，因此一次响应可能明显多于 `limit`。

### 5.3 同步时序

```mermaid
sequenceDiagram
    participant C as 客户端同步循环
    participant S as 服务端 API
    participant W as Writer Worker
    C->>S: POST /v1/sync/push（pending_ops）
    S->>W: 逐条校验 + 事务写入
    W-->>S: accepted/duplicate/rejected + server_hlc
    S-->>C: results
    C->>C: REJECTED 终态；成功项出队
    C->>S: GET /v1/sync/pull?since_seq=N
    S-->>C: ops + next_seq + has_more
    C->>C: reducer 合并 → projection-updated
```

### 5.4 时钟漂移

- 服务端阈值：`physical_ms` 超前服务端时间 5 分钟以上拒绝，错误码 `hlc_too_far_ahead`，携带 `server_hlc`。
- 客户端收到 `server_hlc` 后按 `conventions.md` 的 HLC 规则推进本地时钟，不改写已生成的 op。
- 历史方向（`physical_ms` 远小于服务端时间）**不拒绝**：离线设备补传旧 op 是正常场景。

## 六、字段与值域

### 6.1 实体字段全集

| `entity_type` | 允许的 `field` | `operation` |
| --- | --- | --- |
| `workspace` | `__created` `name` `__deleted` | `set` |
| `list` | `__created` `workspace_id` `name` `color` `order` `__deleted` | `set` |
| `tag` | `__created` `workspace_id` `name` `bg` `fg` `show_in_sidebar` `__deleted` | `set` |
| `task` | `__created` `__deleted` `title` `notes` `start_at` `due_at` `remind_at` `priority` `status` `list_id` `order` `__undo_of` `parent_task_id` `branch_enabled` `branch_order` `branch_view_default` `assignee_id` `recurrence_run_id` | `set` |
| `task` | `__tag`（值 = `tag_id`） | `add` / `remove` |
| `task` | `__subtask`（值 = `subtask_id`） | `add` / `remove` |
| `task` | `__subtask:<subtask_id>:text` / `:done` / `:order` | `set` |
| `task_template` | `__created` `__deleted` `workspace_id` `name` `definition` `revision` | `set` |
| `recurrence_plan` | `__created` `__deleted` `workspace_id` `name` `source_kind` `source_id` `list_id` `mount_task_id` `trigger` `cron` `timezone` `count_limit` `until_at` `skip_if_running` `definition` `executor_kind` `executor_id` `revision` | `set` |
| `recurrence_control` | `workspace_id` `status` `status_reason` `executor_kind` `executor_id` `executor_epoch` `config_revision` `next_due_ms` `count_used` `__deleted` | `set` |
| `recurrence_run` | `__created` `plan_id` `trigger_kind` `trigger_key` `scheduled_at_ms` `source_revision` `root_task_id` `status` `submitted_at` | `set` |
| `membership` | `__role` `__removed` | `set` |
| `user` | `name` `initial` `color` `email` | `set` |

`workspace_id` 字段（list/tag）是冗余索引字段，值必须等于 op 的 `workspace_id`，否则 `rejected / invalid_value`。

### 6.2 值域

| 字段 | 值域 |
| --- | --- |
| `__created` | RFC 3339 字符串 |
| `workspace.name` / `list.name` / `tag.name` / `user.name` | 字符串，`trim` 后 1–24（workspace）/ 1–60（list、tag、user）字符 |
| `task.title` | 字符串，`trim` 后 1–500 字符 |
| `task.notes` | 字符串，0–20000 字符 |
| `start_at` / `due_at` / `remind_at` | RFC 3339 字符串或 `null` |
| `priority` | `high` / `mid` / `low` |
| `status` | `todo` / `done` |
| `list_id` | 字符串 ≤64；`add`/`set` 时目标清单必须已存在于同一工作区（`rejected / unknown_list`） |
| `order` / `__subtask:<id>:order` | 有限数字，绝对值 ≤ 1e9 |
| `color` / `bg` / `fg` | 字符串 ≤32（`#RRGGBB` 或 `transparent`） |
| `show_in_sidebar` / `__deleted` / `__removed` / `__subtask:<id>:done` | 布尔 |
| `__tag` / `__subtask` 元素值 | 字符串 ≤64；未知标签/子任务不拒绝，投影自然过滤 |
| `__subtask:<id>:text` | 字符串 0–2000 字符 |
| `__undo_of` | 字符串 ≤64（目标 `op_id`，仅审计撤销关系） |
| `parent_task_id` | 同工作区任务 ID 或 `null`；跨工作区、自引用、成环即时拒绝 |
| `branch_enabled` | 布尔，缺省 `true`（旧数据不补写 op） |
| `branch_order` / `branch_view_default` | 有限数字 / `list`、`graph` 或 `null` |
| `assignee_id` / `recurrence_run_id` | 1–64 字符 ID 或 `null`；`recurrence_run_id` 只允许执行命令写入 |
| `task_template.definition` | JSON 对象（模板定义，≤64000 字符）；`revision` 为递增修订号 |
| `recurrence_plan.cron` / `timezone` | 五段式 Cron 字符串 / IANA 时区名 |
| `recurrence_plan.count_limit` / `until_at` | 正整数或 `null` / RFC 3339 或 `null` |
| `recurrence_plan.source_kind` / `trigger` / `executor_kind` | `template`、`snapshot`、`inline` / `manual`、`cron` / `server`、`device` |
| `recurrence_control.status` | `active` / `pause_requested` / `paused` / `exhausted` / `blocked` / `transferring` |
| `membership.__role` | `owner` / `editor` / `viewer` |
| `user.initial` | 1–2 字符 |
| `user.email` | ≤254 字符；可空字符串 |

`entity_type` / `operation` / `source` 的枚举值在信封校验阶段判定，非法值整请求 `400 invalid_op_envelope`；字段不在表内 → 逐 op `unknown_field`；`operation` 与字段不匹配（如对 `__tag` 用 `set`）→ 逐 op `invalid_operation`。

### 6.3 实体与工作区绑定

- `workspace`：`entity_id` 必须等于 `workspace_id`；首条 op 必须是 `__created`。
- `membership`：`entity_id` 必须是 `<workspace_id>:<user_id>`；首条 op 必须是 `__role`。
- `list` / `tag` / `task`：首次出现必须绑定到 op 的 `workspace_id`，且首条 op 必须是 `__created`；此后同一实体不得出现在其他工作区（`rejected / entity_workspace_mismatch`）。
- `user`：全局实体，不做工作区绑定；`user.<id>.*` 的 op 随投递它的 `workspace_id` 交付，重复内容由 LWW 收敛。
- `task_template` / `recurrence_plan`：首次出现必须绑定到 op 的 `workspace_id`，首条 op 必须是 `__created`。
- `recurrence_control` / `recurrence_run`：**保留实体**，普通 push、重登恢复与导入一律 `rejected / reserved_field`；只能由服务端执行命令生成（`source = system`、`node_id = srv`），随普通 pull 下发给客户端。

## 七、工作区与成员接口

写接口本质是**服务端代为生成 op**（`node_id = "srv"`、`source = "human"`、`actor_id = 调用者`），与客户端推送的 op 走同一条 `op_log` 管道，因此离线端重连后能拉到权限变更。

### 7.1 `GET /v1/workspace/members?workspace_id=`

响应 `200`（任意成员可读）：

```json
{
  "workspace_id": "ws-1a2b3c4d",
  "members": [
    { "user_id": "u-1a2b3c4d", "username": "alice", "display_name": "爱丽丝", "name": "爱丽丝", "initial": "爱", "color": "#3B82F6", "email": "alice@example.com", "role": "owner", "joined_at": "2026-11-09T10:00:00+08:00" }
  ]
}
```

排序：`owner` → `editor` → `viewer`，同角色按加入时间升序。

### 7.2 `POST /v1/workspace/invite`

仅 `owner`。请求：

```json
{ "workspace_id": "ws-1a2b3c4d", "account": "bob@example.com", "role": "editor" }
```

- `account`：用户名或邮箱，大小写不敏感；被邀请者必须已注册（`404 account_not_found`）。
- 同一事务内生成：目标用户的 `user.name/initial/color/email` op（若工作区内尚无其资料）+ `membership.__role` op。
- 响应 `200` `{ "user_id": "u-...", "role": "editor" }`。
- 已经是成员：仅更新角色（等价于 7.3），不重复写 user 资料。

### 7.3 `PATCH /v1/workspace/role`

仅 `owner`。请求 `{ "workspace_id": "...", "user_id": "...", "role": "viewer" }` → `200` `{ "user_id": "...", "role": "viewer" }`。

- `409 last_owner`：会把最后一个 `owner` 降级时拒绝。
- `404 member_not_found`。

### 7.4 `POST /v1/workspace/remove`

仅 `owner`。请求 `{ "workspace_id": "...", "user_id": "..." }` → `204`（写 `membership.__removed = true`）。

- `409 last_owner`：不能移除最后一个 `owner`。
- `409 cannot_remove_self`。

### 7.5 工作区的创建 / 重命名 / 删除

不在本协议提供独立接口：工作区由客户端通过普通 op 创建（`workspace.__created` + `membership.__role` + 预设清单/标签，见 `plans/workspace-presets-and-lifecycle.md` 3.3），重命名写 `workspace.name`，删除写 `workspace.__deleted = true` 墓碑，全部经 `/v1/sync/push`。

## 八、授权矩阵

### 8.1 判定入口

服务端 Writer Worker 在追加每条 op 前，按以下顺序判定（与 `collaboration-model.md` 第三节一致）：

1. 由实体绑定反查 `workspace_id`，必须与 op 的 `workspace_id` 一致；
2. 取该 op 的 HLC 时刻（含 `op_id` 平局）该 `user_id` 的成员角色；
3. 按矩阵判定字段写入是否允许。

「HLC 时刻的角色」= 在 `(physical_ms, counter, node_id, op_id) ≤ op 的四元组` 范围内，取该成员最新 `__role` 与最新 `__removed`；`__removed` 晚于或等于 `__role` 时视为已移除。

### 8.2 矩阵

| 实体 / 字段 | owner | editor | viewer |
| --- | --- | --- | --- |
| `task.*`（含 `__tag`、`__subtask`、`__undo_of`、`__deleted`） | ✓ | ✓ | ✗ |
| `list.name` / `list.color` / `list.order` | ✓ | ✓ | ✗ |
| `list.__created` / `list.workspace_id` / `list.__deleted` | ✓ | ✗ | ✗ |
| `tag.name` / `tag.bg` / `tag.fg` / `tag.show_in_sidebar` | ✓ | ✓ | ✗ |
| `tag.__created` / `tag.workspace_id` / `tag.__deleted` | ✓ | ✗ | ✗ |
| `workspace.name` / `workspace.__deleted` | ✓ | ✗ | ✗ |
| `membership.*` | ✓ | ✗ | ✗ |
| `user.*` 目标为自己 | ✓ | ✓ | ✓ |
| `user.*` 目标为其他成员 | ✓ | ✗ | ✗ |

- `viewer` 的任何写 op 都返回 `rejected / forbidden`。
- 无成员关系或已移除 → `rejected / workspace_access_revoked`（终态，客户端不得自动重试）。
- 客户端 UI 的按钮隐藏只是体验优化，不是安全边界。
- 读接口只按成员关系过滤，不做写权限判断。

## 九、历史接口

历史与恢复都在服务端复用与客户端同构的 reducer（见 `server-design.md` 第八节），保证 `timeline` / `snapshot` 与客户端投影一致。

### 9.1 `GET /v1/history/timeline`

查询参数：`workspace_id`（必填）、`task_id`（可选）、`before_seq`（可选，取 `< before_seq` 的条目）、`limit`（1–1000，缺省 100）。

响应 `200`：

```json
{
  "entries": [
    {
      "op_id": "6f1c2f0e-...",
      "seq": 131,
      "entity_type": "task",
      "entity_id": "task-9f8e7d6c",
      "task_id": "task-9f8e7d6c",
      "task_title": "买牛奶",
      "field": "title",
      "operation": "set",
      "old_value": "买牛奶 ",
      "new_value": "买牛奶",
      "actor_id": "u-1a2b3c4d",
      "actor_name": "爱丽丝",
      "source": "human",
      "model": null,
      "at_ms": 1762528000000,
      "time_label": "3 分钟前",
      "action": "修改了标题",
      "undoable": true,
      "undone": false,
      "system": false
    }
  ],
  "next_before_seq": 131,
  "has_more": false
}
```

- 排序：`at_ms` 降序，同毫秒按 `op_id` 降序（与客户端 `build_history` 一致）。
- `undone`：存在更高 HLC 的 `task.__undo_of = <op_id>` 时为 `true`。
- `undoable`：`operation = set` 且字段不是 `__created` / `__deleted` / `__undo_of` 且 `source != "system"`。
- 权限：任意成员；`viewer` 可读。

### 9.2 `POST /v1/history/snapshot`

请求 `{ "workspace_id": "...", "seq": 132 }`（`seq` 可选，缺省取当前 `server_seq` 内该工作区最新 op）。响应 `201`：

```json
{
  "snapshot_id": "snap-1a2b3c4d",
  "workspace_id": "ws-1a2b3c4d",
  "seq": 132,
  "created_at": 1762528100000,
  "counts": { "lists": 4, "tags": 5, "members": 1, "tasks": 12 }
}
```

- 权限：任意成员。
- 服务端在每工作区累计 500 条新 op 后自动生成快照（`SNAPSHOT_EVERY_OPS=0` 可关闭）。

### 9.3 `GET /v1/history/snapshot?workspace_id=&seq=`

返回 `seq` 之后（含）最近一份快照：

```json
{
  "snapshot_id": "snap-1a2b3c4d",
  "workspace_id": "ws-1a2b3c4d",
  "seq": 132,
  "created_at": 1762528100000,
  "projection": {
    "lists": [],
    "tags": [],
    "members": [],
    "tasks": []
  }
}
```

`projection` 字段结构与客户端投影一致（snake_case）：`lists[{id,name,color,order,smart}]`、`tags[{id,name,bg,fg,show_in_sidebar}]`、`members[{user_id,name,initial,color,role,email,joined_at}]`、`tasks[{id,title,notes,start_at,due_at,remind_at,priority,status,list_id,tag_ids,subtasks[{id,text,done,order}],source,created_at,completed_at,order,model}]`。

> `tasks[].tag_ids` 与客户端投影一致：直接输出 OR-Set 存活元素，不按标签实体的 `__deleted` 过滤；已删除标签由前端结合 `tags` 列表隐藏。

`404 snapshot_not_found`：该序号之前没有快照。

### 9.4 `POST /v1/history/restore`

请求 `{ "workspace_id": "...", "snapshot_id": "snap-...", "dry_run": false }`。

响应 `200`：

```json
{
  "snapshot_id": "snap-1a2b3c4d",
  "restored_to_seq": 132,
  "dry_run": false,
  "op_count": 6,
  "changes": [
    { "entity_type": "task", "entity_id": "task-9f8e7d6c", "operation": "set", "field": "title", "old_value": "买牛奶", "new_value": "买牛奶（旧）" }
  ]
}
```

- 仅 `owner` / `editor`。
- 语义：把快照中存在的实体恢复到快照时刻的字段值，通过**追加反向 op** 实现，绝不截断或修改 `op_log`。
- 边界（必须原文写进实现与文档）：
  - 不删除快照之后新建的实体；
  - 不恢复 `membership` / `workspace` / `user`（安全边界）；
  - 不恢复 `__created`，不删除任务（`__deleted` 只在快照中该实体存在且当前为已删除时清除）；
  - 集合（`__tag` / `__subtask`）按快照成员差集生成 `add` / `remove`；
  - 所有生成 op 的 `hlc.node_id = "srv"`，`counter` 递增，`actor_id = 调用者`，`source = "human"`；
  - 单次恢复生成 op 数上限 5000，超出 `409 restore_too_large`（应改用更近的快照）。
- 审计：服务端在响应 `changes` 中逐条回列生成意图，便于 UI 预览（`dry_run = true` 时不写库）。

## 十、备份接口

### 10.1 `GET /v1/backup/export?workspace_id=`

- 权限：任意成员。
- 响应：`application/zip`，`Content-Disposition: attachment; filename="todo-backup-<workspace_id>-<yyyymmddHHMMSS>.zip"`。
- 压缩包内容：

| 文件 | 内容 |
| --- | --- |
| `manifest.json` | `{protocol_version, generated_at, exporter_user_id, workspace_id, counts, excluded: ["password_hash","refresh_token","jwt_secret"]}` |
| `workspace/ops.jsonl` | 该工作区全部 op（wire 信封 + `seq` + `received_at`），按 `seq` 升序，每行一条 |
| `workspace/projection.json` | 导出时该工作区的投影快照（同 9.3 结构） |

- 生成前执行 `PRAGMA wal_checkpoint(TRUNCATE)`，保证逻辑导出与文件内容一致。
- **绝不包含**：口令哈希、刷新令牌、JWT 密钥、其他用户密码相关字段、其他工作区数据、客户端本地偏好。

### 10.2 `POST /v1/admin/backup`

- 鉴权：`X-Admin-Token: <ADMIN_TOKEN>`（环境变量，未配置时该接口返回 `404`）。
- 行为：WAL checkpoint 后复制数据库文件到 `BACKUP_DIR`，并生成同名 `.jsonl` 逻辑导出（全库 op）。
- 响应 `201` `{ "backup_path": "...", "jsonl_path": "...", "size_bytes": 123456, "created_at": 1762528100000 }`。

## 十一、健康检查

`GET /v1/health`（无需鉴权）：

```json
{
  "status": "ok",
  "protocol_version": "1.0",
  "db_seq": 132,
  "server_hlc": { "physical_ms": 1762528100000, "counter": 2, "node_id": "srv" },
  "writer_queue_depth": 0
}
```

数据库不可写或迁移未完成时返回 `503 { "status": "degraded", ... }`。

## 十二、错误码总表

| `code` | HTTP | retryable | 中文 message |
| --- | --- | --- | --- |
| `invalid_request` | 400 | false | 请求参数不合法 |
| `invalid_op_envelope` | 400 | false | 同步数据格式不正确 |
| `invalid_username` | 400 | false | 用户名需为 3–32 位字母、数字、下划线或短横线 |
| `unknown_entity_type` | 400 | false | 未知的实体类型 |
| `weak_password` | 400 | false | 密码长度需为 8–128 位 |
| `invalid_email` | 400 | false | 邮箱格式不正确 |
| `unknown_field` | 200（逐 op） | false | 未知字段 |
| `invalid_operation` | 200（逐 op） | false | 该字段不支持此操作 |
| `invalid_value` | 200（逐 op） | false | 字段值不合法 |
| `unknown_list` | 200（逐 op） | false | 目标清单不存在 |
| `unknown_user` | 200（逐 op） | false | 目标用户不存在 |
| `entity_not_created` | 200（逐 op） | false | 实体尚未创建 |
| `entity_workspace_mismatch` | 200（逐 op） | false | 实体不属于该工作区 |
| `actor_mismatch` | 200（逐 op） | false | 操作者与登录身份不一致 |
| `hlc_too_far_ahead` | 200（逐 op） | false | 本机时间偏差较大，已按服务器时间校正 |
| `workspace_access_revoked` | 200/403 | false | 权限已变更，此操作未生效 |
| `forbidden` | 200/403 | false | 当前角色无权执行此操作 |
| `unauthorized` | 401 | false | 请先登录 |
| `token_expired` | 401 | true | 登录已过期，正在刷新 |
| `invalid_credentials` | 401 | false | 用户名或密码错误 |
| `invalid_refresh_token` | 401 | false | 登录状态已失效，请重新登录 |
| `workspace_not_found` | 404 | false | 工作区不存在 |
| `member_not_found` | 404 | false | 成员不存在 |
| `account_not_found` | 404 | false | 该账号尚未注册 |
| `snapshot_not_found` | 404 | false | 找不到可用快照 |
| `username_taken` | 409 | false | 该用户名已被占用 |
| `email_taken` | 409 | false | 该邮箱已被占用 |
| `last_owner` | 409 | false | 至少需要保留一个所有者 |
| `cannot_remove_self` | 409 | false | 不能移除自己 |
| `device_not_found` | 404 | false | 设备不存在或不属于当前账号 |
| `device_revoked` | 409 | false | 设备已被吊销，请重新注册 |
| `restore_too_large` | 409 | false | 恢复范围过大，请使用更近的快照 |
| `payload_too_large` | 413 | false | 同步数据过大，请分批提交 |
| `rate_limited` | 429 | true | 操作过于频繁，请稍后重试 |
| `internal_error` | 500 | true | 服务端内部错误，请重试 |
| `invite_required` | 400 | false | 该服务器已启用邀请制，请填写邀请码 |
| `invalid_invite_code` | 403 | false | 邀请码无效 |
| `invite_expired` | 403 | false | 邀请码已过期 |
| `invite_already_used` | 409 | false | 邀请码已被使用 |
| `invite_not_found` | 404 | false | 邀请码不存在 |
| `account_disabled` | 403 | false | 账号已被禁用 |
| `last_admin` | 409 | false | 至少需要保留一个管理员 |
| `cannot_disable_self` | 409 | false | 不能禁用自己 |
| `session_not_found` | 404 | false | 登录会话不存在 |
| `not_implemented` | 501 | false | 该功能尚未实现 |

## 十三、兼容与演进

- 未知 JSON 字段一律拒绝（`extra = forbid`），保持信封严格；新增字段属于破坏性变更，须升 `/v2`。
- 新增可选字段时，客户端必须先升级到同时兼容旧/新字段的版本，服务端再切换。
- `source` 新增枚举值同样视为破坏性变更（服务端会拒绝未知枚举）。
- 服务端不得因 `source` / `source_meta` 改变裁决；`source_meta` 只落库。
- 服务端拒绝为功能追加特例分支：合并原语只有 LWW 与 OR-Set 两种。

## 十四、Windows 端接入契约（已实现）

实现细节见 [`client-sync-integration.md`](./client-sync-integration.md)。本节保留双方必须遵守的约束。

1. **身份绑定**：登录成功后，Rust 侧把 `preferences.current_user_id` 设为服务端 `user.user_id`，`device_id` 沿用本地 `device_id`；op 的 `actor_id` 一律取该值。
2. **账户切换与本地数据**：登录到不同账户时，客户端先用 `VACUUM INTO` 把本地库备份到 `<数据目录>\backups\`，再清空 `op_log` 与 `sync_*` 元数据并全量拉取；同一账户再次登录保留本地 op 与游标。未做 id 重映射，因此不尝试把本地历史迁移到新账户。
3. **同步循环**（`windows/src-tauri/src/sync/`）：
   - 推送：读取 `sync_state = 'pending'` 的 op，每批最多 100 条；`accepted`/`duplicate` 标记 `synced` 并写 `server_seq`，`rejected` 标记终态并记录 `sync_error`；
   - 拉取：`GET /v1/sync/pull?since_seq=<cursor>&limit=200`，不带 `workspace_id`，拉取调用者全部工作区，直到 `has_more = false`（单轮最多 20 页）；
   - 应用顺序：先 push 再 pull；pull 每页在同一 SQLite 事务内落库并推进游标，随后广播 `projection-updated`；
   - 触发：本地写入 / 手动同步 / 登录通过 `Notify` 立即唤醒；正常间隔取 `sync_interval`（最小 1 分钟）；
   - 退避：网络错误指数退避（1s → 2s → 4s，上限 60s）；`413` 批次减半；`401` 刷新令牌后重试一次。
4. **时钟校正**：收到 `server_hlc` 时按 HLC 规则推进本地 `local_hlc`（只前进），UI 显示黄色条「本机时间偏差较大，已按服务器时间校正」。
5. **权限拒绝**：`workspace_access_revoked` / `forbidden` 对应红条「权限已变更，此操作未生效」，带 `server_hlc`，不自动重试。
6. **令牌存储**：访问/刷新令牌存 Windows 凭据管理器（service `com.todo.windows.session`）；不得落入 SQLite、日志、备份。刷新令牌每次轮换，客户端必须保存新值。
7. **Wire 映射**：按 3.3 表在同步层完成 `camelCase ↔ snake_case` 与 HLC 嵌套/扁平转换，领域层与 IPC 类型不变。
8. **工作区级事件**：拉取到 `workspace.__deleted` / `membership` 变更后，广播 `projection-updated` 且 `workspaceId = null`（与 `windows-frontend-spec.md` 第四节一致）。
9. **清单 / 标签与成员**：清单/标签 CRUD 以普通 op 推送；成员邀请/改角色/移除在已登录时改走 `/v1/workspace/*` REST，成功后立即 pull 一次。

10. **重演计划与设备执行**（`windows/src-tauri/src/recurrence/`，见第 19.5–19.7 节）：
   - **本机密钥**：Ed25519 密钥对由 Rust 侧生成，种子只写入 `<数据目录>\device_key.json`（Unix 0600；Windows 继承 `%APPDATA%` 用户目录 ACL），不进数据库、不进 op 日志、不参与备份或同步，任何日志都不输出私钥材料；
   - **设备身份**：沿用 dsh 推送通道的 `dsh_device` 元数据（`POST /v1/dsh/devices/register` 得到的 `device_id`），首次需要时调用 `POST /v1/devices/key` 登记公钥；换账号或服务端换发 `device_id` 时重新生成密钥并作废旧持有证明；
   - **持有证明**：`challenge` → 本地对 `"{device_id}:{nonce}"` 签名 → `prove`，`proof_token` 只缓存在内存（10 分钟有效，提前 30 秒视为过期），提交轮次时放在 `X-Device-Proof` 头；
   - **权威来源**：计划状态、额度、执行方与轮次全部读 `/v1/recurrence/*` HTTP（**不是** op 投影），客户端不缓存也不推断执行权；
   - **交接**：`request` 后计划为 `transferring` 且停止调度，只有 `confirm` 才切换执行方并递增 `executor_epoch`，`abort` 放弃；只有工作区 owner 能操作，其他成员得到 `forbidden`；
   - **错误展示**：服务端 `code` 在前端翻译为中文提示，同时保留英文 code（如 `plan_exhausted`、`plan_paused`、`plan_executor_unavailable`、`transfer_in_progress`）便于排查。

## 十五、dsh 推送通道（`/v1/dsh/*`，已实现）

客户端设计见 [`./ime-push-client.md`](./ime-push-client.md)。本节只写协议约束。

### 15.1 定位

- **旁路**：与 `op_log`、投影、HLC、`/v1/sync/*` 物理隔离，互不读写。
- **两段式**：MQTT 只推一个极小的 `nudge`（唤醒信号），设备收到后主动 `pull` 权威数据再 `ack`。
  数据库是唯一真相源，nudge 丢了不影响正确性（设备每次连上也会 pull 一次）。
- **不承诺必达秒达**，只承诺「不丢不重」：消息 `msg_id` 唯一、ack 幂等、pull 按 `seq` 扫描。
- 通道可整体关闭（`TODO_SERVER_DSH_MQTT_ENABLED=false`）：HTTP 三段（push/pull/ack）仍可用，
  只是不再有 nudge 与剪贴板直传。

### 15.2 鉴权

| 场景 | 头 |
| --- | --- |
| 登录用户（设备管理、push、state） | `Authorization: Bearer <access_token>` |
| 设备票据（pull / ack） | `X-Dsh-Device-Id: <device_id>` + `X-Dsh-Ticket: <ticket>` |
| 运维代投 | `X-Admin-Token: <admin_token>`，且 body 必须带 `user_id` |

设备票据是 HMAC 短票据（默认 10 分钟），载荷含 `user_id`/`device_id`/过期时间，**校验不读库**；
吊销状态由服务端内存集合判断（立即生效 + 每分钟从库刷新一次）。票据**不能**用于 push / 设备管理。

### 15.3 `POST /v1/dsh/devices/register`

```json
{"name": "手机", "platform": "android", "device_id": "可选：复用已有设备"}
```

`201` 返回：

```json
{
  "device_id": "dsh-1a2b3c4d",
  "action": "created",
  "ticket": "eyJ2IjoxLC….<hex>",
  "ticket_expires_at": 1730000000000,
  "mqtt": {
    "enabled": true, "online": true,
    "host": "192.168.1.10", "port": 1883, "tls": false,
    "username": "dsh-1a2b3c4d",
    "topic_in": "dsh/v1/u-xxxx/dev/dsh-1a2b3c4d/in",
    "topic_out": "dsh/v1/u-xxxx/dev/dsh-1a2b3c4d/out"
  }
}
```

- 复用自己已注册的 `device_id` → `action="updated"`，同时续期票据。
- 别人的 `device_id` → `404 device_not_found`（不暴露存在性）；已吊销 → `409 device_revoked`。
- `mqtt.host` 取 `TODO_SERVER_DSH_MQTT_PUBLIC_HOST`，留空时用 bind 值；通配地址回退 `127.0.0.1`。
- `TODO_SERVER_DSH_MQTT_BIND` 默认 `[::]`；因为 Windows/macOS 的 `[::]` 往往是 v6-only，
  端口固定时服务端会**额外再绑一个 `0.0.0.0:<port>`**，保证同一端口同时收 IPv4/IPv6
  （`ipv4` listener）。没有 IPv6 栈的环境启动失败会自动降级到 `0.0.0.0` 并记 warning。
  裸 IPv6（如 `::`）会被自动补成 `[::]`；只想监听 IPv4 时显式配 `0.0.0.0`。

### 15.4 `GET /v1/dsh/devices` / `POST /v1/dsh/devices/{id}/revoke`

设备列表返回 `device_id`、`name`、`platform`、`revoked`、`created_at`、`last_seen_at`、`online`。
吊销返回 `{"device_id":…, "revoked": true, "changed": …, "kicked": <踢掉的连接数>}`；
吊销后票据立即失效，重连被拒，且该 `device_id` 不能再次注册（换新设备注册）。

**客户端处理约束（§5.5）**：

- 吊销的权威只在服务端。客户端**不要**额外记「已撤销」拦截标记 —— 撤销之后插件的每条自救路径
  （注册 / 签发 / 续期 / MQTT 鉴权）都会撞墙，拦截是多余的。
- App 侧清 `credential` / `credential_exp` / `ime_status`，但**不得删除 `dsh_ime_device_id`**：
  删了下次启动会生成一台全新设备并重新签发，撤销当场失效。
- 断网时点撤销要区分两态：`revoke_pending=1`（「已撤销 · 待同步到服务端」，凭证仍然有效）与
  `revoked_at`（服务端已确认）。pending 进重试队列，且**pending 期间不允许重新启用**。
- 重新启用会生成新的 `dsh-ime-*`（旧设备永久 revoked）；推送与剪贴板共用同一张设备凭证，
  撤销是整体的，没有分项粒度。

### 15.4.1 投递语义（三层去重）

dsh 通道的「不重复展示」由四层共同保证，每层各管一件事、互不替代（设计文档 §8.1）：

| 层 | 键 | 作用 | 失效后果 |
| --- | --- | --- | --- |
| 服务端 `msg_id` 唯一 | `msg_id` | 生产端重试幂等 | 重复落库 |
| 服务端 ack + 游标 | `(device_id, seq)` | 至少一次投递 | 重复投递（不是重复展示） |
| 客户端本地队列 | `msg_id` | 重复投递只展示一次 | 重复展示 |
| 客户端认领 | `workspace\|task\|remind_at` | 多端只有一个展示者 | 两边都弹 |

服务端只负责前三层中的前两层：`msg_id` 幂等落库、按 `(device_id, seq)` 记 ack。
**认领（claim）不经过服务端**，它是 App 侧 Room 表 + 受 UID 校验的 provider 方法，
所以服务端不能假设「认领一定发生」。

因此客户端契约是：认领失败、超时（800ms）、provider 不可用，一律当作「没人认领」照常展示；
只有明确的 `claimed=false` 才跳过。宁可重复一次，也不要两边都不弹。

### 15.5 `POST /v1/dsh/push`

```json
{"kind": "notify", "payload": {"title": "喝水"}, "level": 3,
 "device_id": "dsh-…", "ttl_s": 3600, "msg_id": "可选幂等键"}
```

- `level`（可选，0–7）**只决定客户端的提醒方式，与投递可靠性无关**：任何等级都会照常落库、
  投递、补投、过期清理；等级不会让消息更容易被丢，也不会跳过 ack。
  给了 `level` 会合并进 `payload.level`（此时 `payload` 必须是对象），客户端以 `payload.level` 为准。
  不带 `payload.level` 时客户端用本地默认等级（默认 3）。

  | 等级 | 提醒方式 |
  | --- | --- |
  | 0 | 静默进通知中心，归到「不重要」一栏：不悬浮、不出声、不震动 |
  | 1–2 | 通知中心：不悬浮、不出声、不震动 |
  | 3–5 | 悬浮通知（heads-up） |
  | 6 | 悬浮通知 + 震动 |
  | 7 | 悬浮通知 + 震动 + 响声 |

- `device_id` 省略 = 广播给该用户所有设备（各设备各自 ack）。
- `kind`：`^[a-z][a-z0-9_.-]{0,31}$`，本期不绑定业务语义。
- `payload` 任意 JSON，序列化后上限 32 KiB，超限 `413 payload_too_large`。
- `msg_id` 唯一 → 重复投递返回同一 `seq` 且 `duplicate=true`。
- `kind="clip"` 且 `TODO_SERVER_DSH_CLIP_PERSIST=false`：**不落库**，只做 MQTT 直传；
  设备离线时 `delivered="dropped"`，且必须带 `device_id`。
- 返回（落库分支）：

```json
{"msg_id":"msg-…","seq":1024,"kind":"notify","device_id":null,"level":3,
 "created_at":1730000000000,"expires_at":1730259200000,
 "stored":true,"duplicate":false,"pending":3,"trimmed":0,"nudged":true}
```

`pending` 是投递后该设备仍未确认的条数，`nudged=false` 表示设备不在线（等它 pull）。
单设备待投超过 `TODO_SERVER_DSH_MSG_MAX_PENDING` 时淘汰最旧（`trimmed`）。

> **指定 `device_id` 与 IME 模式的坑**：插件与 App 是两台独立设备（`dsh-ime-*` / `dsh-app-*`）。
> 指定 `device_id=dsh-app-*` 时，nudge 只发给 App 自己，**插件收不到**——如果 App 正处在
> IME 模式（自己不建长连接）或已被冻结，这条消息要等到下一次触发 pull 才被拉走，
> 实测能延迟 60 秒以上。要么不指定 `device_id`（广播给所有在线设备），
> 要么明确推给当前持有通道的那一个。排查「推送成功但没弹」时先看这里。


### 15.5.1 nudge 合并与发布背压（服务端实现细节，§4.2/4.3）

`publish_nudge` 不再「一条消息一个 MQTT 报文」。客户端每收到一个 nudge 就会发一次
HTTP pull，所以 N 条通知 = N 次往返——这是整条链路里最大的一处无效网络开销。

做法：**每设备一个待发槽 + 150ms 合并窗口**。

- 同一设备在窗口内被唤醒多次，只保留**最大的 seq**（设备按 pull 结果为准，
  `limit=100`、最多 20 页，一次就能拿全）；
- 窗口到期或攒够一次就冲刷，`nudges_coalesced` 记下被合并掉的次数；
- `sync` / `clip` 这类即时消息不参与合并，仍然立即发出。

验收口径：连推 50 条通知，设备侧 **pull 次数从 50 降到 1–2**。

背压（§4.3）：单条广播 `asyncio.wait_for(..., timeout=0.02)`，一个卡住的会话最多拖 20ms，
超时就丢弃并计入 `nudges_dropped`；丢弃告警**一分钟最多一条**，否则队列打满会刷屏，
反而把真正有用的日志淹掉。丢了不影响正确性——服务端库里还有，设备轮询会补上。

### 15.5.2 应用推送凭证（长期 token）

给外部脚本/系统用的长期凭证。设计取舍：**应用持 token 即可代表所属用户推送**，
不做「应用 → 用户」的逐项授权，也不设配额——这个服务本身就是单用户自建的通知渠道，
授权界面不会有人维护，需要隔离时「一个应用一个 token」直接撤销更干脆。

| 方法 | 说明 |
| --- | --- |
| `POST /v1/dsh/apps` | 创建，body `{"name":"nas-脚本","scope":"notify"｜"clipboard"｜"both"}`；**响应里的 `token` 只出现这一次** |
| `GET /v1/dsh/apps` | 列表（`app_id`/`name`/`scope`/`token_prefix`/`created_at`/`last_used_at`/`revoked`），永远不含明文 token |
| `PATCH /v1/dsh/apps/{app_id}` | 改名，body `{"name":"新别名"}` |
| `DELETE /v1/dsh/apps/{app_id}` | 撤销；已撤销的应用推送返回 `401` |

`scope` 决定令牌能做什么：`notify` 只能发通知（`kind != clip`），`clipboard` 只能发剪贴板
（`kind=clip` 或 `/v1/dsh/clip`），`both` 两者都行；越权返回 `403 forbidden`。
列表里的 `token_prefix` 是明文前 12 位，用于辨认——库里仍然只存 `sha256(token)`。

推送时把它当 Bearer 用：

```bash
curl -X POST https://todo.ieew.cc:8001/v1/dsh/push \
  -H "Authorization: Bearer dshapp_…" \
  -H 'Content-Type: application/json' \
  -d '{"kind":"notify","level":4,
       "payload":{"title":"备份完成","body":"昨晚 03:00 的增量备份成功"}}'
```

**广播还是定向**，由 `device_id` 决定：

| body | 送达范围 |
| --- | --- |
| 不给 `device_id` | 该用户**所有在线设备**（离线设备下次 pull 时补投） |
| 给 `device_id` | 只有那台；服务端会校验归属，不存在返回 `404 device_not_found` |

返回体直接给出结果，不需要另查：
`{"msg_id":"…","seq":37,"stored":true,"duplicate":false,"nudged":true,"pending":0}`。
`nudged=false` 表示当时没有在线设备收 nudge，但消息已入库（`stored=true`），设备下次拉取会拿到。

存储与安全：
- 库里只存 `sha256(token)`，明文只在创建响应里出现一次；
- `last_used_at` 每次推送更新（写失败不影响推送）；
- 应用凭证**不参与限流**（`skip_rate_limit=True`）——即推即达，不做配额。

### 15.6 `POST /v1/dsh/clip`

设备把本机剪贴板文本送上来，服务端**默认不落库**，只实时转发给同用户的其他在线设备。

```json
{"text": "复制的文字", "fp": "可选指纹", "device_id": "dsh-…", "msg_id": "可选幂等键"}
```

- 鉴权同 pull：登录用户（`device_id` 可选）、设备票据（用票据里的设备，不能冒充别的设备），
  或应用长期令牌（`dshapp_*`，需 `scope` 含 `clipboard`；没有来源设备）。
- 长度限制 32 KiB（`text` 必填非空）。
- `dsh_clip_persist=false`（默认）：只直传，设备离线就丢；返回
  `{"msg_id":…,"stored":false,"delivered":<送达台数>,"seq":0}`，**来源设备不会收到自己的内容**。
- `dsh_clip_persist=true`：改成落库（`kind="clip"`, `device_id=NULL`），由 pull 补投，
  返回 `{"stored":true,"seq":…,"nudged":…}`。
- 剪贴板是「不留痕」优先的通道，失败不重试；通知走 push，别混淆。

### 15.6.1 提醒索引（服务端实现细节，§4.1）

提醒扫描不再对 `op_log` 做 `ROW_NUMBER()` 全表扫描——`op_log` 只增不减，越跑越慢，
10 万行时单次 sweep 已是几十毫秒级。改为增量维护一张小表：

```sql
CREATE TABLE dsh_remind_index (
  workspace_id TEXT NOT NULL,
  task_id      TEXT NOT NULL,
  remind_at    TEXT,     remind_hlc TEXT,  remind_ms INTEGER,
  title        TEXT,     title_hlc  TEXT,
  status       TEXT,     status_hlc TEXT,
  deleted      INTEGER NOT NULL DEFAULT 0, deleted_hlc TEXT,
  PRIMARY KEY (workspace_id, task_id)
);
```

三条必须遵守的规则：

1. **每个字段独立带 HLC**。一个 op 只改 `title`、另一个只改 `remind_at`，共用一列 HLC
   会让后到的无关 op 覆盖前一个字段的新值。
2. **UPSERT 的比较必须带 `COALESCE`**：
   `WHERE excluded.remind_hlc > COALESCE(dsh_remind_index.remind_hlc, '')`。
   字段从未被写过时 HLC 是 NULL，而 SQL 里 `x > NULL` 求值为 NULL（既不真也不假），
   `WHERE` 不成立 → **首次写入被静默吞掉**：索引永远为空、提醒永不触发，而且不报错。
3. **软删除**：`__deleted=true` 只置 `deleted=1` + `deleted_hlc`，不删行——
   否则同一 task 后来被恢复时没有行可更新。

`remind_at` 存 RFC3339 原文（不改写、不减 lead）；另存一列 `remind_ms`（解析后的毫秒值，
**同样不减 lead**），查询走 `idx_dsh_remind_due(remind_ms)`。lead 是全局可配的，
预减会让改配置后整张索引错位。

维护点在 `sync_push` 接受 op 之后（同一事务内），只处理 `entity_type='task'` 且
`field IN ('remind_at','title','status','__deleted')` 的 op。乱序到达的旧 op 由
HLC 比较自动丢弃，不需要按时间窗口过滤——客户端离线几天后补推一批旧 op 也不会写脏。

升级迁移：新增 `0005_dsh_remind_index.sql` 只建表；启动时 `backfill_index()` 若发现索引为空
就从 `op_log` 回填一次（按 workspace 分批），之后不再碰 `op_log`。

### 15.6.2 `GET /v1/dsh/metrics`（§4.6）

鉴权与 `/state` 一致（登录用户）。只返回计数与分位，不含任何消息内容。

```json
{
  "push_total": 12031, "push_duplicate": 12, "push_rejected": 0,
  "pull_total": 14000, "pull_empty": 9200,
  "nudge_enqueued": 9800, "nudge_coalesced": 2100, "nudge_dropped": 0,
  "deliver_latency_ms": {"p50": 180, "p95": 1400, "p99": 3900, "samples": 1024},
  "devices_online": 2, "queue_depth": 0, "broker_online": true,
  "reminders": {"sweeps": 2880, "fired": 140, "last_sweep_ms": 4.1},
  "by_device": {
    "dsh-app-fb173c20": {"push": 0, "push_duplicate": 0, "push_rejected": 0,
                         "pull": 96, "pull_empty": 80},
    "dsh-ime-1910fe0a": {"push": 0, "push_duplicate": 0, "push_rejected": 0,
                         "pull": 96, "pull_empty": 82},
    "-":                {"push": 12031, "push_duplicate": 12, "push_rejected": 0,
                         "pull": 0, "pull_empty": 0}
  }
}
```

- `by_device` 是按设备拆开的同一组计数（`-` 表示广播，即没有指定 `device_id` 的推送）。
  全局计数只能看出总量：Windows 端断线时每 30 秒 pull 一次（24h 2880 次），
  App 与插件是自适应的（96/102 次），三者混在一个数字里就没法判断该优化谁。
  有了这一层，「哪一端在空转」直接看 `pull_empty / pull` 的比例即可。
- 设备条目上限 200 个，超过后不再新增（已有设备照常累加）——`/metrics` 会被运维轮询，
  不能让长期不清理的实例把内存撑大。

- `deliver_latency_ms` 的口径是 **push 被接受（`created_at`）→ 客户端 ack**，
  中间包括 nudge 投递、客户端 pull、落库、展示排队。这是唯一可信的端到端指标——
  只看服务端发出时间或者只看客户端处理时间都会漏掉最慢的那一段。
- 采样窗口 1024 条（环形），够算 p50/p95/p99 又不占内存。
- 计数是**进程内**的，重启归零。这些是「现在跑得怎么样」的观测值，不是业务数据；
  要看长期趋势用 `dsh_messages.source_kind` / `dsh_acks` 在库里查。
- `nudge_*` 来自 broker 运行时；`reminders.last_sweep_ms` 是最近一次扫描的耗时。

审计字段：`dsh_messages` 增加 `source_kind`（`api` / `reminder` / `internal`）与
`source_ref`（调用方标识，第三方 API 落地后填 key id），只记元数据不记内容。

### 15.7 `GET /v1/dsh/pull?device_id=&since=&limit=`

- `since`：上次的 `next_seq`；`limit`：1–500，默认 100。
- 只返回**该设备未确认**且未过期的消息，按 `seq` 升序；广播消息对每台设备各算一份。
- 登录用户必须给 `device_id`；设备票据可省（取票据里的）。

```json
{"messages":[{"seq":1024,"msg_id":"msg-…","kind":"notify","payload":{},
              "device_id":null,"created_at":…,"expires_at":…}],
 "next_seq":1024,"has_more":false,"latest_seq":1024,"server_ms":…}
```

### 15.8 `POST /v1/dsh/ack`

```json
{"seqs": [1024, 1025], "device_id": "dsh-…"}
```

- 幂等：重复确认返回 `acked=0`，不报错。
- 只接受属于本用户的消息；别人的 `seq` 静默忽略（`acked` 不含）。
- 不存在「全部设备都确认」的全局状态：广播消息由每台设备各自确认。

### 15.9 `GET /v1/dsh/state`

```json
{"broker":{"enabled":true,"online":true,"error":null,"bound_port":1883,
           "devices_online":1,"publish_queue_depth":0,"publish_ms":0,
           "nudges_sent":12,"nudges_dropped":0},
 "devices":{"total":1,"revoked":0},
 "messages":{"pending":3,"latest_seq":1024,"server_ms":…},
 "writer_queue_depth":0}
```

四个观察点：`devices_online`、`messages.pending`、`publish_queue_depth`、`writer_queue_depth`。
任一持续上涨即为堵住或资源不足。

### 15.10 MQTT 接入

- 连接：`username = device_id`，`password = ticket`，`clean_session = true`。
- 主题（只能订/发自己那一条，其他一律拒绝）：

```
dsh/v1/{user_id}/dev/{device_id}/in    设备订阅：服务端 → 设备（nudge / clip）
dsh/v1/{user_id}/dev/{device_id}/out   设备上报：设备 → 服务端（心跳，预留）
```

- `nudge` 载荷（故意做小）：

```json
{"t":"nudge","seq":1024,"n":3}
```

  `seq` 是本次投递的消息序号；`n` 只是「大约还有几条」的提示，**设备一律以 pull 结果为准**。
- `clip` 直传载荷：`{"t":"clip","id":"msg-…","p":"<payload 原文>"}`。
- `sync` 数据变更信号：`{"t":"sync","seq":1234,"ws":["ws-1"]}`。

  其它设备通过 `/v1/sync/push` 提交了被接受的 op 后，服务端给该用户**所有在线设备**各发一条。

  - `seq`：本次 push 后的全局 `server_seq`；客户端本地游标 ≥ 它时可跳过这一轮；
  - `ws`：受影响工作区（去重、升序）；客户端可只拉这些工作区（当前客户端仍走全局 pull，保留给后续优化）；
  - 不落库、不动 dsh 游标；丢掉不影响正确性（轮询仍会同步）。
- QoS 1，不带 retain；broker 的会话与离线队列是内存态，重启即丢（靠 pull 兜底）。

### 15.11 客户端最小实现顺序

1. 登录 → `devices/register` 拿 `device_id` + 票据 + `mqtt.*`；
2. 连 broker（`username`/`password` 用返回值），订阅 `topic_in`；
3. 连上后先 `pull`（`since=本地游标`）把所有未确认消息取回来；
4. 收到 `nudge`/`clip` → `pull` → 应用 → `ack` → 推进本地游标并存盘；
5. 断线重连后重复 3；票据过期（401）时：
   - 持有账号 Bearer 的客户端重新 `devices/register`；
   - 只有设备级凭证的客户端（如输入法插件）调 `devices/refresh`。

### 15.12 设备级凭证（自主续期）

目的：让设备在**不持有账号密码/账号 refresh token** 的前提下自主续期短票据。
适用于无法长期运行 App 账号逻辑、但需要独立维持通道的宿主（如输入法插件）。

#### 签发（App，Bearer）

```http
POST /v1/dsh/devices/{device_id}/credential
Authorization: Bearer <access_token>
```

```json
{"device_id":"dsh-…","credential":"dshcred-…","credential_expires_at":1767225600000}
```

- 只有设备所属用户可签发；`404 device_not_found` / `409 device_revoked`。
- 重复签发会**轮换**：旧凭证立即失效。
- 服务端只保存 `sha256(credential)`，不保存明文，也不写日志。
- 凭证 TTL 由 `TODO_SERVER_DSH_DEVICE_CREDENTIAL_DAYS` 控制（默认 30 天，允许 1–365）。

#### 续期（设备，凭 credential）

```http
POST /v1/dsh/devices/refresh
Content-Type: application/json
```

```json
{"device_id":"dsh-…","credential":"dshcred-…"}
```

成功 `200`：

```json
{"device_id":"dsh-…","ticket":"eyJ2IjoxLC…", "ticket_expires_at":1730000000000,
 "credential":"dshcred-…<新>", "credential_expires_at":1767225600000,
 "mqtt":{"enabled":true,"online":true,"host":"…","port":1883,"tls":false,
         "username":"dsh-…","topic_in":"dsh/v1/u-…/dev/dsh-…/in",
         "topic_out":"dsh/v1/u-…/dev/dsh-…/out"}}
```

- **不需要 Authorization 头**；只校验 `device_id + credential` 哈希、未吊销、未过期。
- 成功后**轮换凭证**，旧值立即失效；客户端必须保存新值。
- 错误：`401 invalid_credential`（凭证错误/过期/已轮换）、`403 forbidden`、`409 device_revoked`。
- 限流：每设备 10 次/分钟；超限 `429 rate_limited`。
- 凭证**只能**调用本端点；不能用于设备管理、push、state 或任何账号级接口。

#### 吊销

现有 `POST /v1/dsh/devices/{device_id}/revoke`（Bearer）同时：

- 清空 `credential_hash` / `credential_expires_at`；
- 踢掉 MQTT 连接；
- 后续 `refresh` 返回 `409 device_revoked`。

#### 存储与配置

`dsh_devices` 增加列：

- `credential_hash TEXT`（`sha256` hex）
- `credential_expires_at INTEGER`
- `credential_rotated_at INTEGER`

配置：

- `TODO_SERVER_DSH_DEVICE_CREDENTIAL_DAYS`（默认 30）
- `TODO_SERVER_DSH_DEVICE_REFRESH_RATE`（默认 10 次/分钟/设备）

> 设计取舍：设备凭证仍是 bearer 语义，泄露后可读取该设备的 pull 结果（广播通知/提醒、剪贴板），
> 但**不能**修改账号、不能代表用户调用业务接口，且可随时吊销、每次续期轮换。
> 不要把它与账号 refresh token 混用。

## 十六、管理员接口（`/v1/admin/*`）

鉴权：`Authorization: Bearer <access_token>`，且 `users.is_admin=1`、`disabled=0`；
否则 `403 forbidden`（非管理员）或 `403 account_disabled`。管理员身份不写进 JWT，
每次请求查库，降权/禁用即时生效。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/v1/admin/overview` | `{users{total,active,disabled,admins},workspaces{total},ops{total},invites{long_active,short_active,used,total},server{protocol_version,uptime_seconds}}` |
| `GET` | `/v1/admin/users?q=&limit=50&offset=0` | `{users:[{user_id,username,display_name,email,is_admin,disabled,created_at,workspace_count}],total}`；`q` 匹配用户名/显示名/邮箱 |
| `PATCH` | `/v1/admin/users/{user_id}` | body `{is_admin?,disabled?}`，返回更新后的用户；`cannot_disable_self` / `last_admin` / `account_not_found` |
| `GET` | `/v1/admin/invites` | `{invites:[{code_id,code,kind,created_at,expires_at,used_by,used_by_name,used_at,revoked_at,active}]}`，明文码可再次查看 |
| `POST` | `/v1/admin/invites` | body `{"kind":"long"｜"short"}`，返回新码（`short` 有效 6 小时） |
| `DELETE` | `/v1/admin/invites/{code_id}` | `204`；已使用的码返回 `409 invite_already_used` |
| `POST` | `/v1/admin/backup` | 同 §10.2，额外接受管理员 JWT（不必再配 `X-Admin-Token`） |

## 十七、投影读接口

`GET /v1/projections/{workspace_id}?completed_limit=5&completed_offset=0`

给 Web 面板（以及其他「不想自己投影」的客户端）在线读取当前工作区状态。
服务端从 `op_log` 现算投影，不落缓存。

- 鉴权：Bearer access token，必须是该工作区成员；非成员与不存在都返回 `404 workspace_not_found`（避免泄漏）。
- `completed_limit` 1–200（默认 5），`completed_offset` ≥ 0；非法参数返回 `400 invalid_request`。
- 响应：`{workspace_id,name,role,lists,tags,members,tasks,completed_total,completed_limit,completed_offset,server_seq}`；
  `lists/tags/members/tasks` 的结构与 §6 一致。**未完成任务全部返回**；已完成任务按 `completed_at` 倒序分页，
  `completed_total` 是总数——面板默认只展示最近 5 个已完成，用户点「加载更多」时增大 `completed_limit` 重新拉取。
- `server_seq` 是读取时的最新 op seq；配合 MQTT 的 `sync` 信号使用，客户端据此判断是否需要重新拉取。

## 十八、Web 面板与 MQTT over WebSocket

面板是服务端托管的静态 SPA：

- `GET /` 返回面板入口；`/static/*` 提供 JS/CSS；
- 旧 `/panel`、`/panel/`、`/panel/index.html` 和对应的 `/dsh` 入口均 `302` 到 `/`，保留查询参数；旧 `/panel/static/*` 与 `/panel/mqtt` 仍可用；
- 登录沿用 §4（含邀请码）；登录后在浏览器 `localStorage` 保存 `panel.refresh`、`panel.device`、`panel.workspace`。

### 18.1 同源 MQTT over WebSocket：`GET /mqtt`

不新开端口：面板用 `wss://<同源主机>/mqtt` 连同一个 FastAPI 进程，服务端把 WebSocket
桥接给内嵌 MQTT broker 的 `external` listener（amqtt `Broker.external_connected`）。

- 子协议：`mqtt`（浏览器 `new WebSocket(url, 'mqtt')`）。
- 同源校验：有 `Origin` 头时必须与请求 `Host` 完全一致，否则 `403`；无 `Origin`（非浏览器脚本）放行。
- 每进程最多 4 条并发桥接连接（面板通常是 1–2 个标签页），超限 `503`，避免占满 broker。
- 之后的鉴权完全交给 MQTT：`CONNECT` 的 `username=device_id`、`password=设备票据`（§15.3），
  ACL 只允许订阅自己的 `topic_in`、发布自己的 `topic_out`。票据 60 分钟，面板在到期前重新注册设备换票再重连。
- 推送内容与 §15 相同：`{"t":"sync","seq":42,"ws":["ws-…"]}` 表示该用户的数据有变更（面板据此重拉投影）；
  `clip` / `nudge` 等消息按原样投递。

### 18.2 面板设备

面板首次登录后调用 `POST /v1/dsh/devices/register`
（`{"name":"Web 面板","platform":"web","device_id":"web-<uuid>"}`）注册自己，
拿到票据与 `topic_in`；它与手机/桌面设备同一套设备表，可在「设备」页吊销，吊销后 WS 重连会被拒。

### 18.3 Web 待办的读写方式

- 读：`GET /v1/projections/{workspace_id}`（§17），默认 `completed_limit=5`；
- 写：直接用 `POST /v1/sync/push`（§5.1）提交 op，与桌面端同一套裁决；
- 实时性：MQTT `sync` 信号触发重拉（400ms 防抖）；断线重连、页面重新可见时各补拉一次；
  不使用轮询。

设计取舍：Web 端只做在线读写，不做本地投影缓存——浏览器里没有第二份合并真相，
离线时只读最后一次拿到的数据。

## 十九、复杂任务、模板与重演计划命令（已实现）

本章是 `docs/complex-tasks-design.md` 与 `docs/complex-tasks-implementation-guide.md` 的服务端实现契约。所有写命令都在 Writer 的单事务内把标准 op 追加进 `op_log`，客户端只需正常 pull 就能拿到结果，不需要额外数据通道。

### 19.1 任务树投影字段

工作区投影（`GET /v1/projections/{workspace_id}`）的每个任务新增以下只读字段，契约见 `shared/protocol/task_tree.schema.json`：

| 字段 | 含义 |
| --- | --- |
| `parent_task_id` | 原始父引用（字段级 LWW 胜出值），可为 `null` |
| `parent_id` | 投影后的有效父任务；无效边时为 `null` |
| `parent_status` | `null` / `ok` / `self` / `missing` / `tombstoned` / `cross_workspace` / `cycle` |
| `branch_enabled` / `effective_enabled` | 自身开关（缺省 `true`）/ 与全部祖先合成的有效状态 |
| `branch_order` / `branch_view_default` | 父详情中的位置 / 任务级默认视图 `list`、`graph` 或 `null` |
| `assignee_id` / `recurrence_run_id` | 负责人 / 来源轮次（只读，普通编辑不可改写） |
| `progress_done` / `progress_total` | 启用的直接子项进度：完整子任务按 `status=done`，清单步骤按 `done`；关闭项不计分母 |

环裁决规则：对组合后的候选图反复找环，每个环丢弃父字段写入键 `(physical_ms, counter, node_id, op_id)` 最小的边（平局以子任务 ID 收尾），被丢边的子任务 `parent_status = cycle`。三端以 `shared/testvectors/tree_structure.json`、`tree_cycle.json` 为一致性基准。

### 19.2 `POST /v1/tasks/{task_id}/promote-step`

把一个清单步骤原子提升为完整子任务。

```json
{ "workspace_id": "ws-1", "step_id": "step-1", "command_id": "cmd-uuid" }
```

行为：新建任务（文字、完成状态、`order`、`parent_task_id` 继承自原步骤），并从父任务移除 `__subtask` 元素。`command_id` 派生新任务 ID，重试同一命令返回同一任务（`created = false`）。步骤不存在 → `404 step_not_found`。

### 19.3 `POST /v1/tasks/{task_id}/delete-branch`

按两个选项删除任务分支。

```json
{
  "workspace_id": "ws-1",
  "mode": "promote",
  "command_id": "cmd-uuid",
  "expected_child_ids": ["task-a", "task-b"]
}
```

- `mode = promote`：只墓碑当前任务，直属完整子任务 `parent_task_id` 置 `null` 提升一级。
- `mode = cascade`：墓碑当前任务与整棵子树（单次上限 500 节点，超限 `400 tree_too_large`）。
- `expected_child_ids`：客户端提交时的预期直属子任务集合；与服务器当前树不一致 → `409 tree_conflict`。

### 19.4 模板

| 路由 | 说明 |
| --- | --- |
| `GET /v1/templates?workspace_id=` | 列出模板（含 `definition` 与 `revision`） |
| `POST /v1/templates` | 新建或覆盖模板；结构编辑带 `expected_revision`，过期 → `409 revision_conflict` |
| `POST /v1/templates/{template_id}/instantiate` | 原子实例化为任务树，返回 `root_task_id`；`command_id` 幂等；`reference_ms` 为相对日期基准；`activate=false` 整棵关闭 |
| `POST /v1/templates/{template_id}/copy` | 复制模板（新 `template_id`）；`command_id` 幂等；名称缺省为「原名（副本）」；**不复制**引用它的重演计划 |

模板定义（`definition`）格式：

```json
{
  "schema_version": 1,
  "root_id": "n0",
  "nodes": [
    { "node_id": "n0", "parent_node_id": null, "kind": "task", "title": "设备维护",
      "branch_enabled": true, "fields": { "due_at": { "kind": "relative", "offset_seconds": 172800 } } },
    { "node_id": "n1", "parent_node_id": "n0", "kind": "checklist", "text": "断电", "done": false, "order": 1 }
  ]
}
```

校验：单根、无环、父存在、深度 ≤20、节点 ≤200、定义 ≤64KB。时间三种写法 `{"kind":"unset"}` / `{"kind":"absolute","value":RFC3339}` / `{"kind":"relative","offset_seconds":N}`。任务节点允许的 `fields` 为 `notes`、`priority`、`start_at`、`due_at`、`remind_at`、`assignee_id`、`order`、`branch_order`。

完整任务节点可在 `fields` 外声明 `tag_ids`，值为当前工作区的附加标签 ID 列表。保存和生成时校验引用。生成的任务通过标准 `__tag` 操作关联标签。复制模板时，节点配置随新模板保存，已有重演计划继续指向原模板。

实例化的 `overrides` 可覆盖根任务的标题、备注和优先级。`skip_node_ids` 省略指定子项及其下级，`deactivate_node_ids` 对仍会生成的完整任务设置关闭状态，`activate_node_ids` 可启用模板中默认关闭的完整任务。同一节点同时出现在启用与关闭集合时，关闭优先。`activate=false` 对全部任务覆盖为关闭。覆盖项只影响本次实例，模板定义及修订保持原样。

### 19.5 重演计划

| 路由 | 说明 |
| --- | --- |
| `POST /v1/recurrence/schedule-preview` | 给有权查看工作区的用户计算未来最多 5 次定时点；不创建计划或轮次 |
| `GET /v1/recurrence/plans?workspace_id=` | 计划列表，含状态、原因、执行方、剩余额度、下次触发与已跑轮次 |
| `POST /v1/recurrence/plans` | 创建计划（`source_kind` = `template` / `snapshot` / `inline`） |
| `PATCH /v1/recurrence/plans/{plan_id}` | 按 `expected_revision` 更新配置 |
| `POST /v1/recurrence/plans/{plan_id}/status` | `{"action":"pause"}` 或 `{"action":"resume"}`；恢复只向前调度，本身不生成任务 |
| `POST /v1/recurrence/plans/{plan_id}/quota` | `{"extra":3,"resume":true}` 在历史累计量上追加额度 |
| `DELETE /v1/recurrence/plans/{plan_id}?workspace_id=` | 删除计划定义与控制记录 |
| `POST /v1/recurrence/plans/{plan_id}/run` | 手动触发一轮；`request_id` 幂等，重复提交返回原轮次 |
| `GET /v1/recurrence/plans/{plan_id}/runs?workspace_id=` | 历次轮次（新的在前） |
| `GET /v1/recurrence/requests?workspace_id=` | 整个工作区的手动请求，按 `plan_id` 分组返回；客户端列表页用它替代逐计划查询（`include_handled=true` 时含已处理请求） |

调度约定：五段式 Cron + IANA 时区，按本地时间求候选并持久化 UTC；夏令时跳过的本地分钟不生成，重复的本地分钟只取第一次；恢复点严格排他，跨过的定时点跳过且不补建；额度与截止同时设置时先达到者生效；成功生成整轮才计一次额度（`count_used`）。挂载分支关闭或目标删除时计划进入 `blocked`；执行方为 `device` 时当前服务端拒绝生成（`409 plan_executor_unavailable`）。

计划状态、额度、下次触发与执行版本会以 `recurrence_control` op 进入同步日志；该实体是保留实体，普通 push 写入一律 `reserved_field`，执行权不能通过 LWW 夺取。

Cron 预览接受 `workspace_id`、`cron`、`timezone` 与可选的 `count_limit` 和 `until_at`。服务端从当前时刻向前计算，截止时刻为排他边界，次数为零时返回空列表。响应包含计划时区 `timezone` 与带该时区偏移的 `occurrences`。预览列出符合规则的定时点，运行时仍由计划状态、执行权和跳过策略决定是否实际生成任务。

### 19.6 设备身份与执行方交接

| 路由 | 说明 |
| --- | --- |
| `POST /v1/devices/key` | 登记或轮换设备公钥（Ed25519，64 位十六进制）；设备须属于当前账号且未吊销 |
| `POST /v1/devices/challenge` | 取一次性挑战 `{nonce, expires_at_ms}`，5 分钟有效；要求已登记公钥 |
| `POST /v1/devices/prove` | 提交对 `"{device_id}:{nonce}"` 的 Ed25519 签名，返回 `proof_token`（10 分钟，`typ=device_proof`） |
| `POST /v1/recurrence/plans/{plan_id}/executor` | 执行方交接：`action` = `request` / `confirm` / `abort`，仅工作区 owner |

交接语义：`request` 把计划置为 `transferring` 并停掉调度（等待交接确认），`confirm` 才把执行方切到目标主体并把 `executor_epoch` 加一，`abort` 放弃交接。原执行方未确认前不会自动切换；只有 `confirm` 之后新主体才获得生成资格。

服务端只保存公钥，不持有可伪造的密钥：Ed25519 验签实现为纯 Python（`app/infra/ed25519.py`，对 RFC 8032 官方向量验证）。

### 19.7 设备提交轮次

```
POST /v1/recurrence/plans/{plan_id}/runs
Authorization: Bearer <access_token>
X-Device-Proof: <proof_token>
{ "workspace_id": "...", "trigger_kind": "cron", "trigger_key": "sched:1700000000000" }
```

服务端先验设备持有证明（`subject` 必须等于 access token 的用户，`device_id` 必须等于计划当前执行方），再按与服务器执行相同的校验与整轮生成流程提交；同一 `trigger_key` 重试返回原轮次。执行方为 `server` 的计划不接受设备提交，反之服务器也拒绝为 `device` 计划生成。

定时提交的 `trigger_key` 必须是 `sched:{当前 next_due_ms}`，服务端会比对调度水位，防止用旧触发点提前消耗额度；手动提交用 `manual:{request_id}`。

**离线候选**：请求可额外携带设备在本地展开好的任务树与 ID 映射：

```json
{
  "workspace_id": "ws-1",
  "trigger_kind": "manual",
  "trigger_key": "manual:req-1",
  "candidates": { "schema_version": 1, "root_id": "n0", "nodes": [ ... ] },
  "candidate_revision": 3,
  "id_map": { "n0": "local-task-a", "n1": "local-step-a" }
}
```

服务端会：用同一套 `validate_definition` 校验候选结构；模板来源时校验 `candidate_revision` 与当前模板修订一致（不一致 → `409 revision_conflict`，要求重新生成）；校验 `id_map` 的值合法、互不重复、未占用（否则 `409 candidate_conflict`）；采纳候选 ID 生成整棵树，因此重试仍然幂等。

### 19.8 工作区能力协商

```
GET /v1/workspace/capabilities?workspace_id=...
```

```json
{
  "workspace_id": "ws-1",
  "protocol": "1.0",
  "min_client_protocol": "1.0",
  "features": {
    "task_tree": true,
    "task_template": true,
    "recurrence_plan": true,
    "recurrence_device_execution": true,
    "tree_deletion_modes": true
  },
  "enforces_client_protocol": false
}
```

调用者必须是工作区成员（非成员 `403 workspace_access_revoked`）。默认 `enforces_client_protocol = false`：服务端不因客户端版本拒绝写入，旧客户端读到增强字段应按「未知字段忽略」处理。

工作区 owner 可以打开严格模式：

```
PATCH /v1/workspace/capabilities
{ "workspace_id": "ws-1", "feature_key": "task_tree", "enabled": true, "strict": true }
```

严格模式下能力协商返回 `min_client_protocol = "1.1"` 且 `enforces_client_protocol = true`；此后 `POST /v1/sync/push` 要求请求头 `X-Protocol-Version` 不低于 1.1，否则整请求 `426 client_upgrade_required`（缺该头按 1.0 处理）。未打开严格模式的工作区维持原行为。

### 19.9 v2 同步入口

`POST /v2/sync/push` 与 `GET /v2/sync/pull` 行为与 v1 等价，但 v2 客户端**必须**声明 `X-Protocol-Version`（缺省返回 `400 invalid_request`）。v2 pull 一定包含 `groups` 字段（可能为空数组），配合服务端的「页尾补齐整组」，客户端可整组安装后再推进游标。v1 继续保留逐条语义，供旧客户端使用。

严格模式（`workspace_feature.strict`）下，两个入口都要求协议版本不低于 1.1，否则 `426 client_upgrade_required`。

### 19.10 相关错误码

| `code` | 含义 |
| --- | --- |
| `invalid_parent` / `parent_cycle` | 父任务无效或形成环 |
| `reserved_field` / `reserved_source` | 保留字段或系统来源的普通写入被拒 |
| `task_not_found` / `step_not_found` / `tree_conflict` / `tree_too_large` | 任务树命令的拒绝 |
| `template_not_found` / `invalid_template` / `template_too_large` / `revision_conflict` | 模板相关 |
| `invalid_cron` / `plan_*` | 重演计划相关 |
| `invalid_public_key` / `device_key_missing` / `challenge_*` / `invalid_signature` | 设备身份与持有证明 |
| `transfer_in_progress` / `transfer_not_pending` | 执行方交接状态 |
