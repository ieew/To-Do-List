# 待办清单 · To-Do List

一个**离线优先、多端实时协作**的待办清单：Windows 桌面端、Android 客户端、Python 同步服务端，外加一个跑在中文输入法里的推送/剪贴板插件。

- 数据以**只追加的 `op_log`** 为唯一事实来源，业务状态由确定性投影算出；合并只用字段级 LWW + 集合 OR-Set。
- 三端共用同一套 HLC 与投影规则，`shared/testvectors` 是跨端一致性基准。
- 新数据通道（dsh）统一了推送、提醒与剪贴板：`nudge → pull → ack`，MQTT 只做唤醒，数据库才是真相。
- 提醒支持提前量、免打扰、稍后提醒、补发；手机上与输入法插件共用**单一展示者**，不重复弹。

## 架构

```mermaid
flowchart LR
    subgraph Clients
        W[Windows<br/>Tauri 2 + Svelte 5]
        A[Android<br/>Compose + Room]
        I[输入法插件 dsh-kit<br/>Lua + dex]
    end
    S[同步服务端<br/>FastAPI + SQLite WAL]
    M[(内嵌 MQTT broker<br/>dsh/v1/...)]
    W -->|push/pull op_log| S
    A -->|push/pull op_log| S
    I -->|设备票据 pull/ack、剪贴板| S
    S -.->|nudge| M
    M -.-> W
    M -.-> A
    M -.-> I
    A <-->|ContentProvider<br/>授权/认领/任务面板| I
```

- **服务端**：唯一授权入口，按 op 的 HLC 时刻裁决成员角色；单进程 Writer 持有唯一可写连接，读走 `query_only` 连接池。
- **客户端**：所有写操作先落本地 `op_log`（单事务），再异步 push；pull 到的 op 幂等入库，投影随之更新。
- **输入法插件**：不持有账号密码，由 App 签发**设备级凭证**自主续期；剪贴板逻辑全部留在插件内（App 后台权限不足以持续监听剪贴板）。

## 目录

```text
server/        Python 3.12 + FastAPI + aiosqlite 同步服务端（op_log / 成员 / 快照 / dsh 推送）
windows/       Tauri 2 + Svelte 5 桌面端（主窗口、便利贴、日历、统计、AI、提醒、托盘）
android/       Jetpack Compose 客户端（多模块：domain/data/network/sync/dsh/reminder/feature-*）
ime-plugin/    中文输入法2 插件（dsh-kit）：推送 0–7 级、剪贴板同步、待办面板
shared/        protocol schema 与跨端 testvectors
docs/          协议、设计、UI 规格与交付清单（见下方索引）
plans/         产品与阶段计划
```

## 快速开始

### 1. 服务端

```powershell
cd server
py -3.12 -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -e ".[dev]"

$env:TODO_SERVER_JWT_SECRET = "<至少 32 字节随机串>"
uvicorn app.main:app --host 0.0.0.0 --port 8000 --workers 1
```

健康检查 `GET /v1/health`。**必须单进程**（启动时抢 `<db>.lock`）；配置项见 [`server/README.md`](server/README.md)。
要收推送还需让手机可达 MQTT 端口（默认 1883），并设置 `TODO_SERVER_DSH_MQTT_PUBLIC_HOST`。

### 2. Windows 桌面端

```bat
cd windows
npm install
npm run tauri dev        :: 原生窗口
npm run dev              :: 浏览器预览 http://127.0.0.1:1420
```

Release 构建与数据位置见 [`windows/README.md`](windows/README.md)。

### 3. Android 客户端

```powershell
cd android
.\gradlew.bat :app:assembleDebug
.\gradlew.bat --console=plain --offline :app:assembleRelease :app:testDebugUnitTest    # (推荐)构建 Release 版 app，产物 app\build\outputs\apk\release\app-release.apk
.\gradlew.bat test
```

一键构建稳定版（单元测试 → release 构建 → KSP 校验 → 正式签名验签 → 归档到 `android/dist`，含 `release-info.json` 与 `SHA256SUMS.txt`）：

