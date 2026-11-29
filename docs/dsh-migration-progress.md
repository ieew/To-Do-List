# dsh 推送链路改造 · 迁移进度（2026-11-26 归档）

按 [`dsh-push-reliability-design.md`](./dsh-push-reliability-design.md) §12 的阶段表推进，
一次一个阶段。本文件记录「做到哪、证据是什么、还剩什么」，供中断后接手。

## 一、阶段状态

| 阶段 | 内容 | 状态 | 提交 |
| --- | --- | --- | --- |
| 1 | §9 账号态数据安全（A15/A16/A17/A18/A19 + 桌面端 W1） | ✅ 完成，真机验收 | `8d88840` `95639fe` `a477e03` |
| 2 | §5.5 凭证撤销（App 入口 + 插件终态） | ✅ 完成，真机验收 | `f277dfe` |
| 3 | §7.3 插件 append-only 队列 | ✅ 完成，JVM 层验证 | `2d72655` |
| 4 | §8.1 claim 降级 + §7.1 进程内单实例 | ✅ 完成，线程数真机验证 | `644e546` |
| 5 | §5.1–5.3 票据持久化 / 自管重连 / 退避 jitter | ✅ 完成，端到端验证 | `020fdc0` |
| 6 | §3.0.1 版本协商 + 启动自检 App 是否安装 | ✅ 完成，真机验收（误报已修） | `42a9bea` `9fa11c3` `293cb5f` |
| 7 | §6.7 通道判活互斥 | ✅ 完成，真机验收（强停插件 → App 接管） | `81bb56a` |
| 8 | §6.1–6.3 降级通道落库 + 统一通知（Room v3） | ✅ 完成，迁移真机验证；端到端待局域网 | `7bcf987` |
| 9 | §7.2 / §6.4 自适应轮询（2–15 分钟） | ✅ 完成，单测 4 项 + 预算核算 | `5c53b7c` |
| 10 | §4.1 提醒索引（UPSERT 带 COALESCE） | ✅ 完成，10 万行实测 10.6ms vs 468.8ms | `f3332bd` |
| 11 | §4.2 / 4.3 nudge 合并与背压 | ✅ 完成，单测 3 项（50 → 1） | `8963f8a` |
| 12 | §7.4 / 7.7 日志降噪、自诊断 | ✅ 完成，JVM 91 项 | `8336cf3` |
| 13 | §4.6 指标 + §8.2 时延面板 + 长跑 | ✅ 完成，服务端 112 项；长跑待观察 | `59c019b` |

13 个阶段全部落地，release APK（`app-release.qianxue.jks` 签名，15,303,339 B）已装机。

## 二、已完成的验收证据

### 阶段 1（账号态）

- ① 断网改 3 条 → 联网全推：服务端 `op_log` 365 → 386，免重登。
- ③ 登出再重登同地址：不弹换号确认，386 → 407。
- ⑤ 换地址：弹「切换账号会清空本地未推送的修改」，取消后数据与服务端均未变。
- A17：access 过期 + refresh 已吊销 → 横幅「登录已过期 · N 条修改待推送」，过期态继续建任务 N 就地增长。
- ④⑦ 由单测覆盖（`BaseUrl.normalize` 等价、被拒 op 保留可重试）；⑧ 桌面端无 Rust 工具链，仅代码审阅。

### 阶段 2（撤销）

- 撤销 `dsh-ime-013c95eb` → 服务端 `revoked=1`，凭证三字段全 NULL；界面「已在 App 中撤销推送权限」。
- 重新启用 → 新设备 `dsh-ime-1f30efcb`，旧设备保持 `revoked=1`。
- 服务端 102 项测试全过。

### 阶段 3（队列）

- JVM 86 项（新增 17 项：崩溃重放、半行容错、done 幂等、写放大）。
- 20 条通知写盘：队列 3,420 B vs 旧方案 23,105 B。

### 阶段 4（单实例 + claim）

- 同一 Trime 进程内 3 次 boot（1 主 + 2 次「已有主实例，跳过」），`dsh-kit` 线程数恒为 1。

### 阶段 5（票据 / 重连）

- 两次冷启动之间 `credential_rotated_at` 不变 → 第二次启动零 HTTP。
- 端到端：`POST /v1/dsh/push` → `ack`，`created_at` 到 `acked_at` **197ms**。

### 阶段 6（版本协商）—— 待验收

代码已完成并通过编译：

- 插件：`Kit.appInstalled`（查 `com.todo.android`）、`Session.PROTOCOL = 1`、`status()` 带 `version`/`protocol`、`TodoClient.dshReport(connected, error, version, protocol)`。
- App：`DshStatus.imeVersion/imeProtocol` + `DshProtocol.VERSION`、`noteImeStatus(..., version, protocol)`、`ImeContract.EXTRA_VERSION/EXTRA_PROTOCOL`、设置页两条降级提示。
- 文档：`ime-push-client.md` §21.3。

**没做的**：推新 dex + 装新 release 后，实际看设置页是否正确显示/不显示提示；
也没验证「插件协议偏旧/偏新」两个分支在真机上的表现（可用临时改 `PROTOCOL` 的方式造）。

