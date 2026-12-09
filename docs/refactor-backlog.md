# 重构积压与诊断结论（refactor backlog）

> 本文是 2026-12 全面诊断的沉淀，并持续更新至重构进行中。
> 后续 AI 接手重构时**先读本文**，不要重新扫一遍代码——省下的 token 就是本文存在的意义。
>
> **当前状态速览**：P0 已全部修完；文档整理、死代码清理、分层修复、ruff 清零已完成；
> 巨型文件拆分做了 4 个、5 个已给出「不拆」的量化理由。
> **四端全绿，Android APK / Windows exe / 插件 dex 均已构建并校验（见 §7.1）。**
> **已于 2026-12-09 以 `--no-ff` 合并进 `main`（`187d73e`，保留 58 个提交）；
> 合并结果与 `refactor/stability` 头字节一致，`main` 上复验 server 186 + windows 33 通过。**
> **接手请直接跳到第零节「恢复点」**——那里有分支状态、四端验证基线与下一步方向。
>
> **重要提醒**：本文的诊断结论有多处在动手时被证伪或修正（已就地标注）。
> 例如 `Levels` 的四个方法、`retryable()` 的统一重试建议、Room 迁移崩溃、
> Rust 无法编译的真实原因。**不要把本文当作免检清单**，执行前仍需核实。

## 零、恢复点（压缩 / 换会话后**先读这一节**）

**分支** `refactor/stability`（`main` 未动）。压缩前的 HEAD 见 `git log -1`；本文写作时工作区干净。

### 四端验证基线（改动后逐项跑，数字对得上才算没退）

| 端 | 命令 | 基线 |
| --- | --- | --- |
| server | `cd server && .venv/bin/python -m pytest -q` | **186 passed** |
| android | `cd android && ./gradlew test --offline` | **178 passed**（需 `TODO_TEST_HOME`） |
| windows | `cd windows && npm test` | **33 项**（task-creation 12 + store 13 + selectors 8） |
| windows | `cd windows && npm run check` | **0 errors / 0 warnings** |
| ime-plugin | `bash tools/test.sh` | **95 passed**（需 `AJAR` + `JAVA_HOME`） |
| ime-plugin | `bash tools/e2e.sh` | **全绿**（需 `PY` 指向 `server/.venv`，见第六节） |

环境变量的完整跑法见**第六节**，别自己猜——`XDG_DATA_HOME`、`AJAR`、`PY` 三个坑每次重搭都要重踩。

### 这一轮已交付（50 个提交，均在本分支）

- **P0 全修**：服务端提醒索引脱钩、安卓备份失败仍清库、插件单实例泄漏 / 游标越过未落盘消息 /
  Store 非原子写、Windows 投影缓存死锁 / `retry_rejected` 缓存不失效。
- **文档与死代码**：安卓端设计文档 -98%、README 索引 14→31、四端死代码清理。
- **分层**：安卓 8 模块补 `core:domain` 显式依赖 → `api()` 收敛为 `implementation()`（9 处只留 2 处真 API 面）；
  设置页不再直连 `AuthApi` / `TodoDatabase.NAME`。
- **插件**：修好自 2026-11-23 起失效的 E2E（Session 首次有行为网）；
  按原始设计接通应用令牌，修复「测试通知」失效。
- **巨型文件**：SettingsOverlay 2158→397、AiIntentModal 1207→1031、Session 1399→1377、
  store.svelte.ts 2072→1952（计算层剥出到 `lib/selectors.ts`）。
- **ruff 归零**：70 → 0。其中 7 个不是格式问题（未用变量、裸 `except: pass`、
  测试里阻塞事件循环的 `time.sleep`），见第十一节 C。

### 下一步的三个方向（按可执行性排序）

1. **Windows 线（本机已能自验编译，不再需要你的环境）**：A3 消除 `reminder/runner.rs`、
   `dsh/worker.rs` 对 `commands` 的反向依赖；`storage.rs` / `core_domain.rs` / `commands.rs`
   三个巨型文件拆分；`pref_get`/`meta_get` 改 `Result<Option<String>>` 签名。
   验证手段是 `cargo xwin check --all-targets` + 出 exe，**但不能跑 `cargo test`**（详见 §六）。
2. **需先定设计意图**：`features/seed` 的 6 种职责怎么切；`button-secondary` / `field-input-sm`
   的视觉意图（全仓无定义的既存问题）。
3. **已由你决定推到重构之后**：「应用凭证」管理界面（服务端 `GET/DELETE /v1/dsh/apps` 齐全但无 UI）。

### 不要重做的事（都试过并留下了理由）

- 让 `/push` 接受设备票据 → 服务端有断言守着这条边界，属产品决策；
- 合并服务端 6 份 `port.py` → 有意的依赖倒置；
- 重排 12 个 SQL 迁移文件 → 已部署实例的 `schema_migrations` 会错位；
- 按「搬方法」继续拆 `Session.java` / `TodoPanelView.java` / store 的状态动作层 → 判据见第十节。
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
| 文档整理 | ✅ 已完成 | 见第八节，安卓端设计文档 -98%，README 索引 14→31 份 |
| 死代码清理（四端） | ✅ 已完成 | 见第九节。多处在清理时修正了原诊断 |
| 巨型文件拆分 | 🟡 4 已拆 / 1 评估不拆 / 3 待环境 | SettingsOverlay 2158→397、AiIntentModal 1207→1031、Session 1399→1377、store 计算层剥出；`TodoPanelView` 评估不拆；3 个 Rust 巨型文件留到 Windows 环境，见第十节 |
| 插件 E2E 失效（自 2026-11-23） | ✅ 已修 | 2889d4c，Session 首次有可通过的行为网 |
| 插件「测试通知」失效（既存） | ✅ 已修 | bb8f001，按原始设计接通应用令牌；E2E 有新断言 |
| 安卓 `api()`→`implementation()` | ✅ 已修 | 18968a9，暴露 2 处隐式依赖；见七点三 |
| 安卓 `SettingsViewModel` 直连网络/DB | ✅ 已修 | c6189d9；见七点三 |
| windows 逆向分层依赖 | ⏳ 待做 | 本机无法编译 Rust；见七点三 A3 |
| store 行为测试（拆分前置） | ✅ 已补 | 09cbaf2，13 项 |
| store 拆分（计算层） | 🟡 第一刀完成 | 41ce01b，17 组派生 getter → `lib/selectors.ts`；store 2072→1952；测试 13→21 |
| store 状态/动作层 | ⏸ 不再按同法搬 | 判据见第十节第三个案例 |
| ruff 70 个错误 | ✅ 已清零 | 63 处断行（84aa02d）+ 7 个实质问题（4dbc1b5）；见十一节 C |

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