```powershell
powershell -ExecutionPolicy Bypass -File tools\build-stable.ps1
# 或双击 android\tools\build-stable.bat
# 加 -Deploy 会在构建完成后询问当前无线调试 IP:端口 并安装到手机
```

真机联调时把服务器地址填成电脑内网 IP；明文 HTTP 已在 `network_security_config.xml` 放行。详见 [`android/README.md`](android/README.md)。

### 4. 输入法插件（可选）

```bash
# Linux / WSL
bash tools/build.sh
# Windows
powershell -ExecutionPolicy Bypass -File tools\build.ps1
```

部署：把 `out/dsh-kit.dex` 推到 `/sdcard/Documents/rime/scripts/`，再强停一次输入法。详见 [`ime-plugin/README.md`](ime-plugin/README.md)。

## 数据与同步模型（摘要）

| 概念 | 约定 |
| --- | --- |
| 唯一事实来源 | `op_log`（只追加，禁止物理删除；删除写 `__deleted` 墓碑） |
| 合并 | 字段级 LWW；集合字段用 OR-Set；全序由 HLC `(physical_ms, counter, node_id)` 决定 |
| 客户端写 | 单 Room 事务写 op → 触发同步；UI 不直接发 HTTP |
| 推送 | 每批 ≤500 op，先 push 后 pull；`server_seq` 为全局游标 |
| 冲突/授权 | 服务端按 op 的 HLC 时刻的成员角色裁决，被拒 op 标记 `rejected` 并排除出投影 |
| 测试基准 | `shared/testvectors/*.json` 三端共用；`core:domain` 有性质测试 |

## dsh 数据通道（摘要）

- 设备注册：`POST /v1/dsh/devices/register`（Bearer）→ `device_id` + 10 分钟票据 + MQTT 端点。
- 设备凭证：`POST /v1/dsh/devices/{id}/credential` 签发；`POST /v1/dsh/devices/refresh` 续期并**轮换**（无需账号密码）。
- 收消息：MQTT 只推 `{"t":"nudge"}`；客户端 `pull` → 应用 → `ack` → 推进本地游标。
- 剪贴板：默认 `clip_persist=false`，只走 MQTT 直传，设备离线即丢弃；剪贴板逻辑只在输入法插件内。
- 提醒去重：业务键 `(workspace_id, task_id, remind_at_ms)`；App 与插件通过 `dsh_claim` 表跨进程认领，只有一个 winner。

完整协议：[`docs/server-protocol.md`](docs/server-protocol.md) 第十五节；客户端协作：[`docs/android-ime-dsh-channel.md`](docs/android-ime-dsh-channel.md)。

## 复杂任务、模板与重演计划（摘要）

| 概念 | 约定 |
| --- | --- |
| 任务树 | 父子归属是 `task` 的字段（`parent_task_id`），不是新实体；解绑写 `null`，任务 ID、清单、日期、状态、提醒与历史都保留，子树跟随移动 |
| 清单步骤 vs 完整子任务 | 步骤仍是 `__subtask` 集合（`text/done/order`）；完整子任务与普通待办同一身份，可继续有子项；两者在父详情里混排，步骤排在同位置的完整子任务之前 |
| 分支启停 | `branch_enabled` 是节点自身开关，`effective_enabled = 自身 && 祖先`；关闭后仍可查看，但退出活动视图、进度与提醒 |
| 进度 | 只汇总启用的直接子项：完整子任务按完成状态、清单步骤按勾选；关闭项不计分母 |
| 环与无效边 | 投影期按父字段写入键丢弃成环的边，自引用/缺失/墓碑/跨工作区父边记录为 `parent_status` 并排除；不在历史里追加解绑 op |
| 模板 | `task_template.definition` 是版本化文档（单根、无环、深度与节点上限）；实例化在单事务内写完整棵树，时间支持 `unset / absolute / relative` |
| 重演计划 | 定义走普通同步；执行权、额度与调度水位只在服务端控制表串行推进；唯一键 `(计划, 定时点|请求ID)` 保证重试不出第二棵树 |
| 唯一执行方 | 服务器或一台指定设备；设备需登记 Ed25519 公钥并完成持有证明，交接必须 `request → confirm`，原执行方未确认前不自动切换 |