## 三、接手时的环境备忘

### 工具链（都在仓库内，沙箱只允许写这里）

- JDK：`.toolchain/jdk`
- Android SDK：`.toolchain/android-sdk`（platform 37、build-tools 36.0.0）
- Gradle 缓存：`.toolchain/gradle-home`
- 签名：`.toolchain/keystore/qianxue.jks`（别名 `qianxue`，密码 `REMOVED_SECRET`，从手机 pull）

### 编译

```bash
# App（必须带 ANDROID_USER_HOME，否则报 /home/qianxue/.android 只读）
cd android && export JAVA_HOME=$PWD/../.toolchain/jdk \
  ANDROID_HOME=$PWD/../.toolchain/android-sdk ANDROID_SDK_ROOT=$ANDROID_HOME \
  ANDROID_USER_HOME=$PWD/../.toolchain/android-home \
  GRADLE_USER_HOME=$PWD/../.toolchain/gradle-home && ./gradlew :app:assembleRelease

# 插件
cd ime-plugin && export JAVA_HOME=$PWD/../.toolchain/jdk PATH=$JAVA_HOME/bin:$PATH \
  AJAR=$PWD/../.toolchain/android-sdk/platforms/android-37.0/android.jar \
  R8=$PWD/../.toolchain/android-sdk/cmdline-tools/latest/lib/r8.jar && bash tools/build.sh
```

**不要并行跑两个 Gradle**：共用 `GRADLE_USER_HOME` 会互相等锁，表现为卡在 `kspDebugKotlin` 十几分钟。

### 装机

```bash
cd android/app/build/outputs/apk/release
zipalign -p -f 4 app-release-unsigned.apk app-aligned.apk   # 名称以实际产物为准
apksigner sign --ks .toolchain/keystore/qianxue.jks --ks-key-alias qianxue \
  --ks-pass 'pass:REMOVED_SECRET' --key-pass 'pass:REMOVED_SECRET' --out app-signed.apk app-aligned.apk
adb install -r app-signed.apk       # 同签名覆盖安装，保留数据
```

### adb

- 设备：小米 `houji` 23127PN0CC / Android 16，无线调试。**IP 和端口每次重新打开无线调试都会变**（不同日期之间也不同），执行部署前必须先向用户询问手机上当前显示的 IP:端口，不要写死、不要复用旧值。
- 沙箱内 `$HOME` 只读，需 `export HOME=$PWD/.toolchain/android-home` 再起 adb。
- 每条 bash 都是独立进程，`adb connect` 与后续命令必须写在同一条命令里。
- `.toolchain/adb.sh` 里的 `D()` 只是 `adb shell` 包装：**`push` / `pull` 不能用 `D`**，要用 `$ADB -t $T push`。
- 用户约定：**每次截图或操作手机后立刻 `adb shell input keyevent 3` 回桌面**。

### 服务端

- 跑在 `0.0.0.0:8001`，DB `server/data/server.sqlite3`。改库前先 `cp` 备份到 `.toolchain/`。
- `server/.venv` 没有 pytest。测试用独立环境：`.toolchain/pyenv`（用 uv 建的，`UV_CACHE_DIR=.toolchain/uv-cache`）。

```bash
cd server && ../.toolchain/pyenv/bin/python -m pytest tests -q     # 102 项
```

- 登录换 JWT：`POST http://127.0.0.1:8001/v1/auth/login`，`{"username":"qianxue","password":"REMOVED_SECRET"}`，token 在 `tokens.access_token`。

## 四、后续阶段的已知坑

1. **阶段 8 会把 Room 升到 v3**，之后装回旧 APK 会崩。那一步之后覆盖安装要谨慎，必要时先备份。
2. **阶段 10 的提醒索引 UPSERT 必须带 `COALESCE(t.remind_hlc, '')`**：漏掉会让首次写入被 NULL 比较静默吞掉——索引永远为空、提醒永不触发，且不报错。
3. **插件私有日志读不到**：`Kit` 的日志在 Trime 私有目录 `files/dsh-kit/logs/kit-*.log`，release 包装机后 `run-as` 进不去。判断插件走了哪条分支只能靠服务端 DB 时间戳或 `/sdcard/Documents/rime/logs/dsh.log`（只有 boot/工具层日志）。阶段 7 的判活逻辑可能需要给插件加一条「关键状态也写 sdcard」的出口。
4. **别用 `svc wifi disable` 模拟断网**：无线 adb 跑在 WLAN 上，关掉就把自己踢下线，而且输入法的无线调试不会自动恢复。用 `settings put global http_proxy 127.0.0.1:9` 造「网络黑洞」，但记得用完立刻 `settings put global http_proxy :0`——它会影响手机上所有 App（用户已报障过一次）。
5. **中文输入法会让 `input text` 变中文**：Trime（小鹤音形）和 Gboard 中文模式都会把 ASCII 转成候选。测试创建任务用纯数字标题 + `keyevent 66`。
6. **App 输入框真实坐标** `[174,805][1074,858]`，点击点 `(500, 830)`；截图预览是缩放的，adb 坐标按 1200×2670 算。

## 五、未验证清单（诚实记录）