## 三、P0 条目明细（**已全部处理完**，保留供追溯）

> 下列各条均已修完并提交，保留原因：每条都记录了「症状 → 根因 → 修法」，
> 其中多处结论在动手时被修正（见条目标注）。后续若遇同类症状可直接对照。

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

**巨型文件（>600 行）** —— 以下为诊断时行数，✅ 为已拆分项
windows：~~SettingsOverlay 2158~~ ✅ 现 397、store.svelte.ts 2071、storage.rs 1594、
core_domain.rs 1542、commands.rs 1411、AiIntentModal 1207、dsh/worker.rs 974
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
- **Windows Rust 侧：已打通交叉编译（2026-12 更新，原「无法编译」结论作废）**

  本机有现成镜像 `todo-windows-cross:rust1.95-xwin0.23.1`（rustc 1.95 + cargo-xwin 0.23.1 +
  clang 14 + lld-link + llvm-rc + node 24，msvc target 标准库已预装）。**能编译，不能运行**：

  | 能做 | 做法 |
  | --- | --- |
  | 全目标类型检查 | `cargo xwin check --all-targets --target x86_64-pc-windows-msvc` |
  | 出 release exe | `bash windows/build-linux.sh --exe-only`（或 `build-docker.sh --exe-only`） |
  | **不能**跑测试 | 产物是 Windows PE，本机无 wine —— `cargo test` 仍跑不了 |

  **三个坑**（踩过，别再踩）：
  1. 必须用 `cargo xwin check`，不能裸 `cargo check --target ...`——后者不注入 MSVC 环境，
     cc crate 会去找 `lib.exe` 并失败（`failed to find tool "lib.exe"`）。
  2. 容器内 `HOME` 必须写成**容器内路径**（`/work/home`），不能写成挂载源在宿主上的绝对路径，
     否则以 uid 1000 运行时会 `mkdir /home/qianxue: Permission denied`。
  3. `tar` 同步源码排除要写 `--exclude=target`（不带 `./` 前缀）。写成 `--exclude=./target` 只排顶层，
     `src-tauri/target` 会漏网，然后是满屏 `Cannot open: Permission denied`。

  **缓存挂载**（否则每次重下 1.2G MSVC CRT，约 6 分钟）：
  ```
  -v $REPO/.toolchain/win-build/cargo:/work/cargo   # CARGO_HOME
  -v $REPO/.toolchain/win-build/cache:/work/cache   # XDG_CACHE_HOME，cargo-xwin 缓存在这
  -v $REPO/.toolchain/win-build/build:/work/build   # 源码副本 + target（增量编译）
  ```
  脚本已固化在 `.toolchain/win-build/{run.sh,check.sh}`。首次 release 全量约 4 分钟，
  增量 1 分钟内。走代理（`--network host` + `127.0.0.1:7890`）比直连快一个量级。
- **android 构建**：需 `DSH_KEYSTORE` 指向 `.toolchain/keystore/qianxue.jks`（`local.properties` 只配了密码）
- **Robolectric 测试**：需 `TODO_TEST_HOME` 指向可写目录，否则只读 HOME 建锁文件失败
- **插件 e2e**：`PY=<repo>/server/.venv/bin/python AJAR=<android.jar> PATH=<jdk>/bin:$PATH`
  再跑 `bash tools/e2e.sh`。脚本会自起服务端（:8099）+ broker（:18899）。
  注意 `e2e.sh` 默认 `PY=$REPO/.venv`，而本仓的 venv 在 `server/.venv`；
  `TMPDIR` 也要指到可写目录。
- **android 编译**：`XDG_DATA_HOME` 需指到可写目录，否则 Kotlin daemon 写
  `~/.local/share/kotlin/daemon/*.tmp` 会报 Read-only file system（不影响结果，但刷屏）。
- **server 门禁**：`pytest` 186 项全过；`ruff check` **0 错误**（2026-12 已清零）

## 七、验证基线

| 端 | 命令 | 当前状态 |
| --- | --- | --- |
| server | `.venv/bin/python -m pytest -q` | 186 passed |
| server | `.venv/bin/ruff check app tests scripts` | **0 errors** |
| android | `./gradlew test` | **178 tests, 0 failures** |
| android | `./gradlew :app:assembleRelease` | 通过（需 `DSH_KEYSTORE`；APK 15.5MB，v0.1.68） |
| windows | `npm run check` | 0 errors / 0 warnings |
| windows | `cargo xwin check --all-targets` | **通过**（msvc target，含两个集成测试） |
| windows | `bash windows/build-linux.sh --exe-only` | **出 exe 成功**（见 §六） |
| windows | `cargo test` | **本机仍跑不了**：产物是 Windows PE，无 wine |
| ime-plugin | `bash tools/test.sh` | 95 passed（需 AJAR 指向 android-37） |
| ime-plugin | `bash tools/e2e.sh` | **E2E 全绿**（含应用令牌推送、剪贴板双向；见第六节跑法） |

