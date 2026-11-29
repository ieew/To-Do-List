# Web 面板 + 邀请制 + Web 待办（2026-11-29 修订版）

> **实施状态（2026-11-29）**：八步全部完成——迁移 0008（邀请制/管理员/token scope）、
> 邀请制注册与管理员 API（overview/users/invites/backup）、会话管理、投影读接口、
> MQTT over WebSocket 桥（`/panel/mqtt`）、面板 SPA（待办/通知/剪贴板/收件箱/设备/令牌/会话/管理）、
> 管理员页、Android/Windows 注册邀请码、文档更新。服务端全量测试通过（149 项）。

> 本计划替代上一版「/panel 单页面板」方案。变更点：
> 1. 面板不强制单页，拆分为多文件 SPA（共享登录态与导航），视觉统一走 `docs/design-tokens.md` 的浅色令牌，不再沿用旧 `dsh.html` 的深色。
> 2. 新增 **Web 版待办清单**：浏览器内即可浏览/新建/编辑/完成/删除任务，与 Windows/Android 通过同一 `op_log` 同步。
> 3. 其余（邀请制注册、管理员、令牌 scope）沿用已确认决策。

## 一、总体架构

```
/panel/  统一 Web 面板（同源静态资源）
├── 待办（Web 待办清单，新增）
├── 通知 / 剪贴板 / 收件箱 / 设备 / 令牌 / 会话（迁移自旧 /dsh/）
└── 管理（管理员：用户、邀请码、服务器、备份）
```

- Web 待办是**在线客户端**：读服务端投影 `GET /v1/projections/{workspace_id}`，写 `POST /v1/sync/push`（与桌面/手机同一协议）。
- 刷新靠 **MQTT 推送**：面板作为一台 MQTT 设备连 broker（MQTT over WebSocket，同源二级路径 `/panel/mqtt`，不占新端口），订阅自己的 `.../in` 主题；收到 `{"t":"sync"}` 即重拉投影。**不再轮询**。
- 离线缓存/本地投影不在本期（后续可在 IndexedDB 上叠加，不改变接口）。
- 旧 `/dsh/` 删除页面，改为 302 跳 `/panel/`（旧书签不 404，功能全部并入面板）。

## 二、视觉与布局（统一风格）

- 直接落地 `docs/design-tokens.md`：`--color-bg #F8FAFC`、`--color-card #FFFFFF`、主色 `#3B82F6`、完成色 `#10B981`、圆角 8/12/16、阴影 sm/md/lg、字号阶梯。面板 `static/tokens.css` 与 `windows/src/styles/tokens.css` 变量名保持一致，值一致。
- 布局沿用 S1：顶部栏 44px（站点名 + 当前用户 + 退出）+ 左侧栏 200px（导航 + 清单/标签）+ 主区卡片；待办页三栏（侧栏 / 任务列表 / 详情抽屉 320px），与 Windows 主界面同构。
- 不引入前端框架与构建步骤：原生 ES Module + CSS，服务端直接托管；禁止 CDN 依赖。

## 三、服务端改动

### 3.1 迁移 `server/app/db/sql/0008_panel.sql`

- `users` 加 `is_admin INTEGER NOT NULL DEFAULT 0`、`disabled INTEGER NOT NULL DEFAULT 0`。
- `invite_codes(code_id TEXT PRIMARY KEY, code TEXT NOT NULL UNIQUE, kind TEXT NOT NULL CHECK(kind IN ('long','short')), created_by TEXT NOT NULL, created_at TEXT NOT NULL, expires_at TEXT, used_by TEXT, used_at TEXT, revoked_at TEXT)`，索引 `code`、`created_by`。
- `dsh_apps` 加 `scope TEXT NOT NULL DEFAULT 'both' CHECK(scope IN ('notify','clipboard','both'))`、`token_prefix TEXT`。

### 3.2 邀请制