| 项 | 状态 |
| --- | --- |
| 阶段 6 真机验收 | 未做（代码与编译已完成） |
| 插件侧撤销终态日志 | 未取得（私有目录不可读） |
| claim 800ms 超时的真机触发 | 未做 |
| App 断网重连 + jitter 分布 | 未做（只有代码审阅） |
| 桌面端 W1 的 `cargo test` | 未做（本机无 Rust 工具链） |
| §9.7 验收 ⑧（桌面端一致性）、② 完整真机复现 | 未做 / 用组合证据替代 |

## 六、下一步建议

1. 先补阶段 6 的真机验收：编 release → 签名 → 装机 → 设置页「数据通道」看是否出现版本提示（`protocol=1` 时应无提示）；再临时把插件 `Session.PROTOCOL` 改成 `0` 编译推开，确认出现「输入法插件版本过高/过旧」的对应提示。
2. 然后进入阶段 7（§6.7 通道判活）：App 主动 ping 插件、超时接管、连续 3 次失败让出。验收需要看两端的连接状态迁移，建议先解决上面的「插件日志可见性」问题。

## 七、待办（用户 m04330 确认的优先级）

### P0（已修复）：推送到达时「App 在接、插件毫无反应」——排查记录

用户实测（m04544，2026-11-26 21:47）：

> 上次那个 app 和插件之间的协同工作还是没解决掉，刚刚你推送是 app 在接，插件没有一点反应。

服务端侧**完全正常**，不要往服务端查：

```
seq=40  nudged=true  devices_online=2
deliver_latency_ms p50=359ms
by_device: dsh-app-fb173c20 pull=10, dsh-ime-184d567b pull=4
```

也就是说：nudge 发出去了、两个设备都在线、确实有设备 ack 了。但用户看到的是 App 弹通知、
插件毫无反应——**问题在两端的分工判定，不在这条链路通不通**。

已知的疑点（按可能性排序）：

1. **App 没让出主通道。** 判活如果仍认为「插件不在」，App 就自己建了 MQTT 并在接消息，
   插件即使收到 nudge 也「不该」展示（§6.7 的互斥）。判据要去看
   `adb logcat -s dsh-probe`（`ImeProbe` 每次探活打印 alive/connected/version）
   与 App 的 `dsh_ime_status` meta。
2. **插件收到 nudge 但没完成展示。** 之前出现过一次：nudge 到了、`dumpsys notification`
   里没有该条目。插件的队列是 append-only JSONL，`markDone` 只影响留档，不影响展示；
   要看是不是 `NotifyModule` 在 claim 那一跳被跳过（`msg|msg_id` 键）。
3. **插件根本没连上 broker（rc=5）。** 历史上出现过：票据被服务端作废后
   `failStreak` 不递增导致死循环。虽然已修，但要确认设备是不是又换了
   （`dsh_devices` 里 `dsh-ime-184d567b` 之后有没有更新的）。

排查手段（用户 m04544 提议）：用手机上的 **dsh-go**（有 root）直接读插件私有目录，
这样能绕过 `run-as` 的限制：

- `files/dsh-kit/logs/kit-*.log` —— 插件自己的日志（含 claim 判定、nudge 接收、连接错误）
- `files/dsh-kit/queue/*.jsonl` —— 是否真的把消息落盘了
- `files/dsh-kit/prefs.json` —— 当前 device_id 与凭证

验收：一条广播推送，插件与 App **各弹一次是错的**，正确行为是主通道在时只有插件弹、
App 只落库不弹（反之亦然）。

> **排查结论（2026-11-26 22:10 补）**：上面三条疑点**都不是**原因。
> 服务端和两端协同都没问题，真正的原因是插件自己在 `Queue.contains` 上判错了
> 「已落盘」和「已展示」，详见下一节。这一节保留下来是因为它记录了误导方向
> ——下次遇到「只有一端弹」时，先排除服务端，再怀疑落盘/展示的语义混用。



### P0（已修复，`387af3d`）：推送时 App 在接、插件没反应

**结论：不是两端协同的问题，是插件单端的确定性 bug。**

现象：服务端 `by_device` 显示两个设备都在 pull、都有 ack，但用户只看到 App 弹通知，
插件毫无反应。

根因（`Session.pull` + `Queue.contains`）：

```
pull 拿到消息
  → queue.append(...)        先落盘（§7.3 要求）
  → applier.apply(...)       紧跟着处理
      → NotifyModule.alreadySeen(msgId)
          → Queue.contains(msgId)   ← 把「已落盘」也算作「已见过」
      → 判定「重复消息，跳过」→ return true
  → Session 认为处理成功 → markDone(msgId, true) 且 ack
```

所以每条新消息都被**自己刚落盘的那一行**判成重复：通知从不展示，却被正常 ack，
服务端不会再投。App 那条降级通道（不同 device_id，独立游标）工作正常，
于是表现为「App 弹、插件不弹」。

修复：

- `Queue.contains` 只认 `doneIds`；新增 `Queue.has` 保留「在队列里」的语义给诊断用
- `Session` 兜底的 `markDone` 不再写死 `shown=true`（会让队列谎称展示过、掩盖问题）
- `replayPending` 加 10 分钟时间窗，避免故障恢复时一次补弹大量旧通知
- 回归断言：append 后 `contains` 必须 false、markDone 后 true、重开队列后 done 的算见过

