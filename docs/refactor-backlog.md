# 重构积压与诊断结论（refactor backlog）

> 本文是 2026-12 全面诊断的沉淀。四端共扫出 31 条 P0 级隐患，另有分层违规、巨型文件、死代码若干。
> 后续 AI 接手重构时**先读本文**，不要重新扫一遍代码——省下的 token 就是本文存在的意义。
> 每条都带文件:行号与证据；已核实的方向会标注「已亲测」。

## 一、当前进度（重构分支 `refactor/stability`）

| 项 | 状态 | 说明 |
| --- | --- | --- |
| 服务端提醒索引脱钩 | ✅ 已修 | 见 2.1 |
| 根目录 `data/` 未忽略 | ✅ 已修 | `.gitignore` 补 `/data/` |
| 安卓迁移测试缺失 | ✅ 已补 | 新增 `MigrationTest`（3 例）+ room-testing 依赖 + schema 挂测试 assets |
| 安卓 `attempts` 默认值不一致 | ✅ 已修（严重度已降级） | 见 2.2 |
| 安卓换账号备份失败仍清库 | ✅ 已修 | 3.1 |
| 插件单实例标志泄漏 | ✅ 已修 | 3.6，另修 requestReceiver 不注销 |
| 插件游标越过未落盘消息 | ✅ 已修 | 3.7 |
| 插件 Store 非原子写 / 损坏静默清空 | ✅ 已修 | 3.8，测试 95 → 100 |
| Windows 投影缓存死锁 | ✅ 已修 | 3.4，改为无锁原子标记（根治，未搬锁） |
| Windows `retry_rejected` 缓存不失效 | ✅ 已修 | 3.3，+ 新增 storage 测试 |
| Windows `pref/meta` 静默吞错 | 🟡 部分修 | 3.5，先消除静默；改签名待有编译环境 |
| 安卓 `notices` 零订阅 | ✅ 已修 | 3.2，接上常驻横幅 |
| 安卓架构门禁 C2 黑名单 | ✅ 已改白名单 | 见第四节，改完即抓出隐式时区依赖 |

## 二、已处理的条目与结论修正

### 2.1 服务端：提醒索引与「服务端生成 op」脱钩（真 P0，已修）

`apply_op_index` 原本只有两个调用点：`sync_push/usecase.py:72`、`auth/reauth.py:272`。
而服务端生成 op 的统一入口 `features/seed/usecase.py` 的 `append_server_op` 只调 `update_caches`。
历史恢复、成员变更、标签迁移全部走这条路径 → 这些 op 进了 `op_log` 却不进 `dsh_remind_index`。

**后果**：恢复后索引保留恢复前的 `remind_at`/`status`/`__deleted` → 已改期任务按旧时间提醒、
已删任务继续推送；且重启不自愈（`reminder.py` 的 `backfill_index` 见索引非空即 return 0）。

**修法**：在 `append_server_op` 里追回 `apply_op_index`，与 `insert_op` 同事务。
用函数内延迟导入打破 `seed → dsh.reminder → dsh.usecase` 的循环。
验证：服务端 186 项测试全过。

### 2.2 安卓：`dsh_inbox.attempts` 默认值不一致（**原判断有误，已降级为 P2**）

诊断原判：迁移 SQL 写 `DEFAULT 0` 但实体无 `@ColumnInfo(defaultValue)`，Room 迁移后比对 TableInfo
默认值 → 老用户升级抛 `IllegalStateException` 启动即崩。

**亲测澄清**：`dsh_inbox` 是 **v3 才新增的表**，`2.json` 里根本没有它。v2→v3 时这张表是迁移新建的，
旧版 APK 对它的默认值没有任何期望，Room 不会比对 → **那次崩溃不会发生**。
（验证方式：回退实体改动后跑迁移测试，测试依旧通过；查 schema 历史确认表是新增的。）