### 7.1 当前产物与交付方式（2026-12-09 全绿一次）

四端同时跑过，全部与基线一致，无退化：

| 产物 | 路径 | 大小 | 校验 |
| --- | --- | --- | --- |
| Windows exe | `.toolchain/win-build/out/todo-windows.exe` | 20,413,440 | `008d4bde…0796` |
| Android APK | `.toolchain/dist/todo-android-0.1.68-release.apk` | 15,532,787 | `3203eaa3…66c4` |
| 插件 dex | `.toolchain/dist/dsh-kit.dex` | 396,992 | `74df1d3b…06c1` |

插件 dex 的构建要点：`build-linux.sh` 需要 `AJAR`（android.jar）和 `R8`，
本机没有 `/tmp/r8.jar`，用 SDK 自带的 D8：
`R8=.toolchain/android-sdk/build-tools/36.0.0/lib/d8.jar`（脚本用 `java -cp "$r8" com.android.tools.r8.D8`，
所以给 jar 而不是可执行文件）。
产物**必须叫 `dsh-kit.dex`**（部署路径 `/sdcard/Documents/rime/scripts/dsh-kit.dex` 是固定的，不能改名）。
**升级 dex 后必须强停一次输入法**：工具页每次打开都新建 DexClassLoader，
旧会话仍持有旧代码，不重启会看到「新 dex 旧行为」的假象。

**交付通道**：本机装了 `fnos-cli` 技能（`~/.dsh/skills/fnos-cli`，profile `home`，
目标 `localhost:5666`，HTTP——**不是 5667，那是 HTTPS 前端，配 http 会拿到 400 HTML**）。
产物上传到 `/vol3/1000/同步文件`，因为宿主就是飞牛本体，上传后可**直接 `sha256sum` 落盘文件**
比对，不必走下载链接（CLI 的 download-uri 已脱敏为 `[REDACTED]`）。

卷结构备忘：`/vol2`（重要数据、docker）、`/vol3`（Photos、同步文件、文档、百度网盘）、
`/vol4`（下载、Music、Movie）。**`/vol1` 不存在**，`file ls /vol1` 报 errno 65280。


## 七点三、分层修复（进行中，压缩后从这里继续）

### 已完成

**安卓：为 8 个模块补齐 core:domain 显式依赖**（✅ 已提交 e5f7ce2）
`core/ai`、`core/reminder`、`core/sync`、`feature/calendar`、`feature/detail`、
`feature/settings`、`feature/stats`、`feature/tasks` 都在用 `core.domain` 的类型
（`TaskItem` / `TagItem` / `Fields` 等），但没有一处声明 `core:domain` ——
它们全靠 `core:data` 的 `api(project(":core:domain"))` 传递拿到。
已在各自 `build.gradle.kts` 的 dependencies 里补 `implementation(project(":core:domain"))`。
验证：`:app:compileDebugKotlin` 通过。

**A1. `api` → `implementation`**（✅ 已提交 18968a9）

9 处 `api(project(...))` 里只有 **2 处必须保留**：
- `core/data` → `core:domain`：`OpRepository` 公开签名含 `Op` / `Hlc`
- `core/designsystem` → `core:domain`：`TaskRow(task: TaskItem, ...)` 参数就是 domain 类型

其余 7 处已改 `implementation`：`core/ai`、`core/dsh`×2、`core/network`、`core/reminder`、`core:sync`×2。

**一个被编译结果证伪的假设（重要）**：动手前我推断「这些 api 是因为 Hilt `@Inject`
构造参数会把类型暴露给下游，故必须 api」。实测**不成立**——`app` 与各 feature 模块都
自己声明了所需 core 模块，改完直接编译通过。原诊断「api 滥用是根因」方向是对的。

**编译暴露的两处真实隐式依赖**（改动前完全不可见）：
1. `core/reminder` 用 `DshMessage`（network 类型）却从未声明 `core:network`，
   一直靠 `core:dsh` 的 `api(project(":core:network"))` 传递。已补声明。
2. `feature/settings` 用 8 处 network 符号却从未声明 `core:network`（其中就有
   `SettingsViewModel` 直接注入 `AuthApi`，正是 A2 要修的问题）。已补声明。

顺带删掉 `ApiFailure.toDomainError()`：全仓零调用的死方法，也是 `core:network`
唯一暴露 domain 类型的理由。

验证：`:app:compileDebugKotlin` 通过；`./gradlew test` **178 项 0 失败**（与基线一致）。

**A4. Session.java（1399 行）拆分评估：只做值对象提取，不再往下拆**

先量化再动手：统计 84 个方法各自引用多少个 Session 字段。结论与直觉相反——
只有 25% 的方法引用 ≥5 个字段，多数是 1–3 个；但**行数主体集中在 4 个巨型方法**：
`pullNow` 129 行/16 字段、`attempt` 72/10、`ensureDevice` 60/9、`onMessage` 63/4。
它们直接读写 `device`/`access`/`pulling`/`cursor`/`replayAcks`/`online` 等十几个
volatile 字段，并回调 `ensureToken`/`scheduleReconnect`/`fireStatus`。搬进新类必然要
带回 6–8 个回调口子——那是把耦合形式化，不是降耦。

**已做**：提取 `SessionPreferences`（提交 8af14e5），5 个易变字段收成 1 个不可变引用，
顺带消掉「开关已更新、时段还是旧值」的中间态。1399 → 1377 行。

**不做**：其余部分不宜按「搬方法」拆。要再降行数必须重新设计状态机，属行为改造。

### 下一步（按顺序）

**A2. 设置页不再直连网络 API 与数据库文件名**（✅ 已提交 c6189d9）

两处越层依赖与处理：
- 注入 `AuthApi` 直接 `apiCall(json){ authApi.health() }` → `AccountManager.checkHealth()`，
  返回同步层自己的 `HealthSnapshot(status, dbSeq)`。UI 不再认识 `AuthApi`。