App 侧第二层（同现象的另一半，需 PC 编译）：两条通道都收同一条消息，
认领先到先得，App 抢到就是「App 弹、插件不弹」。新增
`DshManager.isImeModeActive()`，`DshReminderBridge` 在主通道在线时认领前让 2 秒，
把优先权交给插件；插件不在时 App 照常兜底。

真机验证：推送 `seq=41` → 插件 43ms 内 msg→done(shown=true) →
`dumpsys notification` 可见 `pkg=com.nirenr.trime tag=verify-…`。

**遗留**：`Log` 在阶段 12 改成批量刷盘后，日志比实际事件滞后（实测收到消息后
几十秒还没落盘）。排查时优先看 `queue/*.jsonl`（fsync 过）而不是日志。

**真机验证（2026-11-26 22:10）**：

```
推送 seq=43  level=7  nudged=true  devices_online=1
→ 用户确认：「只有插件侧弹」
```

这是期望结果：主通道在线时，通知由插件展示，App 只落库不弹。
修复前同一场景是「只有 App 弹」。

### P1（已完成，`71949ac`）：`/v1/dsh/metrics` 的计数器按设备区分

现在 `pull_total` / `pull_empty` / `push_total` 都是进程级全局计数，只能看到「总共发生多少次」，
看不到「**是哪一端在空转**」。Windows 端断线时每 30 秒 pull 一次（24h 2880 次），
App 与插件是自适应的（96/102 次），但两者混在同一个数字里，无法判断该优化谁。

改法：`DshMetrics` 的计数改成 `dict[device_id, int]` 或加一个 `by_device` 维度；
`note_pull` / `note_push` 的调用点已经拿得到 `device_id`，不需要改协议。
`deliver_latency` 已经是按消息算的，可以同时按设备切片。

验收：`GET /v1/dsh/metrics` 返回 `by_device: {"dsh-app-…": {...}, "dsh-ime-…": {...}}`，
能直接看出各端的 pull 次数与空拉比例。

### P2：Windows 端轮询节奏与 §6.4 对齐（✅ 已完成 2026-11-28）

> 实施记录见本节末尾「P2 实施记录」；以下为原任务说明，保留作背景。

**这份说明写给 Windows 端的实现方。改之前请把「现状」「目标」「验收」「不许动」四节读完。**

#### 背景

三端都有 MQTT 实时推送（`windows/src-tauri/src/dsh/mqtt.rs` 订阅 `topic_in`，
`protocol.rs:164` 解析 `{"t":"nudge",...}` 后触发立即 pull）。**问题不在实时性，在兜底轮询**：
Windows 的兜底间隔不但没有自适应，方向还是反的——在线时猛拉、断线时更猛。

#### 现状（改之前的真实状态）

`windows/src-tauri/src/dsh/worker.rs:26-27`：

```rust
const PULL_INTERVAL_CONNECTED_SECS: i64 = 120;   // 在线：每 2 分钟
const PULL_INTERVAL_DEGRADED_SECS: i64 = 30;     // 断线：每 30 秒
```

使用点在 `worker.rs:284-289`（`run()` 的循环里，`force_pull` 分支拉完一轮后）：

```rust
let interval = if connected {
    PULL_INTERVAL_CONNECTED_SECS
} else {
    PULL_INTERVAL_DEGRADED_SECS
};
next_pull = storage::now_ms() + interval * 1000;
```

24 小时请求量：在线 **720 次**、断线 **2880 次**。对照 App 改完之后：在线 96 次、一直离线 102 次
（见 `android/core/dsh/src/main/kotlin/com/todo/android/core/dsh/DshPollPolicy.kt` 与
`android/core/dsh/src/test/kotlin/com/todo/android/core/dsh/DshPollPolicyTest.kt`）。
断线时每 30 秒拉一次尤其浪费：网络都不通了，每次都以超时失败告终，还占着 tokio 任务。

#### 目标：照抄 App 的 `DshPollPolicy`

| 状态 | 间隔 | 醒来后是否真的 pull |
| --- | --- | --- |
| 在线 且 5 分钟内收到过 nudge | 5 分钟 | **不拉**，只把 `next_pull` 往后推 |
| 在线 但 5 分钟没信号 | 15 分钟 | 拉（防 QoS0 丢 nudge） |
| 离线，进程启动后前 15 分钟 | 2 分钟 | 拉（补投） |
| 离线，之后 | 15 分钟 | 拉 |

四组常量与 App 保持一致：`SIGNAL_WINDOW_MS = 5*60_000`、`ONLINE_FALLBACK_MS = 15*60_000`、
`COLD_WINDOW_MS = 15*60_000`、`COLD_POLL_MS = 2*60_000`、`OFFLINE_POLL_MS = 15*60_000`。

#### 实现要点