实现范围、验收命令与真实结果见 [`docs/complex-tasks-progress.md`](docs/complex-tasks-progress.md)，协议细节见 [`docs/server-protocol.md`](docs/server-protocol.md) 第十九章。

## 文档索引

> 32 份文档按「什么时候该读」分组。**只读你需要的那一组**，不要一次全读——
> 全部读一遍约 20 万字符，是改一行代码所需上下文的几十倍。

### 必读（任何改动前）

| 文档 | 内容 |
| --- | --- |
| [`docs/conventions.md`](docs/conventions.md) | 四端通用约定：分层、错误、测试、CI、命名。**与其他文档冲突时以它为准** |
| [`docs/design-tokens.md`](docs/design-tokens.md) | 颜色 / 间距 / 字号 / 圆角 / 动效，跨端一致 |

### 数据模型与合并语义（改 reducer、加字段、动 op 时）

| 文档 | 内容 |
| --- | --- |
| [`docs/collaboration-model.md`](docs/collaboration-model.md) | workspace / membership / 角色与授权裁决 |
| [`docs/subtask-model.md`](docs/subtask-model.md) | 子任务字段与合并规则 |
| [`docs/reminder-and-tag-model.md`](docs/reminder-and-tag-model.md) | 提醒调度、标签关联 |
| [`docs/task-time-and-scope-model.md`](docs/task-time-and-scope-model.md) | 开始时间 / 今天 / 全部 / 视图范围联动 |
| [`docs/server-protocol.md`](docs/server-protocol.md) | HTTP / MQTT 协议与 op envelope |
| [`docs/account-deletion.md`](docs/account-deletion.md) | 账号永久删除：删什么留什么、三步确认、last_admin 取舍 |

### 服务端（改 `server/` 时）

| 文档 | 内容 |
| --- | --- |
| [`docs/server-design.md`](docs/server-design.md) | 切片结构、单写连接模型、鉴权 |
| [`docs/reauth-recovery-protocol.md`](docs/reauth-recovery-protocol.md) | 重新登录与云端恢复协议 |
| [`docs/reauth-recovery-acceptance.md`](docs/reauth-recovery-acceptance.md) | 上述恢复流程的验收用例 |

### Android（改 `android/` 时）

| 文档 | 内容 |
| --- | --- |
| [`docs/安卓端设计文档.md`](docs/安卓端设计文档.md) | **索引页**，按任务分发到下面 4 份 |
| [`docs/android-core-domain-spec.md`](docs/android-core-domain-spec.md) | `core/domain` + `core/data`：硬约束、领域类型、Room Schema、事务语义 |
| [`docs/android-sync-integration.md`](docs/android-sync-integration.md) | 同步接入：wire 映射、网络层、令牌、`runOnce`、错误映射 |
| [`docs/android-frontend-spec.md`](docs/android-frontend-spec.md) | 模块依赖方向、状态分层、启动、Hilt、`SyncNotifier` 契约 |
| [`docs/android-ui-spec.md`](docs/android-ui-spec.md) | 屏幕清单、各页布局、状态文案、系统行为 |
| [`docs/android-ui-demo.html`](docs/android-ui-demo.html) | 可交互原型，视觉参考。双击打开 |
| [`docs/android-ime-dsh-channel.md`](docs/android-ime-dsh-channel.md) | App × 输入法通道委托与提醒去重 |
| [`docs/android-implementation-notes.md`](docs/android-implementation-notes.md) | 已完成 / 与规格的偏差 / 未完成。**动手前先看，避免重复讨论** |
| [`docs/android-ui-consistency-plan.md`](docs/android-ui-consistency-plan.md) | 界面一致性整改计划 |

### Windows（改 `windows/` 时）

| 文档 | 内容 |
| --- | --- |
| [`docs/windows-frontend-spec.md`](docs/windows-frontend-spec.md) | Tauri / Svelte / IPC 技术栈与状态分层 |
| [`docs/sticky-note-spec.md`](docs/sticky-note-spec.md) | 便利贴窗口生命周期与交互 |
| [`docs/client-sync-integration.md`](docs/client-sync-integration.md) | 客户端同步接入通用说明 |