- 全限定名读 `TodoDatabase.NAME` 拼数据库文件名 → `OpRepository.databaseSizeBytes()`，
  Impl 用已注入的 context 读主库与 `-wal`（WAL 里是未 checkpoint 的数据，漏掉会低估）。

顺带清掉因此失效的注入与 import：`AuthApi`、`json`、`context`、`apiCall`。

**原计划「A2 完成后回收 feature/settings → core:network」经实测不成立**：它仍在用 6 个
network 符号（`ApiResult`/`BaseUrl`/`ServerConfig`/`SessionManager`/`RecoveryChoice`/
`RecoveryConflict`）。这些属于设置页固有职责面，继续下沉需要重设计 session 与 recovery
门面，风险大于收益。**保留该依赖**。

2. windows：`reminder/runner.rs`、`dsh/worker.rs` 反向依赖 `commands` 层（API 层）。
   注意本机无法编译 Rust，改动需在 Windows 上 `cargo test` 确认。

### 已否决的一条（不要再试）

**服务端 6 份 `port.py` 不是重复，不要合并。**
诊断记录说它们「除首行 docstring 外完全相同」——属实（实测 5 份字节级一致，
`sync_push` 版多两个 import）。但这是**有意的依赖倒置**：`server-design.md` §二 明确
要求「每个功能目录含 handler / usecase / port / schemas」，且每个 slice 只 import
**自己目录**的 `ServicesPort`（已逐一确认）。合并成公共端口会让所有切片耦合到同一个
定义上，任一slice 加依赖都要改公共文件，耦合反升。**保持现状。**

## 七点四、业务完整性评估（本轮重构后专项核查）

用逐字节比对而非目测，结论：**业务逻辑零损失，但发现并修掉了 3 个自身引入的缺陷**。

### 比对方法（可复现）

1. **DOM 逐行比对**：把 9 个面板的 markup 从当前文件里取出，与 `3a21930`（重构前）
   对应区段做归一化 diff（剔除注释、归一空白、应用已知重命名、双侧剥掉外层容器）。
   **结果：9/9 完全一致，共 831 行 DOM 与全部表达式逐行相同。**
2. **脚本区比对**：旧版 20 个函数 / 31 个 state，当前父组件 + 9 面板合计**仍是 20 / 31**，
   零缺失（`lastSyncedText` 已改名 `formatSyncTime` 移到 utils.ts，实现逐字相同）。
3. **CSS 比对**：旧版 115 条选择器逐条检查主体类名，仅 `invite-btn` / `role-badge-lg`
   消失——经查它们在重构前 markup 使用数就是 **0**，属既存死样式。
4. **IPC 契约**：Rust 注册 71 个命令，TS 绑定 71 个，双向零差异；前端 60 个 `ipc.xxx()`
   调用全部存在；2 处裸 `invoke()` 也都在注册表内。

### 发现并修掉的 3 个自身缺陷

1. **收件箱清理会误删未过期消息**（commit 496d169）。我按「received_at 早于 7 天就删」
   实现，但服务端允许 `ttl_s` 长达 **30 天**（`schemas.py` 的 `le=30*24*3600`）。
   改为 `expires_at <= now`。**对照验证**：把查询临时改回旧写法，新写的测试立刻 FAILED；
   还原后通过——证明测试真能抓到这个缺陷，不是永远绿的空测试。

2. **同步告警横幅压住顶栏**（commit 7884380）。我用 `align(TopCenter)` 做 Box 覆盖层，
   而同级兄弟就是 TasksScreen 的 TopBar，Compose 按声明顺序绘制 → 横幅挡住工作区切换、
   搜索、AI 入口。改为 Column 首行插入式布局，把内容往下推。

3. **`RejectedOp` 被删成半残类**（commit 8732ee2）。删除脚本按「签名行」定位，只删掉了
   `@dataclass` 装饰器，留下裸类 + `field(default=None)`。该文件仍能 import，
   但一实例化就 `TypeError`；因全仓无人调用，测试全绿、问题完全无声。
   **比原样保留或彻底删除都更糟**。已彻底移除，并用 AST 扫描确认无其它同类结构。

### 有意的行为变化（非回退）

| 变化 | 说明 |
| --- | --- |
| 换账号备份失败时拒绝清库 | 原会静默丢数据并显示「已导出备份」，现抛 `BackupRequiredException` 并提示原因 |
| sync 表单状态随面板切换重置 | 原只在打开设置时重置；现在切走再回来会重建，密码不残留 |
| 收件箱按过期时间清理 | 原无任何清理（表无限增长），现有清理且不误删 |
| 服务端生成的 op 进提醒索引 | 原只在 sync_push / reauth 两条路径维护索引，restore / 成员变更 / 标签迁移全漏 |

## 七点五、两条诊断结论的修正（重要，别再重复纠结）

### `core_domain` 读物理时钟：不是 bug，是误伤

`core_domain.rs:1081` 的 `Local::now()` 曾被记为「导致投影输出非确定性，违反 CI 门禁 §四-2」。
实际核查：该值只传给 `build_history`，用于 `time_label()` 渲染「3 分钟前」「10月24日 18:00」，
**不参与任何合并裁决**。conventions §四-2 的原话理由是「HLC 的物理分量只能来自传入的
HLC 结构」——约束的是裁决确定性，这里属于误伤。

投影的数据部分对同一份 op 序列仍完全确定；只有相对时间文案随「现在」变化，这是有意设计
（历史列表要显示多久之前）。

**没有为此改动 12 处签名**（`from_state` + `Projection::build` + `cache.project` 共 6 个生产
调用点、6 处测试），因为：
1. **本仓库没有 CI 配置，`tools/` 下也没有时钟检查脚本**——这条约束纯靠人工遵守，
   改成形式合规并不能带来实际保护；