1. `windows/src-tauri/src/dsh/mod.rs` 的 `DshRuntime`（`:36-52`）加一个字段：
   `pub last_nudge_at: Option<i64>`，在收到 `MqttEvent::Nudge` 的位置（`worker.rs` 里处理
   `recv_mqtt` 结果的分支）置为 `storage::now_ms()`。
   注意 MQTT 的 nudge 路径已经会 `state.dsh.wake()` 唤醒 `sleep_or_wake`（`worker.rs:302-307`），
   所以实时性不受影响——**不要改动这条唤醒路径**。
2. 同样在 `DshRuntime` 里记一个 `pub started_at: i64`（`run()` 启动时赋值一次），
   用于区分「冷启动补投窗口」。
3. 抽一个纯函数，便于单测（Rust 里建议放 `worker.rs` 顶部或新建 `poll_policy.rs`）：

   ```rust
   fn poll_delay_ms(now: i64, started_at: i64, connected: bool, last_nudge_at: Option<i64>) -> (i64, bool)
   ```

   返回 `(间隔毫秒, 这次是否真的 pull)`，语义与 App 的
   `intervalMs()` + `shouldPoll()` 完全一致。返回 `false` 时循环只更新 `next_pull`，不调
   `pull_round`。
4. 删掉 `PULL_INTERVAL_CONNECTED_SECS` / `PULL_INTERVAL_DEGRADED_SECS` 两个常量，
   替换 `worker.rs:284-289` 那段。

#### 验收

- 单测（新增 4 条，照搬 `DshPollPolicyTest` 的四个用例）：在线有新鲜 nudge 不拉、
  在线无信号 15 分钟、冷启动 2 分钟后转 15 分钟、24 小时总请求量 < 300。
- 真机/桌面观察：`cargo test` 全过；挂一晚上后看 `dsh` 日志里 `pull` 的次数
  与 `status.last_pull_at` 的变化间隔，应落在 15 分钟量级而不是 30 秒。
- 关键回归：**推送到达时仍然立刻生效**（发一条 `POST /v1/dsh/push`，桌面上 1 秒内收到）。

#### 不许动

- 不改协议、不改 `dsh_messages` 的任何字段（协议只增不改）。
- 不碰 MQTT 收消息与 `wake()` 唤醒路径——那是实时性的唯一保证。
- 不加定时器/心跳类的新机制；这次只是把「兜底间隔」换成自适应的。
- 本机没有 Rust 工具链（`cargo`/`rustc` 都不存在），**改完必须在一台有 Rust 的机器上
  `cargo test` + `cargo build`**，不要提交未经编译的 Rust 代码。

#### 设计依据

`docs/dsh-push-reliability-design.md` §6.4（App 侧节奏表）、§7.2（插件侧同参数）、
§10（资源预算：空闲 24h 请求数上限）。App 与插件的实现可以当作参考实现直接阅读。

#### P2 实施记录（Windows 端，2026-11-28）

**改了什么**

| 文件 | 改动 |
| --- | --- |
| `windows/src-tauri/src/dsh/poll.rs`（新增） | 五组常量 + `poll_delay_ms(now, started_at, connected, last_nudge_at) -> (i64, bool)` + 4 条单测；不依赖 `desktop` feature，可在 `cargo test --lib --no-default-features` 下直接跑 |
| `windows/src-tauri/src/dsh/mod.rs` | `DshRuntime` 加 `pub started_at: i64`、`pub last_nudge_at: i64`；`reset()` 清 `last_nudge_at`（换账号后旧 nudge 不能算新鲜信号）；`pub mod poll;` 声明 |
| `windows/src-tauri/src/dsh/worker.rs` | 删 `PULL_INTERVAL_CONNECTED_SECS` / `PULL_INTERVAL_DEGRADED_SECS`；`run()` 启动时初始化 `started_at`；`MqttEvent::Nudge` 写 `last_nudge_at` 并置 `force_pull`；pull 段改用 `poll_delay_ms`，`should_pull == false` 时只推 `next_pull` 不调 `pull_round` |

**与任务说明的两处偏差（有理由）**

1. `last_nudge_at` 用 `i64`（0 表示未收到）而不是 `Option<i64>`：与 `started_at` 同型，
   `Default` 即「未收到」，少一层解包；`poll_delay_ms` 的判断写作
   `last_nudge_at > 0 && now - last_nudge_at < SIGNAL_WINDOW_MS`。
2. 纯函数放独立的 `dsh/poll.rs` 而不是 `worker.rs` 顶部：`worker.rs` 整体由
   `#[cfg(feature = "desktop")]` 门控，而本机 `cargo test --lib --no-default-features`
   （README 的测试入口，带 Tauri 的测试二进制在 MinGW 下会 0xc0000139 退出）不编译它。
   独立模块才能让 4 条节奏单测进入常规测试集。
3. `MqttEvent::Nudge` 必须置 `force_pull = true`，不能只置 `next_pull = 0`：
   nudge 是事件驱动的立即 pull，若只唤醒循环，进入静默期后 `should_pull` 会返回 `false`，
   nudge 反而拉不到。静默期只约束「定时兜底轮询」，不约束事件驱动的 pull。

**24 小时请求量（估算）**