**仍保留的修复**：实体补 `@ColumnInfo(name = "attempts", defaultValue = "0")`，
实体 / 迁移 SQL / 导出 `3.json` 三处现已一致。这属于一致性收尾，不是救命修复。

**真正的收获**：安卓端迁移测试此前**完全缺失**（`core/data` 只有 `test/` 没有 `androidTest/`，
`room-testing` 在 `libs.versions.toml:51` 声明但零模块引用）。已补：
- `core/data/build.gradle.kts`：加 `testImplementation(libs.androidx.room.testing)`，`schemas/` 挂成 test assets
- `core/data/src/test/.../db/MigrationTest.kt`：v1→最新保数据、v2→最新默认值、迁移列结构比对
- 测试环境注意：Robolectric 要在 `user.home` 建下载锁文件，沙箱 HOME 只读会失败。
  已用 `TODO_TEST_HOME` 环境变量 + `testOptions.unitTests.all { systemProperty("user.home", ...) }` 绕开。

## 三、未处理的 P0（按建议顺序）

### 3.1 安卓：备份失败仍清库 + 提示文案条件写反（✅ 已修，commit 36f6fbc）
- `OpRepositoryImpl.kt:413-426` `backupDatabase()` 用 `runCatching{}.getOrNull()` 吞异常返回 null
- `OpRepositoryImpl.kt:377-389` 备份为 null 也不阻止后续，`:380-388` 照样 `deleteAll()`
- `feature/settings/SettingsViewModel.kt:372-378` 三元条件反了：
  `toast = if (path == null) "已导出备份" else "已导出备份：$path"` ← 失败时说成功
- **后果**：磁盘满/WAL checkpoint 失败 → 备份 null → 库被清 → 用户看到「已导出备份」→ 数据永久丢失
- 修法：`existing.isNotEmpty() && backup == null` 时拒绝清库并抛领域错误；文案条件改正

### 3.2 安卓：`notices` 流零订阅者（✅ 已修，commit c624174）
- `app/AppViewModel.kt:93-94` 定义 `notices`，全仓无任何收集点
- **后果**：`markRejectedAll` 的「你的修改未被服务端接受」100% 丢失；Channel 满后转发协程永久阻塞
- 修法：接上 UI 常驻横幅，或 Channel 改 CONFLATED/trySend 兜底

### 3.3 Windows：`retry_rejected` 不清投影缓存（✅ 已修，commit 6dca988）
- `commands.rs:1094-1108` 只把 `sync_state` 改回 pending，**没有** `clear_projection_cache()`
- 而 `storage.rs:255-260` 的增量查询是 `WHERE sync_state <> 'rejected'`，水位已越过这些行
- **后果**：点「重试被拒操作」→ 推送成功但本机投影永远缺这批数据（服务端有、电脑上看不到）
- 修法：`retry_rejected` 在 `with_db` 之后加 `state.clear_projection_cache()`

### 3.4 Windows：投影缓存锁与 db 锁反序 → 真死锁（✅ 已修，commit 6dca988）
- `commands.rs:96-97` 声明锁顺序「缓存 → 数据库」，但三条反序路径存在：
  `sync/engine.rs:288-299`、`sync/engine.rs:305-313`、`commands.rs:605-610`
- 它们持 db 锁时调 `clear_projection_cache()`（`lib.rs:56-60` 用阻塞 `lock()` 而非 try_lock）
- **后果**：同步线程持 db 等 cache，IPC/提醒线程持 cache 等 db → 全应用卡死
- 修法：清缓存挪到锁释放之后；或收敛成 `ProjectionService` 单一入口

### 3.5 Windows：`pref_get` / `meta_get` 吞掉所有 SQLite 错误（🟡 部分修，commit 6dca988）
- `storage.rs:597-606` `conn.query_row(...).optional().ok().flatten()` 把任何错误转成 None
- **后果**：一次读失败 → `load_session` 认为未登录（静默登出）；`cursor()` 返回 0 → 全量重拉
- 修法：改 `Result<Option<String>>`，只有 `NotFound` 才映射 None