- `RegisterRequest` 增加 `invite_code: str | None`（`extra=forbid` 不变；Android 侧必须同步加字段，服务端新增字段不影响旧请求）。
- 注册在 Writer 事务内：校验邀请码（存在、未撤销、未过期、未使用）→ 占用（写 `used_by/used_at`）→ 建用户/工作区/成员关系。空库（无用户）免码，首个注册者 `is_admin=1`。
- 新错误码：`invite_required(400)`、`invalid_invite_code(403)`、`invite_expired(403)`、`invite_already_used(409)`、`account_disabled(403)`。
- 管理员引导：`TODO_SERVER_BOOTSTRAP_ADMIN`（用户名）启动时幂等提升；未配置则把最早注册用户提升为管理员。
- `get_current_user` 每请求查 `users.disabled`，禁用即 403 `account_disabled`。

### 3.3 管理员 API（JWT + is_admin）

- `GET /v1/admin/overview`：用户数、工作区数、op_log 行数、最近 seq、版本、备份状态。
- `GET /v1/admin/users`、`PATCH /v1/admin/users/{user_id}`（`is_admin`、`disabled`；禁止自禁、禁止降最后一个管理员 → `last_admin(409)`/`cannot_disable_self(409)`）。
- `GET/POST /v1/admin/invites`、`POST /v1/admin/invites/{code_id}/revoke`（列表含明文码、kind、创建/过期/使用信息）。
- `POST /v1/admin/backup` 允许管理员 JWT 或旧 `X-Admin-Token`（兼容）。

### 3.4 登录会话管理

- `GET /v1/auth/sessions` 返回当前用户 refresh token 家族（device_id、created/expires/last_used、是否当前）。
- `DELETE /v1/auth/sessions/{family_id}` 吊销整族；吊销当前会话允许，但前端随后跳登录。

### 3.5 Web 待办读接口（新增）

- `GET /v1/projections/{workspace_id}?completed_limit=5&completed_offset=0`（JWT）：校验成员关系后，从 `op_log` 取该工作区全部 op，复用 `app/core_domain/projection.py::build_projection` 生成 `{workspace_id, server_seq, lists, tags, members, tasks, completed_total, completed_limit, completed_offset}`。
- **已完成任务默认只返回最近 5 个**（按 `completed_at` 倒序）：`completed_limit` 默认 5、上限 200；「更多任务」按钮用 `completed_offset=5` 分页取剩余。服务端先全量投影再按 `status=done` 截取，接口不变。
- 数据量：生产当前 638 条 op / 56 任务，全量重建 <10ms；响应带 `server_seq`，前端拉取后与上次比较，未变则不重绘。
- 读接口只读，不写；写仍走 `/v1/sync/push`（actor=device 的 user，HLC 由浏览器生成）。

### 3.6 面板静态服务

- 新增 `server/app/features/panel/page.py`：`/panel/`、`/panel/index.html` 返回 `static/index.html`；`/panel/static/*` 用 `StaticFiles` 挂载（只读目录）。
- 删除 `server/app/features/dsh/page.py` 与 `dsh/web/dsh.html`，`/dsh` 与 `/dsh/` 改为 `RedirectResponse('/panel/')`。
- `main.py` 移除旧 page router 引用、挂新 router。

### 3.7 MQTT over WebSocket 桥（同源二级路径，不占新端口）

- amqtt 0.12.2 已支持 `external` listener（无端口）+ 公开 API `Broker.external_connected(reader, writer, listener_name)`；本地实验已确认可桥接（CONNACK `20 02 00 00` 正常）。
- `_broker_config` 的 `listeners` 增加 `"external": {"type": "external", "bind": "127.0.0.1:0"}`（external 不真正绑定端口，`bind` 只是避免被 amqtt 当作无效 listener 跳过）；启动后登记 `ExternalServer`，连接计数为 no-op。
- 新增 FastAPI WebSocket 路由 `GET /panel/mqtt`（同源、同端口、二级路径）：先校验 `Origin` 与 `Host` 同源，再用 Starlette WebSocket 包一层 `ReaderAdapter`/`WriterAdapter`（二进制帧缓冲、`send_bytes`、`close`），调 `runtime.attach_external(reader, writer)` → `broker.external_connected(..., "external")`，协程阻塞到连接断开。
- 鉴权仍在 MQTT CONNECT：`username=device_id`、`password=ticket`，完全复用 `DshBrokerPlugin` 与主题 ACL；WS 层只做同源校验与每进程连接数上限（默认 4）。
- 不新增依赖（`websockets` 已随 amqtt 安装），不加端口、不加反代规则：`/panel/` 从哪个地址访问，`wss://<同源>/panel/mqtt` 就自动可用。