| 场景 | 改前 | 改后 |
| --- | --- | --- |
| 在线且持续收到 nudge | 720 次 | 0 次（只靠推送） |
| 在线但无信号 | 720 次 | 96 次（15 分钟） |
| 离线（冷启动首 15 分钟 2 分钟一次，之后 15 分钟） | 2880 次 | ≈101 次（8 + 93） |

**验证结果**

- `cargo test --lib --no-default-features`：**39 passed, 0 failed**（原 35 + 新增
  `dsh::poll::tests::{online_with_fresh_nudge_skips_pull, online_without_signal_falls_back_slowly,
  offline_cold_start_polls_fast, offline_after_cold_window_polls_slowly}`）。
- `cargo check --lib --features desktop`：`Finished dev profile`，`EXIT=0`（worker 在桌面 feature 下编译通过）。
- 推送 1 秒内到达：**待实测**（需要运行中的服务端与桌面端，本次未做真机回归，不宣称通过）。

### Windows 端接入共享测试向量（2026-11-28）

`docs/conventions.md` 要求「三端跑同一 `shared/testvectors`」，此前只有服务端与 Android 接入了，
Windows 端没有任何一致性用例。本次在 `windows/src-tauri/src/core_domain.rs` 末尾新增
`#[cfg(test)] mod testvectors`，直接读取仓库根的共享向量：

- 覆盖 4 个向量：`lww.json`（字段四元组平局裁决）、`orset_add_wins.json`（并发 add 胜出）、
  `subtask_fields.json`（子任务字段走 LWW + 集合存活）、`tag_association.json`（标签删除后关联保留、
  投影 tags 过滤已删实体）。
- `restore.json` 不覆盖：Windows 端没有快照恢复入口，该向量由服务端与 Android 覆盖。
- 向量里的 op 是嵌套 `hlc` + `source_meta`，本端 `Op` 是扁平字段，测试内做形状转换。
- `tag_association.json` 的投影断言需要可用工作区，测试里补两条最小 op（工作区名 + 成员角色）后再断言
  `projection.tags` 为空、`task.tag_ids == ["tag-1"]`。

验证：`cargo test --lib --no-default-features` → **43 passed, 0 failed**（原 39 + 4 条向量用例）。

### Windows 端通知点击的协议激活（2026-11-28）

原生 Toast 的 `on_activated` 回调只在发送通知的那个进程内有效：应用退出后点击通知，Windows 找不到
回调对象就把点击丢掉。要让「进程不在也能点通知跳任务」，必须让通知自己声明激活方式。

- 方案：通知改用自建 Toast XML，`activationType="protocol"` + `launch="todo-ieew://open?taskId=…&workspaceId=…"`；
  启动时把 `todo-ieew` 协议写到 `HKCU\Software\Classes\todo-ieew`（`URL Protocol=""`，
  `shell\open\command = "<exe>" "%1"`）。点击时 Windows 启动第二个进程并带上 URL，
  已注册的 `tauri-plugin-single-instance` 把 argv 转发给主进程，再发 `open-task` 事件定位任务。
- 实测踩坑：Windows 经 ShellExecute 启动协议时会把 `todo-ieew://open?...` 规范成
  `todo-ieew://open/?...`（多一个斜杠），解析器必须容忍末尾斜杠，否则新进程能起来但定位信息被丢弃。
- 文件改动：
  | 文件 | 改动 |
  | --- | --- |
  | `windows/src-tauri/src/reminder/activation.rs`（新增） | `todo-ieew://open` 解析/构造、percent 编解码、注册 HKCU 协议；6 条单测 |
  | `windows/src-tauri/src/reminder/notifier.rs` | 优先 `show_windows_protocol`（windows crate 直接建 XML + Show），失败回落原 `on_activated` 版，再回落 PowerShell AUMID |
  | `windows/src-tauri/src/lib.rs` | 单实例 callback 解析 argv → 聚焦主窗口 + `open-task`；首次启动解析 `std::env::args()`（等主窗口可见，最多 10 秒）；`--test-toast` 诊断钩子 |
  | `windows/src-tauri/Cargo.toml` | 新增 `windows = 0.62`（features `Data_Xml_Dom`、`UI_Notifications`、`Win32_System_Com`） |
- 诊断：`TodoWindows.exe --test-toast` 启动 3 秒后弹一条带 `demo-task` 定位的测试通知；
  点它应唤起主窗口并提示定位到不存在的任务（demo 数据），用于确认「存活时点击」与
  「退出后点击」两条路径都通。
- 验证：`cargo test --lib --no-default-features` → **50 passed**（43 + 6 条激活单测 + 1 条
  `todo-ieew://open/?…` 规范化用例）；`cargo check --lib --features desktop` → 通过。
- 真机实测（2026-11-28，release 构建，`TodoWindows.exe --test-toast` 弹带定位的测试通知）：
  - 应用运行中点击通知：主窗口被拉到前台，右侧详情抽屉自动打开（单实例 callback 解析 argv → 转发主进程 → `open-task`）。
  - 应用退出后从通知中心点击：应用自动启动，右侧详情抽屉自动打开（`todo-ieew://` 协议 → 新进程 argv →
    首启解析 → 等主窗口可见 → 派发 `open-task`）。

### 提醒时间改为可选（2026-11-28）