### 3.6 ime-plugin：单实例标志泄漏（✅ 已修，commit a786c54）
- `Kit.java:91-98` 用 `System.setProperty("dshkit.kit.primary","1")` 判主实例，
  `shutdown()`（`:719-746`）只清 `INSTANCE`，**没有 `System.clearProperty`**
- `TodoOverlay.java:67-69` 的 `OWNER_KEY` 同构，同样漏清
- **后果**：升级 dex → `dsh_boot.lua:104` 旧实例 shutdown → 新实例读到残留 property → `primary=false`
  → `Kit.java:335` 整块跳过（session/clipSource/netWatcher/receiver 全不启动）→ 通道静默失效，
  而 `statusText()` 还显示「附加实例：网络/剪贴板/通知由主实例负责」
- 修法：`shutdown()` 里 `if (primary) System.clearProperty(...)`；两处都要改

### 3.7 ime-plugin：游标越过未落盘的消息（✅ 已修，commit a786c54）
- `Session.java:1096-1101` `queue.append` 失败只 `continue` 不 ack，但 `:1132` 仍把游标推到 `maxSeq`
- 服务端 `dsh/port.py:211-224` 的 `fetch_pending` 同时要求 `NOT EXISTS ack` **和** `seq > since_seq`
  → 游标过了就再也取不到，「等服务端补投」的注释是错的
- 修法：本页只要有一次 append 失败就整页不推进游标

### 3.8 ime-plugin：`Store` 非原子写 + 损坏即静默清空（✅ 已修，commit a786c54）
- `Store.java:43-45` `catch (Throwable ignored) { data.clear(); }` — 配置损坏就归零，不记日志
- `Store.java:93-118` `save()` 只 flush 无 fsync；删不掉 tmp 时直接覆盖原文件
- 19 处调用点全部忽略 `save()` 返回值
- 修法：损坏时备份为 `.corrupt-<ts>` 并记 ERROR；补 `getFD().sync()`；删不掉 tmp 就 abort

## 四、P1 与分层问题（择要，完整清单见诊断记录）

**分层违规（对照 docs/conventions.md）**
- windows：`reminder/runner.rs`、`dsh/worker.rs` 反向依赖 `commands` 层（API 层）；
  `services/` 是按技术层而非业务切片划分；`core_domain.rs:1081` 读物理时钟（违反 CI 门禁 §四-2）
- android：`SettingsViewModel` 直接 import `AuthApi` 与 `TodoDatabase.NAME`（UI 直连网络/数据库）；
  `core/*` 大量用 `api()` 而非 `implementation()` 是根因；
  ~~`TaskScoping.kt:71` `TimeZone.getDefault()` 违反纯数据结构要求，且门禁黑名单没覆盖~~
  **已修（commit 5a06835）**：门禁改白名单后立刻抓出这条 —— 真问题不是 `getDefault()` 本身，
  而是它被写成 `group`/`todayProgress`/`isWithinLocalDays` 的**默认参数**，
  5 处生产调用全靠默认值隐式读设备时区。现改为显式传入，并有专项门禁守住。
- server：6 份 `port.py` 除首行 docstring 外**完全相同**（已核实）；`features/seed` 承担 6 种职责成为事实上的横向层；
  `reauth*` 跨切片 import `sync_push` 的私有函数

**巨型文件（>600 行）**
windows：SettingsOverlay 2158（其中 846 行是 style）、store.svelte.ts 2074、storage.rs 1547、
core_domain.rs 1533、commands.rs 1403、AiIntentModal 1207、dsh/worker.rs 974
android：TasksScreen 892、DshManager 860、TaskDetailScreen 711
ime-plugin：Session.java 1387、TodoPanelView.java 1107、Kit.java 936
server：broker.py 714、dsh/usecase.py 589、auth/usecase.py 567