## 四、Web 面板（`/panel/`）

文件：`panel/static/{index.html, tokens.css, app.css, core.js, auth.js, todo.js, notify.js, admin.js}`。

- `core.js`：API 客户端（login/refresh/logout/me/workspaces/projection/push/sessions/invites/admin）、localStorage 登录态、错误码→中文提示、`hash` 路由与导航渲染。
- `auth.js`：登录/注册（注册含邀请码输入；无邀请码时提示「需要邀请码，请联系管理员」）、错误展示。
- `todo.js`：Web 待办（见第五节）。
- `notify.js`：迁移旧 dsh 页面功能——发通知（0–7 级）、发剪贴板、收件箱（pull/ack 轮询）、设备列表/吊销、推送令牌（列表/创建/改名/scope/摘要/撤销）、登录会话。
- `admin.js`：管理员页（用户列表、禁用/启用、设/撤管理员、邀请码生成与列表、服务器概览、备份触发）。
- 导航按权限显示：非管理员看不到「管理」；未登录只显示登录页。

## 五、Web 待办（新增核心）

- 只读投影 + 写 op。视图规则移植 `windows/src/lib/store.svelte.ts` 与 `docs/task-time-and-scope-model.md`：
  - 侧栏：工作区切换（登录响应/`GET /v1/workspaces`）、清单（今天 / 全部 / 普通清单）、标签。
  - 分组：今天（未完成且已开始）/ 即将到来（未完成且未开始）/ 已完成；`hasStarted` 规则与桌面端一致（`start_at` 空视为已开始）。
  - 计数：今天=已开始未完成；全部=未完成；普通清单=全部任务；标签=全部任务。
- 功能范围（MVP）：
  - 任务：新建（标题 + 可选清单/日期）、完成/取消完成、标题就地编辑、删除、详情抽屉（标题、备注、开始/截止/提醒、优先级、清单、标签、子任务增删改勾选）。
  - 清单：新建、改名、删除（迁移任务到 `*-today`）。标签：新建、改名、显隐。
  - 搜索：当前工作区内按标题/备注过滤（本地）。
  - 不做：日历、统计、拖拽排序、便利贴、AI、历史时间线（列为后续）。
- 写入协议：每个动作构造 op 数组（`__created` 在前，字段 `set` 在后；标签 `add/remove __tag`；子任务 `add/remove __subtask` + `__subtask:<id>:text|done|order`），`POST /v1/sync/push`；`device_id` 与 HLC `node_id` 用面板设备 id（`web-<uuid>`，localStorage 持久化），HLC `physical_ms=Date.now()`、`counter` 本地单调递增。
- 刷新（推送，非轮询）：
  - 登录后 `POST /v1/dsh/devices/register`（`{device_id:"web-<uuid>", name:"Web 面板", platform:"web"}`）拿 `ticket`（60 分钟），设备列表现为「Web 面板」，可在面板里吊销。
  - 用自写极简 MQTT 3.1.1 over WS 客户端连 `wss://<同源>/panel/mqtt`（无第三方库，约 300 行：CONNECT/SUBACK/PUBACK/PINGREQ/DISCONNECT + 变长帧解析），订阅 `dsh/v1/<user>/dev/<device>/in`。
  - 收到 `{"t":"sync","seq":N,"ws":[...]}` → 若 `ws` 含当前工作区则重拉投影；本地 push 成功后也立即重拉（幂等）。
  - 断线指数退避重连，**重连成功后拉一次投影**；页面 `visibilitychange` 回到前台时拉一次；票据到期前（50 分钟）用 `/v1/dsh/devices/{id}/credential` 续期并重连。
  - 已完成任务：默认只拉最近 5 个（`completed_limit=5`），「更多任务」按钮按 `completed_offset` 续拉；任务总数/已完成总数在侧栏显示。
- 登录态：access token 内存 + refresh token localStorage（XSS 风险说明：本站无第三方脚本，可接受；退出即清空）。

## 六、Android / Windows 注册改邀请码