提醒不再由每个任务默认携带：新建任务时提醒默认关闭，用户在面板里勾选后才写入 `remind_at`，
勾选时默认取任务开始时间；未勾选的任务不写 `remind_at`，也就不会触发提醒。

- Windows `QuickAddModal`：新增「提醒」复选框（默认不勾选）与时间输入；勾选时提醒默认 = 开始时间，
  改开始时间会带着提醒一起平移（用户手动改过提醒后不再跟随），取消勾选清空；提交时按勾选状态传
  `remindAt`（`null` 表示不提醒）。详情抽屉原有的提醒行不变（清空即不提醒）。
- Android：`TaskCommands.createTask/createTaskWithOps` 新增 `remindAtIso`（只有非空才写 `remind_at`）；
  `TaskDetailViewModel` 新增 `toggleRemind`（勾选取开始时间，没有开始时间取当前时刻，取消清空），
  `setStart` 在提醒仍等于旧开始时间时跟随平移；`TaskDetailScreen` 字段卡「提醒」行改为复选框，
  未勾选显示「不提醒」，勾选后可点行改时间。快速创建（列表底部输入框）保持不设提醒。
- 验证：`npm run check`（Windows）→ 0 errors 0 warnings；`.\gradlew.bat :feature:detail:compileDebugKotlin`
  → BUILD SUCCESSFUL；`.\gradlew.bat :core:data:testDebugUnitTest` → BUILD SUCCESSFUL。
- 未覆盖：真机上「勾选后默认开始时间」与「改开始时间提醒跟随」的交互验证需要用户装机确认。

### Windows 提醒时间 UI 重做（2026-11-28）

用户反馈 Windows 端提醒要用与「开始 / 截止」一致的设置方式，不要弹出式选择器，并且复选框要落在时间框内「分钟之后、日历图标之前」的空白处（m01470、m01585）。随后 dsh-web 把两端时间控件统一换成月历式 `DateTimePicker`（含农历，`1c12e7c`），合并时在远端版本上重建了提醒复选框。

- `QuickAddModal`：提醒行用 `DateTimePicker`（与开始 / 截止同一组件，半宽、隐藏农历副标题），启用复选框绝对定位在时间框内部右侧、日历图标之前（`z-index: 2`）；未勾选时显示「不提醒」、提交 `remindAt: null`；勾选默认取开始时间；改开始时间时未手动改过提醒则跟随平移，手动改过不跟随；取消勾选清空。布局上与「截止」同一行（右列）。
- `DetailDrawer`：同样的结构（`small` 紧凑尺寸 198×25，14px 复选框），保存仍走 `saveDraft` 的字段 diff（`null` 即清空）。
- 曾实现过「字段行 + 弹出式选择器」版本（`RemindField.svelte` / `RemindPicker.svelte`），按用户反馈整个移除。
- 合并冲突：`windows/src/components/DetailDrawer.svelte`、`QuickAddModal.svelte` 与 `1c12e7c` 冲突，解决方式是取远端版为基底、再叠加复选框语义；顺带修复 `DateTimePicker.svelte:595` 的 scoped class 选择器（`.time-chevron` 是传给 lucide 组件的 class，需 `:global()`）导致的 svelte-check 警告。
- 选择面板形态：先把下拉面板改成 `position: fixed` 按真实尺寸上下翻转定位，仍会被小窗口裁切；按用户要求（m01979）最终改为**居中弹窗**——`overlay`（`position: fixed; inset: 0`、遮罩 + 模糊、`z-index: calc(var(--z-modal) + 1)`）+ 320px 白卡 `dialog`，点遮罩 / Esc 关闭，`max-height: calc(100vh - 32px)` 兜底滚动；`@media (max-height: 560px)` 压缩月历行高（44px → 33px、字号下调），保证小窗口下「确定 / 取消」也完整露出。
- 验证：`npm run check` → 0 errors 0 warnings；puppeteer 测得新建面板提醒时间框 193×30（与截止同高）、复选框在时间框内部右侧（895→910）、日期时间文本不截断；详情抽屉提醒行 198×25、复选框 1225→1239、勾选后默认等于开始时间、点时间框打开月历弹窗「2026年11月」。三档视口（442×414 / 800×600 / 1440×900）弹窗均在视口内，小窗口 346px 高、不滚动、按钮可见。截图 `windows/shots/dialog-442x414.png`、`dialog-800x600.png`、`dialog-1440x900.png`。
- 新建任务窗口尺寸：`windows/src-tauri/src/windows.rs` 的 `open_quick_add_window` 原为 440×414（最小 360×360），时间编辑展开时弹窗需滚动；按用户要求（m02109）调高到 **440×500**（最小 380×430），让「选择几点」展开后的 384px 高弹窗完整露出。验证：视口 440×500 与 440×430 下弹窗均完整、不滚动、确定可见（截图 `windows/shots/quickadd-440x500.png`）。
- 新建面板字段（m02191）：去掉「创建后会立即保存到当前工作区。」提示，在优先级/标签之后新增备注输入框（`field-textarea`，提交时写入 `notes`）；备注是多行输入，回车换行不再触发创建（`handleKeydown` 跳过 `HTMLTextAreaElement`）；备注行 `flex: 1` 吃掉表单剩余高度（`notes-row`，textarea `height:100%; resize:none`），窗口底部不留空白。验证：`npm run check` 0/0；440×500 下表单不滚动（body 406/406）；新建写入备注后详情抽屉正确显示（截图 `windows/shots/quickadd-notes.png`、`quickadd-notes-detail.png`）。