**死代码（已确认零引用）**
- ime-plugin：`EventBus` 整类 95 行（仅被 `new` 一次，零使用）、`HttpApi.retryable()`、
  `Levels.sound/vibrate/headsUp/visible`（只有测试引用——测试在测不存在的路径）
- server：`ENTITY_TYPES`/`OPERATIONS`/`SOURCES`、`RejectedOp`、`build_workspace_summaries`、
  `op_rows_to_wire`、`resolve_token`、`latest_task_fields`、`recent_fires`、`TicketError`
- windows：`recall_summary`、`clip_fp`、`current_workspace`、`utils.ts` 里约 11 个导出、`copyDraft`
- android：`VerticalDivider`、`DshInboxDao.purgeBefore`（定义了但零调用，导致表无限增长）、
  `TasksScreen.emptyTitle`（与局部变量逐字重复）

## 五、明确**不建议动**的部分（改了风险大于收益）

- **reducer 与 shared/testvectors 门禁**：四端一致性核心，是资产不是债务
- **服务端单写连接模型**（`db/writer.py`）：只加超时与停机排空，不要改成连接池
- **`_accept_op` 的校验顺序**：顺序带安全含义，重排会改变拒绝码、破坏客户端幂等重试
- **`Queue` 的 JSONL + fsync 设计**（插件）：比 SQLite 少一个加载失败点，不要改成数据库
- **`TrimeHost` 的全反射**：宿主版本碎片化，改成编译期依赖会引入风险
- **`TodoClient.dshClaimMessage` 的 fail-open**：宁可重复弹也不要漏，是产品决策
- **`syncTestVectors` + SHA-256 校验**（android）：精准解决三端漂移，机制值得保留
- **便利贴隐藏创建 + 换手、`sticky-drag.ts`**：记录的是试出来的平台行为
- **12 个 SQL 迁移文件**：已部署实例的 `schema_migrations` 会错位，不要合并或重排

## 六、环境约束（本机）

- **无 PowerShell**：windows 的 `verify:*.ps1` 全部跑不了；`npm run check`、`npm run build`、`npm test` 可用
- **Windows Rust 侧无法编译验证**：真正原因是**依赖源码缓存不存在**——`ai-core/target/debug/deps/*.d`
  记录依赖原本位于 `/usr/local/cargo/registry`，该路径现已不存在，`~/.cargo` 也为空。
  （此前记作「cargo 1.65 读不了 lock v4」并不准确：主 crate 的 `Cargo.lock` 是 v3，cargo 1.65 能读；
  只有 `ai-core/Cargo.lock` 是 v4。且 `CARGO_HOME` 可指向可写目录绕开只读 HOME。）
  结论不变：改动需在 Windows 机器上跑 `cargo test` 确认。
- **android 构建**：需 `DSH_KEYSTORE` 指向 `.toolchain/keystore/qianxue.jks`（`local.properties` 只配了密码）
- **Robolectric 测试**：需 `TODO_TEST_HOME` 指向可写目录，否则只读 HOME 建锁文件失败
- **server 门禁**：`pytest` 186 项全过；`ruff check` 目前 **70 个错误**（63 个 E501 行宽，集中在 `reauth.py` 29 处与 `test_reauth.py` 21 处）

## 七、验证基线

| 端 | 命令 | 当前状态 |
| --- | --- | --- |
| server | `.venv/bin/python -m pytest -q` | 186 passed |
| server | `.venv/bin/ruff check app tests scripts` | **70 errors（未修）** |
| android | `./gradlew test` | 通过 |
| android | `./gradlew :app:assembleRelease` | 通过（需 DSH_KEYSTORE） |
| windows | `npm run check` | 0 errors / 0 warnings |
| windows | `cargo test` | **本机跑不了**（cargo 太旧） |
| ime-plugin | `bash tools/test.sh` | 95 passed（需 AJAR 指向 android-37） |