- Android：`Wire.kt` `RegisterRequest` 末尾加 `invite_code: String? = null`（`ignoreUnknownKeys=false` 只影响响应，请求加默认字段安全）；`AccountManager.register(...)`、`SettingsViewModel.login(...)`、`SettingsScreen.LoginDialog` 注册模式加邀请码输入框与校验；注册失败错误码映射中文。
- Windows：`types.ts AuthRegisterInput.inviteCode?`、`ipc.ts`、`commands.rs auth_register(invite_code)`、`sync/client.rs RegisterBody`、`SettingsOverlay.svelte` 注册表单加邀请码；Windows 本机不可构建，改完交 dsh-win 验证。

## 七、测试与验证

- 服务端 `pytest`：新增 `test_invites.py`（码生成/校验/一次性/过期/长期/空库免码/首注册管理员）、`test_admin.py`（用户禁用、管理员标记、last_admin、邀请码 API、overview）、`test_sessions.py`（列表/吊销/自会话）、`test_projections.py`（成员可读、非成员 403、投影与已有 testvector 一致、push 后立即可读、`completed_limit` 默认 5 与 offset 分页）。
- `test_mqtt_ws.py`：`Origin` 非同源拒绝（403）；无效 ticket 的 CONNECT 得到 `CONNACK 0x05`；有效 ticket 订阅 `.../in` 后，`publish_sync` 让客户端收到 `{"t":"sync","seq":N,"ws":[...]}`；断开后连接计数归零。
- `conftest.register_user` 改为先建管理员与会话、或用 `invite_code=None` 空库路径；`settings` fixture 补 `bootstrap_admin`。
- 面板静态页：`test_panel.py` 断言 `/panel/` 200、`/dsh/` 302、静态资源 200、未登录 API 401。
- Web 待办逻辑：把 `hasStarted/scopedTasks/groups/countForList` 抽成纯函数（`todo-core.js`），用 node 跑断言脚本（无需 DOM）。
- Android：`assembleDebug` + `testDebugUnitTest`（沿用既有环境变量，勿并行 Gradle）。
- Windows：人工审查 + dsh-win 构建验证。

## 八、风险与边界

- `GET /v1/projections/{workspace_id}` 全量重建：op 量增长到数万后需改为增量投影/快照；本期记录为已知限制（完成后默认 5 个的截取不减少服务端重建成本）。
- MQTT-over-WS 桥依赖 amqtt 的 `external_connected` 公开 API 与 `external` listener 的内部登记行为：升级 amqtt 时由 `test_mqtt_ws.py` 兜底；若未来 API 变动，退路是自己实现 WS→TCP 转发到 127.0.0.1 broker（仍不占对外端口）。
- 面板 WS 每进程限 4 条连接：超出拒绝（1013），多标签页共用一个连接或提示。
- 面板设备会出现在设备列表（`platform=web`）：属预期，正好让用户能看到/吊销「Web 面板」。
- 浏览器 HLC 依赖本机时钟：偏差过大服务端返回 `hlc_too_far_ahead`，前端提示并对齐 `server_hlc` 后重试一次。
- localStorage 存 refresh token 的 XSS 风险：面板不加载任何第三方资源；后续可改 HttpOnly cookie 会话。
- 旧 `/dsh/` token 设备继续可用，面板不改变 dsh 协议。
- 邀请码一次性 + 明文可查看：管理员面板需二次确认再展示/复制完整码。

## 九、实施顺序

1. 迁移 0008 + 邀请制注册 + 管理员引导 + 会话/管理员/邀请码 API + 测试。
2. 投影读接口（含 `completed_limit`）+ 测试。
3. MQTT over WS 桥（external listener + `/panel/mqtt` + WS 适配器）+ 测试。
4. 面板骨架（登录、导航、视觉令牌）+ notify.js 迁移 + 删除旧页。
5. Web 待办（设备注册/票据、自写 MQTT 客户端、core.js/todo.js、已完成默认 5 个）+ node 断言。
6. 管理员页。
7. Android / Windows 邀请码输入。
8. 文档（`docs/server-protocol.md`、`server/README.md`、`docs/ui-implementation-spec.md` 补 Web 端）+ 全量测试。