### Windows 端邀请码注册验证（2026-11-29）

dsh-web 提交 `33dd3bd`（Windows/Android 注册流程支持邀请码，提交说明标注「未编译，构建环境交给 dsh-win 侧验证」）与 `71ee0cd`（服务端邀请制注册、管理员 API）合入后，dsh-win 侧做构建与端到端测试。

- 代码贯通：`commands.rs` 的 `register` 增加 `invite_code: Option<String>`（`normalize_optional` 空串转 None）；`sync/client.rs` 的 `RegisterBody` 增加 `#[serde(skip_serializing_if = "Option::is_none")] pub invite_code: Option<String>`；`SettingsOverlay.svelte` 注册表单多一个「邀请码（服务器首次初始化可留空）」输入，注册走 `store.register({ serverUrl, inviteCode })`。
- 构建：`npm run check` 0 errors 0 warnings；`cargo test --lib --no-default-features` 50 passed；`build-desktop.bat` release 构建通过。
- bindings：`npm run check:bindings` 首次误报不一致，根因是 `core.autocrlf=true` 把 `*.generated.ts` 检出成 CRLF 而生成器输出 LF；在 `.gitattributes` 增加 `*.generated.ts text eol=lf` 后复验 `BINDINGS_OK`。
- 端到端（本地服务端 `http://127.0.0.1:8001`，临时库，MQTT 关闭）：
  - 空库首个注册免邀请码并成为管理员（`e2e_admin`）；随后注册 `e2e_b2` 不带邀请码返回 400 `invite_required`「注册需要邀请码」，带 `INV-387T-…` 成功，复用同码返回 409 `invite_already_used`「邀请码已被使用」。
  - 真实 exe（隔离 `TODO_DATA_DIR`、CDP 端口）在「同步与数据 → 注册」填 用户名 / 密码 / 邀请码后注册成功：标题栏「已同步」，云端账户显示 `e2e_win1`、服务端地址 `http://127.0.0.1:8001`，同步状态「待推送 0 条，已拒绝 0 条」，服务端登录接口用同账号密码可登录，该邀请码随后复用被拒（409）。
  - 截图：`windows/shots/settings-invite.png`（注册表单）、`e2e-register.png`（注册成功后账户面板）。
- 结论：`33dd3bd` 的 Windows 侧改动可编译、可运行、邀请码链路端到端连通；无阻塞问题。

### Web 面板在 http 部署下的登录页修复（2026-11-29）

用 Edge + puppeteer 实测 `http://todo.ieew.cc:8001/panel`（dsh-web 部署、无浏览器测试条件）时发现：登录页显示「初始化失败：crypto.randomUUID is not a function」，点「注册 / 登录」无任何反应。

- 根因：`crypto.randomUUID()` 只在**安全上下文**（https 或 localhost）可用；生产面板以 `http://todo.ieew.cc:8001` 访问时 `window.isSecureContext === false`，`crypto.randomUUID` 为 `undefined`。`core.js` 的 `start()` 第一行 `deviceId()` 调用它即抛错，`start()` 的 catch 只把错误写进 `#login-error`，`login.js` 的 `bindLoginForm()` 从未执行，所以按钮全部失效。`todo.js` 的 `op_id` 与 `taskId` 也直接用了 `crypto.randomUUID()`，即便绕过登录页，创建任务也会崩。
- 修复：`core.js` 新增导出 `randomId()`——优先 `crypto.randomUUID()`，不可用（或抛错）时用 `crypto.getRandomValues()`（非安全上下文可用）生成 UUID v4，并有 `Math.random` 兜底；`deviceId()`、`todo.js` 的 `makeOp` 与任务 id 全部改用 `randomId()`。
- 验证（本机 `http://192.168.1.110:8001`，`isSecureContext=false`、`crypto.randomUUID=undefined`）：登录页不再报错，`panel.device = web-061efbfb-…` 正常生成；邀请码注册 `e2e_web` → 进入面板；创建任务 → 刷新后仍在；勾选完成进入「已完成」；设备页列出本 web 设备；发送通知 / 账户信息页正常；退出登录回到登录层。
- 注意：生产 `todo.ieew.cc:8001` 目前部署的仍是修复前版本，登录页依旧不可用，需要重新部署本目录的静态文件后才会生效。截图 `windows/shots/web-panel.png`。

### 其他已知遗留（不计入待办，需要环境配合）

- 服务端每次改代码都要 `systemctl --user restart todo-server`；沙箱连不上 dbus，只能由用户执行。
- 插件 ping 会把 idle 的 Trime 进程从零拉起，800ms 内跑不完初始化就会探活超时（App 误判接管）。
- 插件私有日志 `files/dsh-kit/logs/kit-*.log` 在 release 包下读不到，长期验证盲区。