2. 本机无法编译 Rust（依赖缓存缺失），12 处签名改动的验证风险高于收益。

已在代码处加注释说明用途与边界，并留 TODO 说明若将来要为 history 文案写确定性测试
该怎么做。

### Room 迁移 DEFAULT 不一致：原判断为假（见 2.2）

同理，那条 P0 经实测不成立，已降级。**本文的诊断结论不要当免检清单**。

## 八、文档整理（✅ 已完成）

**安卓端设计文档.md 149941 → 2702 字符（-98%）**
- 原文 3063 行里，第 5–2297 行是与 `android-ui-demo.html` **完全相同**的 HTML 副本
  （114537 vs 114518 字符，diff 只差外层围栏与末尾换行）——纯重复，删掉不丢信息。
- 第 2298 行之后是 4 份子规格，但文中引用的 `docs/android-core-domain-spec.md` 等
  **文件根本不存在**，正文只活在这份 md 的嵌套代码块里，与「本文件是唯一权威」自相矛盾。
- 已按原文自己的编号拆成 4 份独立文件，逐份 diff 校验与原文一致；主文档改为索引页。

**ui界面文档体系盘点.md 归档到 docs/archive/**
它是生成过程稿：第 46 行后整段内嵌 design-tokens / ui-implementation-spec /
ui-delivery-checklist 三份文档正文。实测独立文件已分别覆盖其 82% / 66% / 44%，
且更完整（盘点稿引用的 todo-app-plan.md 已不存在）。

**README 文档索引 14 份 → 31 份全覆盖**
原先 18 份未被索引，含 `conventions.md`（冲突时以它为准）与 `android-implementation-notes.md`。
文档存在但查不到等于不存在。新索引按「何时该读」分组，并写明只读需要的那一组
（全读约 20 万字符，是改一行代码所需上下文的几十倍）。

校验手段：31 份 0 份未索引、39 个链接 0 失效、全仓代码与文档间 0 处失效引用。

## 九、死代码清理（✅ 已完成，含原诊断修正）

**清理时发现的三处诊断偏差，比清理本身更有价值：**

1. `Levels.sound/vibrate/headsUp/visible`（插件）——原记「测试在测不存在的实现路径」。
   实际这些方法确有实现、测试也确实在测。真问题是**产品代码从不调用**：
   通知行为由 `NotifySink` 用 Android 通知通道表达（各带 IMPORTANCE 与声音震动设置），
   比在 Java 层再算布尔值更贴近系统行为；`visible()` 更是恒返回 true 的占位。

2. `HttpApi.retryable()`（插件）——原记「Session 三处手写重试判断应统一」。
   实际那些判断各处理不同语义：401 重新认证 / 0,500 网络重试 / 409 设备凭证失效 /
   404,409 放弃。**不是同一逻辑的重复，强行统一会破坏语义**。故只删死方法。

3. Windows 的 `recall_summary` 在当前代码中**已不存在**。照单执行会白费功夫——
   清死代码必须重新确认引用，不能只信文档。

**一处不是删除而是接上调用**：`DshInboxDao.purgeBefore`（安卓）只声明、零调用，
意味着 `dsh_inbox` 只增不减（拉取约 20 秒一轮，长期运行会长到几十万行）。
已在落库后调用，保留窗口取 7 天（远大于 24h TTL，既防膨胀也留排查证据）。

**服务端**删 10 处。其中 `ENTITY_TYPES`/`OPERATIONS`/`SOURCES` 看着像校验保护，
实际校验走 `_SCALAR_RULES`/`_COLLECTIONS`，从未被读——比没有更危险的「看起来有保护」。
`TicketError` 的 docstring 写着「与过期、签名不符区分开，方便排查」，
但该文件一个 `raise` 都没有，即从未真正抛过。

**删除公开方法时的连带失败（2026-12 补记）**：删掉 `Levels.sound/vibrate/headsUp/visible`
时只验证了 `tools/test.sh`，而它**只编译 CoreTest、不含 `tools/jvmtest/E2E.java`**，
那里仍在调用这四个方法。于是 E2E 编译失败，且因为 E2E 本身已因 §5.5 失效而跑不通，
这个破坏一直没被发现。
**教训**：删公开方法前要 grep 整个 `tools/`（尤其 e2e、手工脚本），不能只看被 test.sh
覆盖的那部分测试。

**教训**：批量删除脚本按「签名行」定位，对多行签名只删掉前两行，
留下孤立 `) -> dict[...]` + 函数体，`ast.parse` 报 unmatched ')'。
删除后还要查未使用 import（F401）与模块定义间距（I001）。

## 十、巨型文件拆分方法论（🔄 进行中）

以 `SettingsOverlay.svelte`（2158 行）为试点，已验证可行并沉淀出做法。

### 关键陷阱（必须知道）

**Svelte 的 `<style>` 是组件级作用域，父组件的 scoped 样式不会作用到子组件内部 DOM。**
编译时给选择器与 DOM 各加一个 hash；父组件 hash 不会加到子组件元素上。
实证：拆出 AboutPanel 后，留在父组件的 `.info-banner.svelte-fs0tlv` 仍存在，
但子组件里那个 div 只带 `class="info-banner"`，没有 `svelte-fs0tlv` 标记 → 样式全丢。

**验证方法**：改完跑 `npm run build`，在 `dist/assets/*.css` 里查目标类是否带 hash，
以及 `dist/assets/*.js` 里对应 DOM 是否带同一个 hash。带不上就是丢了。
本机无浏览器（无 chromium/edge），所以靠编译产物做结构化校验，不靠截图。

### 删除 CSS 的陷阱（实际踩了两次）

**逗号选择器组共用规则体，按单个选择器字符串删除会破坏结构。**

- 第一次：`:global(dark) .dirty-badge, :global(dark) .role-badge-lg.owner { ... }`
  只删后者 → `.dirty-badge,` 悬空 → svelte-check 报解析失败。
- 第二次：`.member-remove:hover, .member-remove.confirming { ... }` 与
  `.invite-grid .field-input, .invite-grid .field-select { ... }`，同样只删一个选择器，
  留下悬空逗号。

**正确做法**：先把整个规则块（含所有逗号兄弟选择器）整块取出，判断它们是否都该迁走；
只该走一部分时，在目标组件里补出完整的选择器组，再从父组件删掉整块。
svelte-check 会报 `Error: selector expected (css)`，但需要翻到具体行号才看得出。
搬完可用脚本自检：扫描以逗号结尾、但下一行不是合法选择器的行。

### 已有结构

- `components/settings/settings-shared.css`：面板共用结构类
  （settings-panel / setting-group / setting-group-title / setting-row / setting-control /
  setting-label / setting-title / setting-desc / panel-desc）。
  这 9 个类只被设置模块内部使用（其他组件 0 处引用），所以不放 `app.css` 而放模块内，
  避免污染全局。
- `app.css`：真正跨模块共享的类（field-input / field-select / segmented / danger /
  info-banner / info-icon / kbd / toggle 等）。
- 面板专属类随组件迁走，保持 scoped。

### 依赖父组件状态的面板

用 Svelte 5 `$bindable()`，父组件写 `<XxxPanel bind:draft />`。
**保存逻辑不要下放**——dirty 判定与 `store.saveSettings` 必须留在父组件一处，
否则每拆一个面板就复制一份，正是要消除的重复。
验证 bindable 是否编译成功：产物 JS 里应出现 `get draft` / `set draft`。

### 进度

| 面板 | 状态 | 行数 | 备注 |
| --- | --- | --- | --- |
| about | ✅ | 106 | 静态；4 个专属类随迁 |
| shortcuts | ✅ | 57 | 静态；验证共享样式层有效 |
| reminders | ✅ | 111 | 首个依赖 draft 的面板 |
| appearance | ✅ | 131 | 两个 bindable（draft + sidebarDraft） |
| tasks | ✅ | 287 | 局部编辑状态下放 |
| members | ✅ | 208 | 状态与 handler 下放 |
| dsh | ✅ | 159 | 无状态，纯展示+动作 |
| ai | ✅ | 224 | Key 状态**不下放**（父组件 $effect 重置） |
| sync | ✅ | 482 | 19 状态 + 5 函数下放 |

**结果：SettingsOverlay.svelte 2158 → 397 行（-81.6%）。**

### 第二个案例：AiIntentModal.svelte（1207 → 1031）

与 SettingsOverlay 不同，这个文件**没有拆成子组件**，而是把能力搬到 lib：

| 提取物 | 行数 | 判断依据 |
| --- | --- | --- |
| `lib/ai-intent-view.ts` | 119 | `priorityText`/`fieldLabel`/`displayPatch`/`viewOf` 是「操作 → 文案」映射 |
| `lib/ai-image-picker.svelte.ts` | 102 | 选图/压缩/粘贴，要动 `createImageBitmap`/`canvas`/`FileReader` |

**`viewOf` 并不纯**：它读 `store.listName`/`tagName`/`taskById`。这恰恰说明它不该住在 UI
组件里——它依赖业务数据，但不依赖界面状态。依赖 store 不是留在组件里的理由。

**为什么停在 1031 行、不按 step 拆成三个子组件**：剩下的是 markup 245 行 + style 403 行。
三个步骤视图（input / preview / confirm）共享 `modal-body` / `modal-actions` 结构，拆开需要
8+ 个 `$bindable` 与 10+ 个回调，样式还必须逐块迁走（陷阱 1）。那是「为拆而拆」——
耦合没减少，只是换成了 props 传递。

**判定标准（沉淀）：能搬到 lib 的搬，只能靠 props 才能搬走的留在原地。**
前者是真的降低耦合，后者只是把耦合换了个形态。

**顺带发现的重复**：preview 与 confirm 两块的 `op-item` 渲染（12 行）完全相同。但合并它需要
为 `viewOf` 结果建子组件并把 `.op-list` 系列样式迁走，行数不减反增，故本轮未做，留作已知项。

### 第三个案例：store.svelte.ts（2072 → 1952，计算层已剥出）

158 个成员、2072 行，一个类同时装着**状态、动作、派生计算**三种东西。
先剥最容易也最有价值的一层——派生计算（17 组 getter/method）。

做法：抽出 `SelectorContext`（tasks/lists/tags + activeListId/activeTagId/search/
doneLimit/statsRange/view + `now`），17 个纯函数都接收它；`TodoStore` 保留同名 getter
做一行转发，**组件调用方式完全不变**。见 `lib/selectors.ts`（239 行）。

**`now` 由调用方传入是关键收益**：以前「今天/本周/本月」这类窗口只能连真实时钟一起验，
现在可注入固定时间，边界测试确定化——不会出现「月末跑挂、月初跑过」的偶发失败。

顺带消掉两处重复：`todayListId`、`listName` 的逻辑 selectors 里已有同名实现，store 改为转发。

**剩下的为什么不再按同样方式搬**：余下的是状态（38 个 `$state`）与动作（85 个方法）。
动作天然要读写状态并回调 `pushOp`/`refresh`，搬走只能靠传 deps 或回调——那与
「能搬到 lib 的搬，只能靠 props/回调才能搬走的留在原地」这条判据冲突。

**已搬与未搬的成本差**：改视图/过滤/统计规则现在只需读 239 行的 selectors.ts；
只有改状态与写操作才需要面对 store。这就是这一刀的实际收益，不在行数上。

### 三个「评估后不拆」的文件与理由

按上面那条判据逐个过了一遍，这三个都不该拆——记下来是为了避免下一个人重复调研。

**`ime-plugin/.../TodoPanelView.java`（1107 行）——不是「职责混杂」，是「方法多」**

量化：85 个方法（含大量匿名 Runnable/ClickListener），最长 70 行，只有 1 个 ≥60 行，
≥40 行的 10 个方法合计占方法体 38%。没有超级方法，也没有跨域职责。
4 个区块（标题栏 / 输入行 / 任务行与菜单 / 动作）之间要互相调用并回调 `refresh`，
拆成 builder 类必须引入回调链；而且**插件 UI 在本机无法验证**（无设备、无模拟器，
`tools/test.sh` 只编译 `com/dshkit/core`，不含 `com/dshkit/mod`）。
拆它等于拿不可验证的布局改动换一点行数。

**`windows/src/lib/store.svelte.ts`（2072 行）——该拆，但要先有行为测试**

一个 `TodoStore` 类装 **115 个成员**，从初始化/投影、DSH、主题设置、成员工作区，
到各类查找器、计数器、视图过滤全在里面。这是真正的上帝对象，拆分方向是按域拆子 store、
`TodoStore` 退化成门面（对外 API 不变，组件零改动）。

**前置已完成**（09cbaf2）：13 项行为测试，盯的是「拆分后必须不变的对外契约」——
选择器兜底语义、视图过滤与排序、计数规则、doneWindowDays。

技术上要绕两道弯，都固化进了 `scripts/`：
1. `.svelte.ts` 的 `$state`/`$derived` 是编译期宏，node 解析不了。测试先 strip 类型、
   再走 svelte 的 `compileModule`，最后当 ESM 导入——**加载的是真实源码**，不复制不改写。
2. Vite 靠插件解析无扩展名 import，node 的 ESM 要求显式扩展。新增 `ts-resolve-loader.mjs`
   补这一步。判据不能用 `path.extname(specifier) === ''`：`./ipc-bindings.generated` 的
   extname 是 `.generated`，会被误判成已带扩展而跳过（这个坑实际踩到了）。

意外收获比方案本身更能说明测试的价值：写 `countForList` 断言时我把「普通清单」误算成 2，
测试直接报错——普通清单**不看开始时间**，没开始的也算。是测试纠正了我的理解，不是反过来。

**另一个好消息**：`isTauri` 在 node 下为 false，store 自带种子数据、字段全是 public `$state`，
所以**不需要 mock ipc**，直接注入 `store.tasks = [...]` 即可。原先预估的「需 mock Tauri 调用」
并未成为障碍。

**三个 Rust 文件（storage.rs 1594 / core_domain.rs 1542 / commands.rs 1411）**

本机无 crate 依赖缓存，`cargo test` 跑不了。改动只能靠阅读保证正确性，
而这三个文件恰恰是持久化、领域投影、71 个 IPC 命令注册的汇聚点。留到有 Windows 环境时做。

### 拆分中发现的三类自身引入问题（务必警惕）

1. **共享类在拆分中静默丢失**——父组件那份 scoped 样式随某个面板迁走或被删后，
   其它也在用该类的面板会安静地丢样式。实测缺过：AiPanel 的 mono-input /
   setting-row.vertical / danger-outline，SyncPanel 的 compact-select / danger-outline。
   **对策**：搬完跑审计——遍历每个面板 markup 的类名，检查是否在「自身 style /
   settings-shared.css / app.css」三者之一有定义，缺失即报。肉眼极难发现这类问题。

2. **只复制未删除**——把状态与 handler 复制进子组件却忘了从父组件删，
   造成两处同名死代码（MembersPanel 的 inviteName 等 9 个符号，父组件 markup 已 0 引用，
   但 `$effect` 仍在重置它们）。搬完必须回头删父组件那一份。

3. **bindable 判断要逐个查**，不能一刀切下放。AiPanel 的 apiKeyInput / showKey /
   keySaving / confirmClearKey 看似面板私有，实际父组件 $effect 在开关设置时重置、
   clearKey() 也会写——下放必然两处不同步，只能 $bindable 传。

### 已知遗留（拆分前即存在）

TasksPanel 用 `button-secondary` 与 `field-input-sm`，但这两个类全仓任何位置都没有定义
（追溯 3a21930 确认当时也只有使用点、无定义）。`.field-input` 有完整基础样式，
不影响可用性，只是缺「小号」变体。要补需先确定设计意图，留作单独议题。

## 十一、剩余待办总表（压缩/换会话后从这里看）

> 前十个章节是**过程与结论**（为什么这么做、哪些诊断被证伪），本章是**还没做的事**。
> 每次完成任务后请回来更新本章，不要把进度只留在对话里。

### A. 分层修复（顺序已定，可直接开工）

| # | 任务 | 状态 | 验证方式 |
| --- | --- | --- | --- |
| A1 | 安卓 `api(project(...))` → `implementation(...)`：9 处只保留 2 处真 API 面（`core/data`→`core:domain`、`core:designsystem`→`core:domain`） | ✅ 18968a9 | 编译 + 178 项测试 |
| A2 | 安卓 `SettingsViewModel` 不再直连 `AuthApi` 与 `TodoDatabase.NAME` | ✅ c6189d9 | 编译 + 178 项测试 |
| A2b | ~~回收 `feature/settings` → `core:network`~~ | ❌ 已否决：实测仍用 6 个 network 符号，属固有职责面 | 见七点三 A2 |
| A3 | windows `reminder/runner.rs`、`dsh/worker.rs` 反向依赖 `commands`（API 层） | ⏳ | **本机无法编译 Rust**，需 Windows `cargo test` |
| A4 | Session.java 拆分评估 | ✅ 只做值对象提取（见七点三） | E2E 全绿 |

### B. 巨型文件拆分（方法论与逐项结论见第十节）

| 文件 | 行数变化 | 结论 |
| --- | --- | --- |
| ~~`SettingsOverlay.svelte`~~ | 2158 → **397** | ✅ 拆成 9 个面板 + 共享样式层 |
| ~~`AiIntentModal.svelte`~~ | 1207 → 1031 | ✅ script 搬出 221 行到 lib；markup/style 不拆（第十节第二个案例） |
| ~~`Session.java`~~ | 1399 → 1377 | ✅ 只提取 SessionPreferences（七点三 A4） |
| `store.svelte.ts` | 2072 → **1952** | 🟡 计算层已剥出（41ce01b，`lib/selectors.ts` 239 行）；状态与动作层不再按同法搬 |
| `TodoPanelView.java` | 1107 | ❌ 已评估不拆：方法多而短，拆开需回调链且 UI 无法验证 |
| `storage.rs` | 1594 | ⏸ 本机无法编译 Rust，留到 Windows 环境 |
| `core_domain.rs` | 1542 | ⏸ 同上；改动前先读七点五的时钟结论 |
| `commands.rs` | 1411 | ⏸ 同上；71 个 IPC 命令注册处 |

### C. 零散遗留（需先确认设计意图，不能直接改）

- **`button-secondary` / `field-input-sm` 全仓无定义**：`TasksPanel` 在用；追溯 `3a21930` 确认重构前也只有使用点、无定义。属既存问题，非本轮引入。要补需先定视觉意图。
- ~~**ruff 70 个错误**~~ **✅ 已清零（`4dbc1b5` + `84aa02d`）**，但过程推翻了两条先入判断：

  1. **「70 个都是格式问题」是错的**。分类统计后只有 63 个 E501，另外 7 个是真问题：
     `admin/usecase.patch_user` 里赋值后从未使用的 `at`（users 表无 `updated_at` 列，纯残留）、
     `dsh/apps.touch` 的裸 `except: pass`（该吞但完全不可见，改为 debug 日志）、
     指标测试里阻塞事件循环的 `time.sleep`（改 `await asyncio.sleep`），
     以及 2 个未用导入、1 个导入排序、1 个 `asyncio.TimeoutError` 别名。
     **教训：lint 总数不能代替分类统计。**
  2. **「一次性 `--fix` 即可」也是错的**。`--fix` 只能修 4 个（F401/I001/UP041）；
     E501 需要人工断行，63 处逐条设计断点，用脚本做精确字符串替换并断言每处命中恰好一次。
     其中 3 处在 SQL 三引号内，靠括号内换行保持等价 SQL，不能顺手改成字符串拼接。
     另修掉三处可读性极差的三层嵌套三元（`baseline` / `newest` / `rebase`）。
- **windows `pref_get`/`meta_get` 仍吞错**（3.5 🟡）：已改为记 ERROR 日志，未改成 `Result<Option<String>>` 签名。改签名需编译环境。
- **`features/seed` 承担 6 种职责**（§四）：事实上的横向层，拆分需要先定用例边界。
- ~~**`Session.selfTestPush` 在「只用设备凭证」的部署下必然失败**~~ **✅ 已修（bb8f001）**

  缺陷：服务端明确不允许设备票据调 `/push`（`tests/test_dsh_push.py:265` 有断言守这条
  边界），而插件常态只有设备凭证、没有账号 token，`selfTestPush` 又要先过 `ensureToken()`。
  面板上的「测试通知」对纯凭证用户是坏的，还误报「没有可用凭据」。

  **修复走的是原始设计**（三层约束，改动前务必理解，别再试图让 `/push` 接受设备票据）：
  1. **申请**：插件的应用令牌由**安卓 App 代它向服务器申请**，再经 provider 转发给插件。
     客户端（Windows）的令牌则是客户端登录时自己取的——两条路不要混。
  2. **续期**：由**插件自己**续，不经 App。`dsh_apps` 表本就没有 `expires_at`（只有
     `revoked_at`），所以应用令牌实际不过期，插件只需在收到 401/403 时清本地重取。
  3. **吊销**：App 保留**随时从服务器吊销**的能力（`DELETE /dsh/apps/{id}`）。

  实现要点：`IME_APP_ID` 与 `IME_APP_TOKEN` 一起存（只存 token 就再也无法吊销）；
  只在缺失时创建（创建接口一次性返回明文、服务端只存 hash）；scope 只给 `notify`；
  `stopImeLocally` **不**删令牌（靠 `imeChannelClosed()` 拦截下发），吊销放在「通道已关闭」
  入口，幂等且能覆盖离线撤销后补调。

  验证：E2E 新增「应用令牌可调 /push（自检推送到达）」断言，走通 App 申请 → 转发 →
  插件推送 → nudge → pull → 应用全链路。

### D. 受本机环境限制、无法在此验证的改动

| 限制 | 影响 |
| --- | --- |
| 无 crate 依赖缓存 | windows 全部 Rust 改动只能靠 review，不能 `cargo test` |
| 无 PowerShell | `verify:*.ps1` 全部不可用 |
| 无浏览器 | windows UI 只能校验编译产物（`dist/assets/*.css|js`），不能截图 |
| 无 `trash` | 删除走 `mv` 到 gitignore 目录 |

## 十二、给后续 AI 的提醒（省 token 用）

1. **先读本章和七点三**，不要去扫全仓代码。
2. **本文档有 4 处诊断已被证伪**（2.2 Room 迁移、`Levels` 四方法、`retryable()` 统一重试、Rust 编译失败原因）。看到这些条目不要照做，先读对应章节的修正结论。
3. **6 份 `port.py` 不要合并**（七点三末），**12 个 SQL 迁移不要重排**（第五节）。
4. 拆分 Svelte 组件必看第十节的三个陷阱：scoped 样式不跨组件、逗号选择器组不能单删、只复制未删除。
5. 提交不要用 `git add -A`（曾把 11 个临时脚本扫进 3 个 commit）；提交信息写 `.git/COMMIT_MSG` 再 `git commit -F`。