### 输入法插件（改 `ime-plugin/` 时）

| 文档 | 内容 |
| --- | --- |
| [`docs/ime-push-client.md`](docs/ime-push-client.md) | 插件设计、L0–L4 分层、消息可靠性、排障顺序 |
| [`docs/dsh-push-reliability-design.md`](docs/dsh-push-reliability-design.md) | dsh 推送可靠性：判活、互斥、降级投递、自适应轮询 |
| [`docs/dsh-migration-progress.md`](docs/dsh-migration-progress.md) | dsh 迁移进度记录 |
| [`docs/dsh-handoff-prompt.md`](docs/dsh-handoff-prompt.md) | 交接提示词 |

### AI 功能（改 `core/ai` 或 AI 界面时）

| 文档 | 内容 |
| --- | --- |
| [`docs/ai-intent-contract.md`](docs/ai-intent-contract.md) | AI 意图契约 |
| [`docs/ai-local-integration.md`](docs/ai-local-integration.md) | 本地集成：密钥、撤销、入口 |

### UI 规格（跨端）

| 文档 | 内容 |
| --- | --- |
| [`docs/ui-implementation-spec.md`](docs/ui-implementation-spec.md) | 屏幕清单、组件规格、交互、文案、无障碍 |
| [`docs/ui-delivery-checklist.md`](docs/ui-delivery-checklist.md) | 交付清单与验收标准 |

### 过程与历史（一般不用读）

| 文档 | 内容 |
| --- | --- |
| [`docs/refactor-backlog.md`](docs/refactor-backlog.md) | 2026-12 全面诊断结论与重构积压。**接着做重构先读这份，不要重新扫代码** |
| [`docs/release-2026-11-stable.md`](docs/release-2026-11-stable.md) | 稳定版 2026-11 发版说明 |
| [`docs/archive/`](docs/archive/) | 已过时的过程稿（保留供追溯，不要当作现行规格） |

## 常用验证命令

| 端 | 命令 |
| --- | --- |
| 服务端测试 | `cd server; .venv\Scripts\python.exe -m pytest -q` |
| 服务端门禁 | `.venv\Scripts\python.exe -m ruff check app tests scripts` |
| Android 单测 | `cd android; .\gradlew.bat test` |
| Android KSP 自检 | `powershell -File scripts\verify-ksp.ps1 -Variants release` |
| Windows 前端检查 | `cd windows; npm run check` |
| Windows Rust 单测 | `cd windows\src-tauri; cargo test --lib --no-default-features` |
| Windows 端到端 | `npm run verify:sync` / `npm run verify:dsh` |
| 插件单测 | `bash ime-plugin/tools/test.sh`（纯 JVM） |

> Windows 构建建议设置 `CARGO_TARGET_DIR=%TEMP%\todo-target`，并让 WinLibs 的 `mingw64\bin` 位于 `PATH` 首位；仓库内 `target` 残留坏对象会导致链接失败。

## 版本与发版

- 标签按中文描述命名，当前稳定版：`稳定版-2026-11`。
- 发版说明见 [`docs/release-2026-11-stable.md`](docs/release-2026-11-stable.md)。
- 各端版本号：Android `0.1.0`（versionCode 1）、Windows `0.1.0`、服务端 `0.1.0`。

## 已知限制

- 提醒依赖进程常驻（Windows 需托盘常驻/开机自启；Android 受厂商 ROM 后台限制）。
- 手机剪贴板同步依赖输入法进程存活，App 自建通道只承担通知/提醒。
- dsh 消息默认 72 小时过期，长时间离线会丢弃过期提醒。
- AI 功能需要用户自备模型端点与 API Key。
- 重演计划的设备执行需要客户端持有 Ed25519 密钥；Android 仅在 API 33+ 提供系统 Keystore 生成能力，低版本设备只做计划管理与手动请求，不发放执行权。
- 重演轮次的提交仍由服务端在事务内生成任务树；设备端的离线本地生成与对账尚未实现。
