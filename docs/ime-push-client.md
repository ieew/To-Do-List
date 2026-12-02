# 中文输入法扩展客户端（dsh-kit）设计

> 状态：P0/P1/P2/P3 已真机验证，P4 服务端提醒已上线；本文是实现到现在为止的**设计契约**。
> 待办面板的 App 端桥（ContentProvider）见第十七节，插件端面板见第十八节。
> 协议以 [`server-protocol.md`](./server-protocol.md) 第十五节为准；服务端实现在 `server/app/features/dsh/`。
> 客户端代码在 [`../ime-plugin/`](../ime-plugin/)（Lua 脚本 + dex 源码 + 构建脚本）。
> 本文只写「设计上必须成立什么」，实现与之冲突时改实现或改本文，不允许两套说法。

## 一、定位与边界

### 1.1 一句话

在手机输入法 **中文输入法2（`com.nirenr.trime`）** 的进程里，用 **Lua 薄壳 + 单个 dex** 跑一套自研框架，
借宿主已有的权限等级做 **通知推送** 与 **剪贴板同步**，并能继续挂新功能。

它不是账号体系的一部分，也不产生新的账号：设备注册、登录、提醒收件人全部复用待办的
`users` / `memberships`（见第十节）。

### 1.2 目标

1. **零安装**：不装新 APK、不改输入法主题、不绑键位；从输入法「工具」里点一下就能用。
2. **一个通道两种能力**：通知（0–7 级提醒强度）与剪贴板（双向、默认不落库）。
3. **可靠性由数据库兜底**：MQTT 只做唤醒（nudge），设备主动 pull 权威数据并 ack，
   nudge 丢失不影响正确性。
4. **分层可扩展**：加一个新模块（`file.*`、待办快操作、AI 入口）不改传输层、不碰宿主 API。
5. **可离线开发**：纯逻辑（JSON、存储、协议、等级、配置）跑在不依赖 Android 的 JVM 上，能在电脑上单测。

### 1.3 非目标

- 不做端到端加密（E2EE 是后续可选项，见第十五节）。
- 不做后台常驻服务：进程被系统杀掉就停，靠下次打开工具或下次键位操作恢复。
- 不做文件/图片传输、不做消息已读回执、不做多端历史漫游 UI。
- 不替代系统推送（FCM/厂商通道）：那需要 APK 与厂商资质，选型理由见 2.2。
- 不接管待办业务数据：dsh 只读写 `dsh_*` 表，**不碰 `op_log`、不参与投影**。

### 1.4 发布版本与构建号（2026-12）

App 与插件各自维护 `major.minor.patch`，不要求两者同号，不再用 Git 提交数决定发布版本：

- `patch`：修复问题，例如 `0.3.34 → 0.3.35`；
- `minor`：功能迭代，例如 `0.3.35 → 0.4.0`（修订号归零）；
- `major`：重大升级或不兼容变更，例如 `0.4.0 → 1.0.0`（次版本、修订号归零）。

版本来源：

- App：[`android/version.properties`](../android/version.properties) 的 `versionName` 与
  `versionCode`。后者是独立正整数，**每次发布都加一**，主版本变化也不归零。
  迁移起点为 `0.1.63 / 63`，高于迁移前当前完整仓库算出的 `0.1.62 / 62`；
- 插件：[`Session.PLUGIN_VERSION`](../ime-plugin/src/java/com/dshkit/core/Session.java)，
  仍为唯一版本常量，供 `Kit.VERSION`、日志及状态上报共用，不额外引入生成类。
  本次管理方式调整保留 `0.3.34`，不伪造功能升级；
- `PROTOCOL` 是协议能力编号，不是发布版本；大版本升级也不应自动改协议号。

仓库根目录执行（普通构建**只读**版本，发布前显式运行一次）：

```bash
# 修复 / 新功能 / 重大升级，选其中一个级别
python3 tools/bump-version.py android patch
python3 tools/bump-version.py android minor
python3 tools/bump-version.py android major

# 插件独立迭代，级别同样可选 patch / minor / major
python3 tools/bump-version.py ime minor

# 只预览，不改文件
python3 tools/bump-version.py android major --dry-run
```

以上是不同升级方式的示例，**不是一次发布连续执行全部命令**。
脚本位于 [`tools/bump-version.py`](../tools/bump-version.py)，只用 Python 标准库；
它不构建、不部署、不提交，也不读 Git。App 每次升级任意一位都会同时将 `versionCode +1`；
插件只更新自己的版本常量，不修改 App。

App 构建缺少版本配置、格式不合法或构建号超出 `1..2100000000` 时必须失败，不能退回 `1`。
发布前需将版本变更与代码一同提交；同一次发布重复构建保持相同版本。
不同分支并行发布时，必须对照最新已发布构建号分配更大的编号，不能依靠这个脚本
自动协调跨分支发版。若设备已装过更大的构建号，应先把配置提高到更大的值再发版。
Git 短哈希可作为排查时的附加信息，但不能替代发布版本或安装构建号。

## 二、为什么外挂输入法

### 2.1 宿主提供的东西

| 能力 | 说明 |
| --- | --- |
| 进程长期存在 | 输入法是系统常用组件，比普通后台进程更容易被留住；但**仍会被杀**，不能假设常驻 |
| Lua 运行时 | 宿主内有 LuaJ，`rime/scripts/*.lua` 与 `rime/tools/<名字>/main.lua` 都能执行 |
| dex 加载 | 能从 Lua 里 `DexClassLoader` 加载外部 dex，等于「免安装插件」 |
| 权限 | 通知、剪贴板、网络、开机等权限随宿主授予，不需要另装应用 |
| 界面 | `LuaActivity` 能弹对话框与面板，够做状态页和调试按钮 |

### 2.2 为什么不走系统/厂商推送

- 系统推送要独立 APK + 厂商资质 + 隐私合规，违背「零安装」。
- 输入法内网络连接是本进程的 TCP，不依赖推送 SDK 保活。
- 代价是：进程死了就收不到实时 nudge。**这正是设计用 pull 兜底的原因**——上线/连上/定时都 pull，
  消息在服务端库里，晚到但不丢。

### 2.3 存活模型（必须接受的事实）

1. 工具页每次打开都可能是新进程；键位命令跑在输入法服务进程里，也可能是另一个进程。
2. 每次「工具」调用都会**新建一个 DexClassLoader**：同一份类被加载两次 → 静态字段不同 →
   两个 `Kit`、两条 MQTT 连接、重复通知。必须做单例缓存（见 5.2）。
3. Android 14+（targetSdk 35）拒绝从可写目录加载 dex：外部 dex 必须拷到私有目录并 `setReadOnly()`。
4. 因此框架只承诺 **「拉起后可用、被杀后靠下次拉起恢复」**，不承诺后台秒达。

## 三、总体架构

```
┌──────────────────────────────────────────────────────────┐
│ L0 挂载壳  scripts/dsh.lua / tools/dsh/main.lua           │
│    定位 dex → DexClassLoader → 反射 Boot → 调 kit.call()   │
└──────────────┬───────────────────────────────────────────┘
               │ kit.call(action, json) → 字符串/JSON
┌──────────────▼───────────────────────────────────────────┐
│ L1 桥接层  Boot · TrimeHost                              │
│     唯一认识 com.osfans.trime.* / AndroLua 的代码         │
├──────────────────────────────────────────────────────────┤
│ L2 内核层  Kit · Config · Store · Log · Scheduler         │
│           EventBus · Json · Protocol · Levels · Fingerprint│
├──────────────────────────────────────────────────────────┤
│ L3 能力层  HttpApi · Transport(接口) · MqttTransport(Paho) │
│           Session（nudge→pull→ack、令牌、重连）            │
├──────────────────────────────────────────────────────────┤
│ L4 模块层  NotifyModule · ClipModule · Ui                 │
│           NotifySink · ClipSource · NetWatcher            │
└──────────────┬───────────────────────────────────────────┘
               │ HTTP /v1/auth/* /v1/dsh/*    MQTT dsh/v1/…
        ┌──────▼───────────────────────────────────┐
        │ 待办服务端（FastAPI + 内嵌 amqtt broker） │
        │ dsh_* 表；op_log 不参与                   │
        └──────────────────────────────────────────┘
```

### 3.1 分层铁律（评审按这条查）

1. 依赖只向下；**L2 及以上出现 `com.osfans.trime` / `com.androlua` 即违规**（L4 的 `Ui`/`NotifySink`
   只允许用 `android.*`，且通过 `Host` 拿 `Context`）。
2. **只有 L1** 碰输入法专属 API；宿主升级只改 L1 一个文件。
3. L4 模块之间不互相调用，一律走 `EventBus`。
4. **L4 不碰 Paho**，只发 `Transport` 消息；换传输（MQTT → WebSocket）不改模块。
5. `core/` 里的纯逻辑（`Json`/`Store`/`Protocol`/`Levels`/`Config`/`Fingerprint`）不 import `android.*`，
   必须能在纯 JVM 上跑测试。

### 3.2 宿主升级只影响 L1

| 不确定点 | 被隔离在 |
| --- | --- |
| `showCustomView` / `setCandidates` / `commitText` 签名 | `TrimeHost` |
| Lua 脚本返回值语义（table→候选，string→上屏） | L0 壳 |
| 脚本目录 `Documents/rime/scripts`、`tools/` | L0 壳一处常量 |
| `LuaApplication.setSharedData` 等 AndroLua 细节 | L0 壳 |

## 四、启动、入口与生命周期

### 4.1 两条入口（都要部署，互不替代）

| 入口 | 路径 | 运行环境 | 用途 |
| --- | --- | --- | --- |
| 工具列表 | `/sdcard/Documents/rime/tools/dsh/main.lua` | AndroLua `LuaActivity` | 用户手动点「dsh」→ 出面板 |
| 键位命令 | `/sdcard/Documents/rime/scripts/dsh.lua` | 输入法服务 Lua 环境 | 绑键时用；默认不要求绑键 |

工具目录是 `tools/<名字>/main.lua` 的**目录结构**，不是 `scripts/` 下的单文件——早期版本放错目录，
点进去是空白页，这是排查清单第一条。

### 4.2 启动序列

```
点工具 / 按 DSH 键
 → L0：sharedData 里有 Boot 且 dex 的 size+mtime 没变？ → 直接 kit.call(...)
   否 → 校验 dex → 拷到 files/dsh-kit/（已存在且版本一致则跳过）→ setReadOnly()
        → DexClassLoader → Class.forName("com.dshkit.Boot") → new → boot(activity)
        → 缓存 Boot + stamp 到 LuaApplication.setSharedData
 → Boot.boot: 建 Kit → 读 config.json → 建 Store/Log/Scheduler → 注册 L4 模块
        → （auto_connect）Session.start()：登录/换令牌 → 注册设备拿票 → 连 broker → pull
 → 返回 Kit；L0 调 ui.panel 显示面板
```

任何一步失败：L0 只弹 `AlertDialog` + 写 `/sdcard/Documents/rime/logs/dsh.log`，**不抛到宿主**，
不能让输入法崩。

### 4.3 生命周期映射

| 事件 | 行为 |
| --- | --- |
| 面板打开 | 保证 Kit 在跑；`ui.panel` 显示状态并 1.5s 自动刷新 |
| 面板关闭 | 只是关界面，Session 继续（进程活着就继续收） |
| 输入法进程被杀 | 框架停；下次拉起时 `Session.start()` 先 pull，补齐期间消息 |
| 切网/断线 | `NetWatcher` 触发 + 传输层状态回调 → 指数退避重连，重连前重新注册拿新票 |
| `core.shutdown` | 主动停 Session、注销监听，用于调试与「真·停止」 |

## 五、单例与并发约束

### 5.1 一个进程只能有一个 Kit

- `Boot` 实例缓存键：`LuaApplication.setSharedData("dsh.boot", boot)` +
  `("dsh.stamp", dexSize + ":" + dexMtime)`。
- 版本变化（重新部署 dex）时 stamp 不匹配 → 丢弃旧 Boot、新加载一份。
- **已知残留**：升级 dex 前已经打开的工具页仍持有旧 Boot，会出现「旧代码 + 新 dex」的错觉；
  升级后强制停一次输入法最稳。

### 5.2 线程模型

- 网络、pull、剪贴板发送都在单一工作线程（`Scheduler` 串行队列）上执行；
- UI 回调必须 `handler.post` 回主线程；
- 通知发送、剪贴板读写都在主线程由模块自己切。

### 5.3 坑（真机踩过的，改 L0/L1 前必读）

| 现象 | 原因 | 对策 |
| --- | --- | --- |
| `IllegalArgumentException: … getFilesDir()` | 这个 LuaJ 开了 `LUA_JAVA_OO`，Java 方法要用**点号**调用，冒号会把对象当第一个参数 | L0 全部改成 `act.getFilesDir()` |
| `SecurityException: Writable dex file … not allowed` | Android 14+ 禁止加载可写 dex | 私有副本 + `setReadOnly()` |
| `main.lua:88 attempt to call nil` | `Boot.boot()` 返回的是 `Boot`，不是 `Kit` | `boot.kit()` 再调 |
| `MissingResourceException: … nls.logcat` | d8 不带 `.properties`，Paho 的 `ResourceBundle` 找不到 | 自带 `logcat` / `messages` 的 `ResourceBundle` 子类 |
| `no NetworkModule installed for scheme "tcp"` | Paho 用 ServiceLoader，dex 里没有 `META-INF/services` | 自带 `NetworkModuleService`，构建时从 jar 里删掉 Paho 的实现 |
| `SecurityException: … RECEIVER_EXPORTED` | Android 14 要求动态注册广播显式声明导出性 | 反射调用 4 参 `registerReceiver(..., 4)` |
| 重复通知 / 两条连接 | 多个 DexClassLoader 各有一份静态字段 | 5.1 的单例缓存 |

## 六、L0 ↔ dex 的 ABI

只有一个入口，保证壳足够薄：

```
kit.call(action: string, argsJson: string) -> string   // 返回 JSON 或纯文本
```

| action | 作用 |
| --- | --- |
| `core.ping` / `core.info` / `core.config` / `core.log` | 探活、状态摘要、当前生效配置、导出日志 |
| `core.shutdown` | 停 Session、注销监听 |
| `ui.panel` / `ui.close` / `ui.toast` | 面板与提示 |
| `dsh.status` / `dsh.sync` / `dsh.reconnect` / `dsh.login` / `dsh.stop` | 状态、立即 pull、重连、重新登录、停通道 |
| `notify.test` / `notify.selftest` | 按 0/1/3/6/7 各弹一条；自检渠道是否存在 |
| `clip.status` / `clip.send` / `clip.test` / `clip.peek` | 剪贴板状态、发送指定文本、测试、读当前内容 |

约束：

- 参数一律 JSON 字符串，不传 Java 对象（Lua 与 Java 之间只过字符串）。
- 返回值必须是**可打印字符串**；错误也返回字符串（`{"ok":false,"error":…}`），不抛异常。
- action 未知返回 `{"ok":false,"error":"unknown_action"}`，不崩。

## 七、消息与可靠性

### 7.1 两段式：nudge → pull → ack

```
服务端 push（写库 + 发 nudge）──MQTT──▶ 设备收到 {"t":"nudge","seq":N,"n":count}
                                           │
                                           ▼
                                    GET /v1/dsh/pull?since=cursor&limit=…
                                           │
                                           ▼
                        逐条应用（通知/剪贴板）→ 推进游标 → POST /v1/dsh/ack
```

铁律：

1. **顺序固定为「落盘 → 应用 → ack → 推进游标」**（§7.3 之后新增第一步）：收到的每条消息先写进
   本地 append-only 队列并 `fsync`，写失败就**不 ack**、留给服务端补投；落盘成功才去展示。
   理由是不对称的——「ack 了却没存下」是永久丢失，「展示了却没 ack」只是重复投递，
   而重投靠 `msg_id` 幂等。重试幂等（`msg_id` 去重），不会重复弹通知，也不会丢消息。
2. **数据库是唯一真相源**：nudge 只带 `{t,seq,n}`，丢了不影响正确性。
3. pull 分页 100，最多 20 页；每页应用完再取下一页。
4. 未知 `kind` 也要 ack 掉（否则堵住队列），只记日志不弹通知。
5. `payload.level` 决定提醒方式，**不决定是否 ack**：0 级照样 pull/ack/入库。
6. **游标回退要能自愈**：服务端换库/重编号后 `latest_seq` 可能比本地 `cursor` 小，
   这时继续带旧游标 pull 永远拉不到消息（提醒因此静默丢失）。pull 返回空且
   `latest_seq > 0 && latest_seq < cursor` 时把游标重置为 0 再拉一轮；
   服务端按 `msg_id` 幂等，重复拉取不会重复弹通知。

### 7.1.1 版本协商（§3.0.1）

插件独立分发，版本会漂移：旧 dex 配新 App、新 dex 配旧 App 都可能出现。处理方式是不做版本绑定，
而是让双方各报各的、各判各的：

| 谁 | 上报什么 | 怎么判 |
| --- | --- | --- |
| 插件 | `dsh_status` 带 `version`（dex 版本，如 `0.3.22`）与 `protocol`（协议版本，当前 `1`） | — |
| App | 把两者存进 `ImeStatus`，界面按需要提示 | 插件 `protocol` 偏旧 → 提示更新 dex、降级使用；偏新 → 提示更新 App、忽略不认识的能力 |

`protocol == 0` 有两种可能，处理上要分开：

- **App 刚重装 / 插件还没连上**：还没收到过 version，此时 `0` 只是「不知道」，**不提示**；
- **已经连上却报不出 protocol**：说明是没这个字段的旧插件，**提示更新 dex**。

判定写成 `if (protocol == 0) connected else protocol < 期望值`——把「未知」和「过旧」分开，
否则 App 一重装就会看到「插件版本过旧」，让用户白白去换 dex。

协议只增不改：新能力都放新字段/新方法，旧端读到不认识的字段直接跳过，不报错。

启动自检：插件 boot 时查 `com.todo.android` 是否安装，没装就停在「未授权」，不建连接、
不按退避重试（否则会一直空转刷日志）。查包只问 PackageManager，不扫描文件系统。

### 7.2 兜底与重连

| 机制 | 参数 | 说明 |
| --- | --- | --- |
| 连上先 pull | 一次 | 覆盖离线期间的消息 |
| 定时兜底 pull | 120s | 防 nudge 丢失/漏收 |
| 断线重连 | 2s 起，×2，上限 60s，**带 ±30% jitter** | 自己接管，不用 Paho 的 `isAutomaticReconnect`（§5.3） |
| 重连单飞 | — | 同一时刻只挂一个退避任务；手动重连/网络回调的重复触发合并成一次；`kick` 会作废排队的旧退避 |
| HTTP 超时 | 连接 6s / 读 10s | 服务端不可达时快速失败、快速退避，不会一次卡 20s |
| MQTT keepalive | `config.keep_alive`（默认 60s，限 15–600） | 与 Paho 的 ping 对应 |

### 7.3 凭据生命周期

- **access token**（由设备凭证换取的短票据）存私有 `prefs.json`；**refresh token 不再落盘**
  （插件只持设备凭证，见 §21.2）；`config.json` 里的 username/password 已废弃，读到会告警。
- **设备票据持久化**（§5.1）：`device_id`、票据、过期时刻、broker 端点整段用 `Secret` 加密存
  `prefs.json` 的 `device_ticket`。冷启动先试这张旧票，票据可用（剩余 > 60 秒）就直接连，
  不再打一次 `POST /v1/dsh/devices/.../refresh`。票据 TTL 已从 10 分钟提到 60 分钟，
  正常重启几乎总能命中。票不可用才走 HTTP 续期，续期成功立刻覆盖本地缓存。
- **连续失败三次强制续期**（§5.3）：连续 3 次连不上就不再信本地票（它可能已被服务端提前作废），
  强制走一次完整续期拿确定答案；成功连上后计数归零。
- **退避带 jitter**（§5.2）：`delay = min(2s * 2^n, 60s) * (0.7 + random*0.6)`。
  抖动是为了摊开「服务端重启 → 所有设备同一秒回来」的尖峰，不是装饰。
- **设备是一等公民**：`POST /v1/dsh/devices/register` 返回 `device_id` + 短票据（默认 10 分钟）+ MQTT 参数。
- **设备票据只放内存**，不落盘；每次重连重新注册续期。
- 吊销（`POST /v1/dsh/devices/{id}/revoke`）后票据立即失效、连接被踢，重新注册返回 `409`；
  恢复要换新 `device_id`。

### 7.4 本地状态（`prefs.json` 与消息队列）

`prefs.json` 只放「小、可丢、可重建」的元信息：

| 键 | 含义 |
| --- | --- |
| `device_id` | 本机设备 id（`dsh-xxxxxxxx`） |
| `cursor` | pull 游标（已确认的最大 seq） |
| `access` / `access_exp` | 由设备凭证换来的 access token 与过期时间 |
| `credential` / `credential_exp` | 设备凭证（加密）与过期时间 |

原子写：写临时文件 → `rename`。损坏时备份为 `prefs.json.bad` 并重建。

消息本身不进 `prefs.json`，走 append-only 队列（§7.5）。

### 7.5 消息队列（append-only JSONL）

`files/dsh-kit/queue/YYYYMMDD.jsonl`，每行一条记录：

```
{"op":"msg","seq":123,"id":"msg-…","kind":"notify","payload":{…},"at":…}
{"op":"done","id":"msg-…","seq":0,"shown":true,"at":…}
```

- **写入**：收消息 = 一次 append + `fsync`（O(1)）；写完才进入展示与 ack。
- **重放**：冷启动时读当天与前一天的队列文件重建内存状态（`done` 覆盖 `msg`），
  未 `done` 的逐条重新交给模块处理，处理成功才补 ack（ack 与下一轮 pull 合并发送）。
- **留档**：「最近 50 条通知」直接从队列尾部读，不再单独维护 `notify_inbox`；
  幂等判据也从 `notify_seen` 的 200 个 id 换成「队列里有没有这条记录」。
- **清理**：已完成且超过 24 小时的文件删除；仍有未完成记录的文件一律保留。
- **迁移**：升级前 `prefs.json` 里的 `notify_seen` 会一次性写成 `done` 记录，
  老用户重装后不会把几十条旧通知再弹一遍。

为什么是 JSONL 而不是 SQLite：插件是注入输入法进程的 dex，多一个依赖就多一个加载失败点；
而队列只需要「追加」和「顺序重放」，这两个动作 JSONL 都能做，且写入量与已积累的条数无关——
旧实现每条消息要把 `notify_seen`(200) 与 `notify_inbox`(50) 两份数组各全量重写一次，
条数越多写得越多；现在每条固定一行。实测 20 条通知的写盘量：队列 3,420 B，旧方案 23,105 B。

## 八、通知：0–7 级

等级**只决定提醒方式，不代表通知可以丢**。0 级也会进通知中心，只是不打扰。

| 等级 | 渠道 | 提醒方式 |
| --- | --- | --- |
| 0 | `dsh_kit_l_min`（LOW） | 静默进通知中心，归入「不重要」；不悬浮、不出声、不震动 |
| 1–2 | `dsh_kit_l_center`（DEFAULT） | 通知中心；不悬浮、不出声、不震动 |
| 3–5 | `dsh_kit_l_heads`（HIGH） | 悬浮通知 |
| 6 | `dsh_kit_l_vibrate`（HIGH） | 悬浮 + 震动 |
| 7 | `dsh_kit_l_alert`（HIGH） | 悬浮 + 震动 + 响声 |

实现要点：

- **渠道重要性创建后不可改**，所以一档一条渠道，渠道 id 与名字一次定死；改档位等于换渠道。
- `dsh_kit_state`（MIN）保留给「框架自身状态」这类内部提示，不用于业务消息。
- 等级来源优先级：`payload.level` > 服务端顶层 `level`（服务端已合并进 payload）>
  `config.default_level`（默认 3）；老格式 `payload.silent=true` 视为 1 级。
- 纯逻辑在 `Levels`，Android 侧只负责落地；`tools/test.sh` 覆盖 0/1/2/…/7 的映射。
- API 25 及以下没有渠道概念：退回 `priority` + `setSound`/`setVibrate`，此时「静音悬浮」做不到。
- 同一 `msg_id` 只弹一次：`Fingerprint` 记录最近投递，服务端重复投递不重复打扰。
- 点击通知默认打开输入法/面板；回到具体任务需要服务端带 `payload.task_id`（P4 已带，跳转未实现）。

## 九、剪贴板

- **本机复制 → 发布**：`ClipSource` 监听 `OnPrimaryClipChanged`，取文本，取当前前台包名
  （`ignore_apps` 命中则不传），算指纹，`POST /v1/dsh/clip`；
- **服务端 → 其他在线设备**：默认 `clip_persist=false`，只做 MQTT 直传，对端离线就丢；
- **对端来 → 写入本地**：`ClipModule` 写剪贴板并记指纹，`ClipSource` 看到同一指纹丢弃（防回流）；
- 只传文本，上限 32 KiB；同段文字 2 秒内重复触发只发一次；
- `clip_enabled` 总开关（默认 true）；`clip.status` / `clip.test` 用于面板自检；
- 目标语义：用户 token 调用时 `device_id` 是**接收方**；设备票据调用时来源设备被排除。
- **上行必须用设备票据**（`X-Dsh-Device-Id` + `X-Dsh-Ticket`）：服务端据此把本机当来源、不回显。
  不能用「用户 token + 自己的 device_id」——那会被当成「只发给这一台」，等于发给自己。
  票据缺失时才退化为用户 token，且**不带** `device_id`（此时无法排除自己，靠客户端指纹去重兜底）。

## 十、账号与设备（复用待办账号）

这是 P4 之后定下的硬约束：**推送通道没有自己的账号体系**。

1. 登录：`POST /v1/auth/login`，账号就是待办账号；没有「dsh 用户」概念。
2. 设备：必须在该账号下用待办 JWT 注册；`dsh_devices` 只是附加表，`user_id` 外键指向待办用户。
3. 鉴权：
   - 设备管理、push、state → `Authorization: Bearer <access_token>`；
   - pull / ack / MQTT → 设备票据（HMAC，由服务端 `jwt_secret` 派生，校验不读库）。
4. 多设备：同一账号可注册多台（手机、CLI、网页），push 不带 `device_id` = 广播全部设备，各自 ack。
5. 吊销：立即踢线 + 票据失效，设备不能再用。
6. 服务端提醒（P4）的收件人 = 工作区成员，走同一套账号；`dsh_reminder_fires` 只保证不重复推。
7. **Android 插件不保存账号密码**：账号只由待办 App 持有；App 通过 `dsh_authorize` 代为注册
   `platform="android-ime"` 设备并下发 10 分钟票据 + **设备级凭证**；插件只持久化
   `device_id`、加密后的 `credential`、游标与 `notify_seen`，不保存账号密码/账号 refresh token。
8. **App 与插件是两个设备**：App 注册 `dsh-app-*`（通知/提醒 pull），插件注册 `dsh-ime-*`
   （剪贴板 pull/上行）；不共用 `device_id`，避免 ack/游标互相覆盖。
9. **设备级凭证自主续期**：插件用 `POST /v1/dsh/devices/refresh` 换新票据并轮换凭证
   （见 `server-protocol.md` §15.12）；App 吊销设备后凭证立即失效。

## 十一、界面

### 11.1 面板（`Ui`）

工具入口打开后显示一个可滚动面板：

- 顶部：连接状态、服务器、设备 id、游标、MQTT 状态、错误摘要；
- 按钮：**重连 / 测试通知 / 剪贴测试 / 复制日志 / 刷新 / 清空日志 / 关闭**；
- 面板可见时每 1.5s 自动刷新状态；
- 「测试通知」依次按 0/1/3/6/7 弹 5 条，用于逐档验证渠道与系统权限；
- 「复制日志」把最近日志送到剪贴板，方便贴给排查方。

### 11.2 键位（可选）

默认不要求绑键。要绑就用 `rime/scripts/dsh.lua`（`dsh` 命令 → `ui.panel`）。
**不修改主题文件**，主题升级不受影响。

待办面板另有入口 `rime/scripts/dsh_todo.lua`（候选栏按钮，见第十八节；常驻通知直接走进程内广播），
与状态面板相互独立：一个管通道，一个管待办。

## 十二、安全

| 面 | 做法 |
| --- | --- |
| 账号密码 | 只用于首次登录；换到 refresh_token 后建议从 `config.json` 删除 password |
| 令牌 | access/refresh 存私有目录 `files/dsh-kit/prefs.json`；设备票据只在内存 |
| dex | 拷进私有目录并 `setReadOnly()`；只从固定路径加载，不远程拉 dex |
| MQTT | 每设备独立 `username=device_id`、`password=票据`，只允许订/发自己的 `in|out` |
| 日志 | 不含密码/票据；日志可直接外发用于排查（仍建议检查路径与设备名） |
| 剪贴板 | 默认不落库；`ignore_apps` 可屏蔽银行类应用；只传文本、限长 |

## 十三、目录与配置

```
/sdcard/Documents/rime/
├── scripts/dsh.lua                    键位入口（可选）
├── scripts/dsh_todo.lua               待办面板入口（候选栏按钮；通知点击不再用它）
├── scripts/dsh-kit.dex                部署的 dex（约 310 KB，含 Paho）
├── scripts/dsh.d/config.json          用户可见配置
├── tools/dsh/main.lua                 工具入口（必须这个目录结构）
└── logs/dsh.log                       L0 启动日志；logs/kit-YYYYMMDD.log 框架日志镜像

/data/data/com.nirenr.trime/
├── files/dsh-kit/dsh-kit.dex          dex 运行副本（只读）
├── files/dsh-kit/prefs.json           游标、令牌、deviceId
├── files/dsh-kit/logs/                滚动日志
└── files/dsh-kit/paho/                Paho 在途消息持久化
```

`config.json` 键：

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `server` | `http://127.0.0.1:8000` | 待办服务端地址 |
| `username` / `password` | 空 | 待办账号 |
| `device_name` | `手机` | 设备显示名 |
| `device_id` | 空 | 复用已有设备时填；空则新注册 |
| `auto_connect` | `true` | 启动即连 |
| `default_level` | `3` | 消息没带 level 时用 |
| `clip_enabled` | `true` | 剪贴板同步总开关 |
| `keep_alive` | `60` | MQTT keepalive 秒 |
| `ignore_apps` | `[]` | 剪贴板忽略的包名 |

## 十四、测试与验收

### 14.1 三层测试

| 层 | 内容 |
| --- | --- |
| 纯 JVM | `Json` / `Store` / `Protocol` / `Levels` / `Config` / `Fingerprint`，69 项 |
| 端到端（电脑） | 起临时服务端 + 内嵌 broker，跑登录、注册、push→pull→ack、断线重连、剪贴板不回流 |
| 真机 | 工具入口出面板；收到 L0/L6/L7 三档；剪贴板双向；杀进程后重开能补收 |

### 14.2 验收清单

- [ ] 输入法「工具」→ `dsh` 打开面板，状态显示「已连接」
- [ ] `notify.test` 五档渠道行为符合表格（尤其 L0 静默、L7 有声音）
- [ ] 断网 30s 后恢复，自动重连且补齐这期间的消息
- [ ] 手机复制文本，对端（CLI/网页）立即收到；对端回写，手机剪贴板变化且不回流
- [ ] 强制停止输入法再打开，`cursor` 未丢、不重复弹旧通知
- [ ] 吊销设备后，手机重连被拒并在日志里看到原因

## 十五、已知限制与后续

| 限制 | 现状 | 后续 |
| --- | --- | --- |
| 进程死了收不到 | 靠 pull 兜底 | 可选：前台服务/无障碍保活（代价大，暂不做） |
| 没有 E2EE | 服务端可见明文 | 可加端到端公钥，服务端只转发密文 |
| 剪贴板默认不落库 | 对端离线丢失 | 服务端已有 `clip_persist` 开关 |
| 通知点击只在面板 | 未跳转到具体任务 | 服务端已带 `task_id`，客户端可加 URI 跳转 |
| 面板不能改配置 | 改 `config.json` 后重开 | 可加表单编辑（注意别回写密码） |
| 只支持 Android | 输入法宿主限定 | 无计划 |

## 十六、排障顺序

1. 点工具没反应 → 看 `/sdcard/Documents/rime/logs/dsh.log`，确认 `tools/dsh/main.lua` 存在。
2. 出「启动失败」弹窗 → 按 5.3 的坑表对号入座（点号调用 / 可写 dex / 缺类）。
3. 面板显示未连接 → `core.info` 看 `server` 是否可达；`/v1/dsh/*` 是否被反代挡住。
4. 能连但不收通知 → 服务端 `GET /v1/dsh/state` 看 `pending`；`dsh.sync` 手动 pull；
   注意 0 级本来就静默，只在通知中心「不重要」里。
5. 通知重复 → 检查是否多份 dex/多个 Boot；强停输入法再试。
6. 剪贴板单向 → 对端设备是否在线；`clip_enabled`；`ignore_apps` 是否命中当前应用。

## 十七、待办面板桥（App 端 `feature/ime`）

> 输入法里的「待办面板」读的是待办 App 的本地数据。插件（dsh-kit）没有自己的数据库和同步，
> 因此 App 必须提供一个跨进程接口。本节契约由 `android/feature/ime` 实现，插件侧只调 `ContentResolver`。

### 17.1 为什么不是插件自己同步

1. 插件跑在 `com.nirenr.trime` 进程，注入的 dex 没有 manifest，拿不到待办账号的登录态与令牌，也没有 Room 库；
2. 自己同步 = 复制待办的全部 op/同步逻辑（约 2.5k–3.5k 行），两边各自维护 HLC 与冲突解决，必然分叉；
3. `ContentProvider` 是 Android 上最轻的跨进程契约：插件只调 `ContentResolver`，App 未运行时 provider 会把进程拉起。

### 17.1.1 前置条件：宿主必须「看得见」App（2026-12 实测）

**Android 11+ 的包可见性会挡住 ContentProvider**，而 `com.nirenr.trime` 的 manifest
没有任何 `<queries>` 声明（`dumpsys package com.nirenr.trime` 的 `Queries:` 段三项全空）。
后果是插件每次调用都拿到：

```
W/todo/auth 取授权失败：NO_PROVIDER：Unknown authority com.todo.android.ime
```

注意这个坑：`adb shell` / root 身份**不受**包可见性限制，命令行 `content query` 能通、
App 里不行。排查时看到「shell 能查、插件不能查」，别怀疑 URI 或权限，就是可见性。

三条出路，按代价排序：

| 方式 | 做法 | 代价 |
| --- | --- | --- |
| 强制可查询 | KernelSU/Magisk 在 `post-fs-data.d/` 里 `setprop debug.pm.forceQueryablePackages com.todo.android`，重启 | 不用改 APK；但属性只在 PMS 构建时读一次，必须重启才生效 |
| 改宿主 APK | 反编译 Trime 的 manifest，加 `<queries><provider android:authorities="com.todo.android.ime"/></queries>`，重签名重装 | 签名变化要卸载重装，Trime 应用内设置重置（Rime 配置在 /sdcard 不受影响） |
| 换通路 | App 把结果写成共享文件供插件读；或者反方向用显式广播 | 要重新设计，实时性下降 |

在可见性解决之前，插件侧的正确行为是**如实报「待办 App 未就绪」并做有限重试**，
不能说成「未授权」——否则用户会去 App 里反复点授权，永远修不好。

**反方向同样会被挡，而且 App 这边能自己修。** App 的通道判活（`ImeProbe`）用
`sendOrderedBroadcast(Intent(ACTION_CMD).setPackage("com.nirenr.trime"))` 问插件
「你还在吗」，接收者解析在 AMS 里走 `queryIntentReceivers(..., filterCallingUid)`，
调用方 uid 一样参与 `AppsFilter` 过滤。App 的 manifest 以前没有任何 `<queries>`，
于是插件明明活着也 800ms 无应答，连锁后果是：

1. `mode` 从 `DshMode.IME` 掉到 `DshMode.SELF`，App 自己再建一条 MQTT——正是设计要避免的
   「两条长连接同时在线」；
2. 设置页显示「降级通道 · 插件无应答」；
3. `imeVersion` / `imeProtocol` 拿不到、停在 0，等 App 自己连上后
   `imeProtocolOutdated = (imeProtocol == 0 && connected)` 成立 → 误报「输入法插件版本过旧」。

修法只需在 App 的 manifest 里声明要看的那个包：

```xml
<queries>
    <package android:name="com.nirenr.trime" />
</queries>
```

这一条对我们自己的 App 完全合法，也不需要用户做任何事，和插件侧那个改不动的死结不同。

### 17.2 模块

| 项 | 值 |
| --- | --- |
| 模块 | `:feature:ime`（`android/feature/ime`） |
| namespace | `com.todo.android.feature.ime` |
| 依赖 | `core:data`、`core:domain`、coroutines、hilt |
| 注册 | `settings.gradle.kts` include；`app/build.gradle.kts` implementation |
| 组件 | 模块自带 `AndroidManifest.xml` 声明 provider，App 主 manifest 不动 |

实现文件：

- `ImeContract.kt`：URI、列名、参数、方法名常量的唯一出处；
- `ImeQueries.kt`：三类任务的纯函数筛选/排序（可单测）；
- `ImeTaskProvider.kt`：`ContentProvider`，读取拿 `ProjectionHolder.projection` 首帧，写入走 `TaskCommands`。

### 17.3 契约

Authority：`com.todo.android.ime`。

读取：

```
content://com.todo.android.ime/tasks?scope=waiting|upcoming|completed&limit=20
```

- `scope` 缺省 `waiting`；`limit` 缺省 20，上限 50；未知 `scope` 抛 `IllegalArgumentException`；
- 返回 `MatrixCursor`，列见 `ImeContract.READ_COLUMNS`：
  `task_id, title, start_at, due_at, priority, list_id, list_name, workspace_id, overdue, completed_at`；
- `start_at` / `due_at` / `completed_at` 为毫秒时间戳（`0` 表示没有）；`overdue` 为 `0/1`。

三个 `scope` 的语义：

| scope | 含义 |
| --- | --- |
| `waiting` | 未完成且已开始；逾期优先，再按截止/开始/order |
| `upcoming` | 未完成、`start_at` 落在未来 36 小时内；按开始时间升序 |
| `completed` | **已完成、且完成时间落在最近 3 个自然日内**；按完成时间倒序 |

`completed` 另外通过 `cursor.extras["total"]` 带出**窗口内已完成的全部条数**（不受 `limit` 影响）。
插件据此显示「已完成 3/12」并判断还要不要给「加载更多」。老版本 App 没有这个 extra 时
插件回落到不显示分母，不影响列表本身。

窗口天数用的是 `TaskScoping.isWithinLocalDays(..., 3)`，和 App 内「今天」分组的已完成窗口
同一套本地日界算法——**是自然日，不是滚动 72 小时**。

快速添加：

```
ContentResolver.insert(content://com.todo.android.ime/tasks, {title, list_id?, workspace_id?})
```

- `title` 必填，trim 后 1–500 字；
- `list_id` 缺省取 `smart` 清单，再缺省取第一个清单；`workspace_id` 缺省取当前工作区；
- 内部调 `TaskCommands.createTask(start_at=now, due_at=now+7d)`，与 App 内快速添加是同一条 op 管道；
- 返回新任务 `content://…/tasks/<task_id>`（插件不需要该 id，仅作确认）。

勾选完成：

```
ContentResolver.call(content://com.todo.android.ime/tasks, "set_done", taskId, {done: Boolean})
```

- `taskId` 走 `arg` 或 `extras.task_id`；`done` 缺省 true；
- 内部调 `TaskCommands.setDone(taskId, activeWorkspaceId, done)`；
- 返回 `Bundle{ok=true}`。

删除任务：

```
ContentResolver.call(content://com.todo.android.ime/tasks, "delete_task", taskId, {})
```

- 与 App 内删除同一条管道：`TaskCommands.updateField(taskId, activeWorkspaceId, __deleted, true)`（写墓碑，不做物理删除）；
- 返回 `Bundle{ok=true}`；
- **插件侧在调用前必须弹二次确认**（取消 / 删除），避免误触删除。

其它方法（`update` / 未知 `call`）一律抛 `UnsupportedOperationException`，插件按「不可用」处理。

#### 17.3.1 dsh 通道相关方法（2026-11-25 新增）

| 方法 | 调用方 | 入参 / 返回 |
| --- | --- | --- |
| `dsh_authorize` | 插件 | 无入参；返回 `server`、`user_id`、`device_id`、`credential`、`credential_expires_at`、`dnd_enabled`、`dnd_start`、`dnd_end`、`reminder_lead`、`notifications` |
| `dsh_credential_update` | 插件 | `{credential, credential_expires_at}`；App 只接受不更旧的过期时间 |
| `dsh_status` | 插件 | `{connected, error}` → 写入 meta，设置页展示 |
| `dsh_nudge` | 插件 | 无；触发 App 立即 pull |
| `dsh_sync` | 插件 | `{sync_seq, sync_ws}`；数据变更信号的 seq 与受影响工作区（逗号分隔），App 据此跑 op 同步 |
| `dsh_claim_reminder` | 插件 | `{task_id, workspace_id, remind_at}` → `{claimed}`；`claimed=false` 表示 App 已展示 |

- 认领表在 App 的 Room `dsh_claim`，键为 `workspace_id|task_id|remind_at`；
- 凭证只通过这个受 UID 校验的 provider 传递，插件不保存账号密码；
- 插件续期轮换后必须回写，否则 App 侧看到的仍是旧凭证。

**认领的定位（§8.1）：它是去重优化，不是正确性依赖。**

| 层 | 键 | 作用 | 失效后果 |
| --- | --- | --- | --- |
| 服务端 `msg_id` 唯一 | `msg_id` | 生产端重试幂等 | 重复落库 |
| 服务端 ack + 游标 | `(device_id, seq)` | 至少一次投递 | 重复投递（不是重复展示） |
| 客户端本地队列 | `msg_id` | 重复投递只展示一次 | 重复展示 |
| 客户端认领 | `workspace\|task\|remind_at` | 多端只有一个展示者 | 两边都弹 |

规则（插件侧）：

- 认领最多等 **800ms**；超时、provider 不可用、返回里没有 `claimed` 字段，一律**照常展示**；
- 只有拿到明确的 `claimed=false` 才跳过——那表示对方已经弹过；
- App 侧保持原语义（抢不到就不弹）：它是降级通道，多让一步是合理的。

最坏情况从「两边都不弹」变成「偶尔重复一次」，这与 §0.1「实时性优先于省资源」的取舍一致。

### 17.4 两类任务

| scope | 条件 | 排序 |
| --- | --- | --- |
| `waiting` | 未完成，`start_at` 为空或已过 | 逾期优先 → `due_at` → `start_at` → `order` |
| `upcoming` | 未完成，`start_at` ∈ (now, now+36h] | `start_at` → `order` |

`upcoming` 的 36 小时窗口常量在 `ImeContract.UPCOMING_WINDOW_MS`，改窗口只改这一处。

### 17.5 安全

- 插件是注入 dex，没有自己的 manifest，无法声明 signature 权限 → provider `exported=true`；
- 每次调用用 `Binder.getCallingUid()` + `PackageManager.getPackagesForUid` 校验包名，
  只放行 `com.nirenr.trime`（`ImeContract.CALLER_PACKAGE`）与本 App 自己；
- 只暴露读取、添加、完成；不暴露删除、编辑、成员、历史；
- provider 进程被拉起时，`ContentProvider.onCreate` 先于 `Application.onCreate`，
  但 `query/insert/call` 由 binder 线程进入，此时 Hilt 已初始化，可以安全取 `EntryPoint`；
  因此 `onCreate` 里不碰 Hilt，只在 `query/insert/call` 里取。

### 17.6 构建与安装

- 只新增模块，App 现有界面与逻辑不变；
- 用户 `assembleDebug` 覆盖安装一次即可；插件侧通过 `ContentResolver` 探测 provider 是否存在
  （`IllegalArgumentException` / `SecurityException` 视为未安装或未授权）；
- 服务端无改动。

### 17.7 降级

插件侧（dsh-kit）对任何 provider 错误都表现为「待办不可用」：

- provider 不存在（App 未安装）→ 面板提示「未安装待办 App」；
- `SecurityException` → 提示「App 拒绝调用」；
- 其它异常 → 面板显示错误摘要，日志记一条。

### 17.8 验收

- [ ] `adb shell content query --uri content://com.todo.android.ime/tasks?scope=waiting` 有数据（或空集）
- [ ] `?scope=completed&limit=3` 只返回最近 3 个自然日完成的，按完成时间倒序；
      `dumpsys` 或 `extras` 里能读到 `total`（窗口内总数，不受 limit 影响）
- [ ] 插件面板显示的任务与 App 内一致
- [ ] 插件添加任务后 App 内立即可见（同一 op 管道）
- [ ] 插件勾选后 App 内状态同步变化
- [ ] 非 `com.nirenr.trime` 调用被 `SecurityException` 拒绝

## 十八、待办面板（插件端 dsh-kit）

> 数据契约见第十七节（App 端 `feature/ime`）。本节只写插件侧：入口、悬浮窗、通知、开关。

### 18.1 三个入口

| 入口 | 用户动作 | 实现 | 运行环境 |
| --- | --- | --- | --- |
| 工具页开关 | 输入法 → 工具 → dsh → 开关 | `Ui.attachActivity` 里的两个 CheckBox | LuaActivity |
| 候选栏按钮 | 点候选栏上的「待办」 | 主题 `preset_keys` 的 `command = "dsh_todo.lua"` | 输入法服务（有 `service`） |
| 常驻通知 | 点通知 | `TodoNotice` 的 PendingIntent 发本地广播 `com.dshkit.todo.TOGGLE`，进程内动态注册的接收器收到后调 `overlay.toggle()` | 输入法服务（进程内广播，不出界面） |

三个入口最后都落到 `kit.call("todo.toggle")`：悬浮窗开着就收，没开就唤出。
工具页里的开关是「开/关」而不是「唤起」，与它们语义不同。

### 18.2 悬浮窗

- 类型：API 26+ `TYPE_APPLICATION_OVERLAY`（2038），以下 `TYPE_PHONE`（2002）；
- 权限：`SYSTEM_ALERT_WINDOW`，宿主的 manifest 已声明，但**需要用户在系统设置里授予**
  （「显示在其他应用上层」）。未授予时 `TodoOverlay.show()` 直接返回，`Kit.call` 弹 toast 提示；
- 可拖动：标题栏按住拖，松手把 `x/y` 存 `SharedPreferences("dsh_todo_overlay")`，下次原位弹出；
- 尺寸：宽 `min(屏宽-32dp, 380dp)`，高 `min(屏高×58%, 520dp)`；默认位置在屏幕偏上，避开键盘；
- 面板内容（`TodoPanelView`）：
  - 两处 MIUI 手势条风格抓手：顶部抓手拖动移动窗口；底部抓手上下拖改高度；手指停在窗口左/右边缘 24dp 内约 0.5 秒会锁定「该侧宽度+高度」联动模式，松手即解锁；水平拖动中胶囊聚成圆点并跟随手指；位置/宽高持久化到 SharedPreferences；
  - 悬浮窗默认 `FLAG_NOT_FOCUSABLE`：弹出面板不抢输入焦点、不会收掉已弹出的输入法；点快速添加输入框时才临时切可聚焦并唤起键盘；
  - 视觉与待办 App 一致（`core/designsystem` 的 `Tokens.light`）：白卡片底、1dp 描边、20dp 圆角、蓝主色（#3B82F6）、灰阶文字；任务行间 1dp 淡分割线；
  - 标题栏（拖动区）+ 文字按钮「刷新」「关闭」（浅灰圆角底，13sp，触控区 34dp 高）；
  - 「等待完成」列表（逾期优先，红字标逾期）；
  - 「即将开始 · 36 小时」列表；
  - 「已完成」区（2026-12 新增）：**默认折叠**，标题显示「已完成 3/12 ▸」，点一下展开/收起。
    只看最近 3 个自然日完成的，按完成时间倒序；默认加载 3 条，点「加载更多（+4）」
    每次多要 4 条（`limit` 3→7→11…）。任务标题置灰并加删除线，副行显示「今天 14:03 完成 · 列表名」，
    勾选框是勾上的，**点一下就是取消完成**（回到上面两个列表）。
    没有已完成任务时整区不出现；老版本 App 不认 `completed` scope 时同样整区隐藏，不影响其它列表；
  - 每区最多 8 行，多的显示「还有 N 条，去 App 里看」（已完成区不受这条限制，它有自己的分页）；
  - 长按任务弹快捷菜单：完成 / 复制标题 / 删除（删除前弹二次确认）/ 取消；
  - 底部快速添加输入框 + 「添加」按钮（键盘回车也提交）；
  - 刷新失败只提示、保留旧列表，不清空（「一点刷新任务全没了」的修复）；
- 数据：`TodoClient` 调 `content://com.todo.android.ime`（契约 17.3），所有调用在后台线程，结果回主线程；
- 降级：provider 不存在/被拒 → 面板顶部一行提示，不崩、不阻塞输入法。

#### 18.2.1 多实例保护（为什么不会叠成好几层）

dsh-kit 是注入进宿主进程的，每个 Lua 入口（工具页、`dsh.lua`、主题钩子）都可能新建
自己的 `DexClassLoader`；而 `LuaApplication.setSharedData` 只能可靠地存字符串，
存 Java 对象（`Boot`）读回来是 `nil`——所以**进程里可能同时存在好几个 `Kit` 实例**。
以前每个 Kit 都会建自己的悬浮窗，结果是三层叠在一起，关闭要点三次；点一次通知也会
因为多个接收器收到多次 toggle 而「关了又开」。

现在用进程级标记 `System.getProperty("dshkit.overlay.owner")` 只让**第一个**实例拥有窗口：

- 其余实例的 `show/hide/toggle` 不再建窗口，而是发同进程广播
  `com.dshkit.todo.OVERLAY_REQ`（带 `action`），由主实例的 `TodoOverlay` 执行；
- 常驻通知的切换广播（`com.dshkit.todo.TOGGLE`）也只由主实例注册，
  其余实例用同一个广播 PendingIntent（`System` 属性 `dshkit.toggle.registered` 判断）；
- 效果：点一次关闭就全关，点一次通知只切换一次；不同入口（候选栏按钮 / 工具页）
  操作的都是同一个窗口。

再有：**多余实例尽量不创建、创建了也不干活**：

- `dsh_boot.lua` / `dsh.lua` / `dsh_todo.lua` 开头都看进程级标记 `dshkit.kit.primary`，
  已有主实例就直接返回（`dsh.lua` / `dsh_todo.lua` 改发广播），不再新建 `DexClassLoader`；
- 只有工具页（`tools/dsh/main.lua`）在已有主实例时还会建一个**空壳 Kit**——
  它只用来把设置界面画出来，不启动 Session/剪贴板/网络监听，状态里会注明
  「附加实例：网络/剪贴板/通知由主实例负责」，`dsh.sync` / `dsh.reconnect` / 重载配置
  也都只对主实例生效；
- 效果：进程里通常只有 1 个干活的实例；打开工具页多出的那个对象不连 MQTT、不起线程。

### 18.3 常驻通知

- 渠道 `dsh_kit_todo_v2`（DEFAULT，静默，不响不震）。渠道 importance 建好就不可改，
  提级必须换新的渠道 id，所以历史上从 `dsh_kit_todo` 换到 `dsh_kit_todo_v2`，旧 id 不删；
- **分组必须独立**：`dsh_kit.todo`，不能和提醒通知共用 `dsh_kit`。同一个 groupKey 下的多条
  通知（哪怕没有 GROUP_SUMMARY）会被系统折叠成一张卡片，共用分组时只要有几条提醒在，
  常驻通知就跟着被收进「更多通知」；
- 权限判断按**实际发布的那条渠道**查（`canNotifyChannel(CH_TODO)`）。早先写的是
  `canNotify(1)`，它查的是「dsh 通知中心」，用户关掉那条渠道时常驻通知会被误判成
  「通知权限被关」；
- `ongoing=true`、不可划掉；点击 → 发一条本地广播 `com.dshkit.todo.TOGGLE`，
  `TodoNotice` 在进程内动态注册的接收器收到后调 `overlay.toggle()`，全程不出界面；
- **为什么不经过 Activity**：dex 注入在宿主进程里，`Context.registerReceiver` 注册的
  接收器不需要 manifest 声明，通知点击可以直接发广播，不用再闪 `LuaActivity`；
  Android 13+ 动态注册必须带 flags，这里用反射调 API 26+ 的带 flags 重载、
  传 `RECEIVER_NOT_EXPORTED`（发送方是宿主自己，同 uid 可收到），失败退回老接口；
- 已知代价：进程被系统杀掉后点击通知无反应（广播不会拉起进程）；输入法常驻，
  下次启动注入时重新注册。动态注册失败时自动退回 `LuaActivity` 兜底（会闪一下，但可用）。
- **进程复活自动恢复**：进程被杀时系统会把 ongoing 通知一起收走。现在主题
  `main.lua` 里挂了 `onStartInput` 钩子 → `dofile rime/scripts/dsh_boot.lua`
  → 把 Kit 拉起来（`todoNotice.sync()` 重新挂通知、MQTT 重连），用户弹一次键盘就恢复。
  钩子幂等：Kit 已存在、或 `sharedData` 里有同 stamp 的 Boot 时直接复用，不会多开连接。
- 钩子由工具页的「自启动」开关自动管理（`ThemeHook`：写/删主题 `main.lua.dsh-bak` 旁边
  带备份），换主题后在工具页重新勾一下即可，不用手改文件。

### 18.4 工具页开关

| 开关 | 对应 action | 说明 |
| --- | --- | --- |
| 常驻通知 | `todo.notice on/off` | 创建/取消 ongoing 通知；权限被关时 toast 提示。开关勾选状态取 `TodoNotice.isActive()`（偏好开着 **且** 通知此刻真在通知栏），开不起来会回滚勾选 |
| 输入法启动时自动拉起 | `theme.hook on/off` | 给**当前主题**的 `main.lua` 写/删 `onStartInput` 钩子（标记块 `dsh-kit auto-boot begin/end`）；状态只看主题文件里有没有标记块，换主题后以新主题为准 |
| 启用待办面板 | `todo.enable` / `todo.disable` | 总开关；关掉后候选栏/通知入口被拒 |
| 悬浮窗权限（行） | — | 未授予时点击跳系统设置 `ACTION_MANAGE_OVERLAY_PERMISSION` |
| 复制候选栏配置 | — | 把 `preset_keys` 片段送到剪贴板，**不改主题** |
| 重载配置（按钮） | — | 重新读 `dsh.d/config.json`，换配置对象并自动重连；改服务器地址/账号后不用强停输入法 |

### 18.5 候选栏按钮

不改主题：用户在主题 `main.lua` 的 `preset_keys` 里加

```
DshTodo = { label = "待办", command = "dsh_todo.lua" },
```

再把 `"DshTodo"` 加进 `toolbar.keys`。主题升级不受影响；不想加就不加。

### 18.6 状态与日志

- `kit.call("todo.status")` 返回 JSON：`{enabled, overlay, canDraw, notice, autoStart, provider}`；
- 日志 tag：`todo/overlay`、`todo/notice`、`todo/add`、`todo`、`theme/hook`，都进 `dsh.log` 与 `kit-*.log`。

### 18.7 构建与部署

```
tools/build.sh                       # 出 out/dsh-kit.dex
cp out/dsh-kit.dex /sdcard/Documents/rime/scripts/dsh-kit.dex
cp src/lua/dsh.lua /sdcard/Documents/rime/scripts/dsh.lua
cp src/lua/dsh_boot.lua /sdcard/Documents/rime/scripts/dsh_boot.lua
cp src/lua/dsh_todo.lua /sdcard/Documents/rime/scripts/dsh_todo.lua
# 升级 dex 后强制停止输入法一次（旧 Boot 会留在 sharedData）
```

自动启动钩子**不用手改**：装好 dex/Lua 后打开工具页，勾上「输入法启动时自动拉起」，
`ThemeHook` 会把下面这个标记块追加到当前主题 `main.lua` 末尾（再勾一次取消就删掉）：

```lua
-- dsh-kit auto-boot begin
function onStartInput()
    if dshkit ~= nil then return end
    pcall(dofile, "/sdcard/Documents/rime/scripts/dsh_boot.lua")
end
-- dsh-kit auto-boot end
```

注意 `dsh_boot.lua` 里的路径与 stamp 缓存要和 `dsh.lua` / 工具页保持一致；
主题脚本里没有 `service` 时会静默跳过（只记一行日志）。给别人用时，只要 dex、
`dsh.lua`、`dsh_boot.lua` 都拷到位，再在工具页勾一下自启动就行。

### 18.8 验收

- [ ] 工具页两个开关状态正确，切换后杀进程重开仍保持
- [ ] 常驻通知开关与通知栏真实状态一致：关掉开关通知立即消失，打开后通知回来
- [ ] 强停输入法后弹一次键盘：常驻通知自动恢复、MQTT 只有一条连接（不重复订阅）
- [ ] 工具页勾上/取消「自启动」后，当前主题 main.lua 里出现/消失 auto-boot 标记块，`luac -p` 通过
- [ ] 悬浮窗权限未授予时，工具页点权限行能跳到系统设置
- [ ] 候选栏「待办」能唤出/收起悬浮窗（不经过 Activity）
- [ ] 点常驻通知能唤出/收起悬浮窗
- [ ] 面板添加任务后 App 内立即可见；勾选后 App 内状态变化
- [ ] App 未安装时面板显示「未安装待办 App」而不是崩
- [ ] 拖动面板后重开位置不变

## 十九、Windows 客户端实现（2026-11）

> 代码在 `windows/src-tauri/src/dsh/`，纯逻辑在 `protocol.rs`，HTTP 在 `client.rs`，
> 后台循环/MQTT/剪贴板分别在 `worker.rs` / `mqtt.rs` / `clipboard.rs`。

### 19.1 设备与票据

- 登录成功后后台循环调用 `POST /v1/dsh/devices/register`（`platform="windows"`，`name` 取 `COMPUTERNAME`）；
  同账户复用 `meta.dsh_device` 里的 `device_id`，跨账户或 `404/409` 时重新生成。
- `ticket` **只存内存**，每 8 分钟续期；`pull` / `ack` / `clip` 全部用
  `X-Dsh-Device-Id` + `X-Dsh-Ticket`，不占用同步循环的 access token 刷新。
- MQTT 连接参数直接取注册返回的 `mqtt` 字段；`tls=true` 暂不支持，降级为 HTTP 轮询。

### 19.2 收消息

- 顺序固定为 **应用 → ack → 推进游标**；`since` 存 `meta.dsh_cursor`，ack 失败不推进。
- `dsh_seen(msg_id, seen_at)` 防重复：ack 失败重拉时不会重复弹通知/重复写剪贴板；保留 7 天。
- `kind=clip`：解析字符串或 `{"text","fp"}` 两种 payload，写入系统剪贴板；剪贴板开关关闭时只 ack 不应用。
- `kind!=clip`：`payload.type="reminder"` 按 `task_id + remind_at` 与本地 `task_local.last_fired_at` 去重；
  免打扰期间写入 `reminder_deferred`（复用本地 DND 汇总），普通通知在 DND 期间直接丢弃。
- 提醒/通知展示成功后才写 `last_fired_at` / `dsh_seen`；失败留待下一轮重试。

### 19.3 剪贴板上行

- 仅 `settings.clip_enabled` + 已登录 + 票据有效时，1 秒轮询 `read_text`；开启瞬间只记录基线，不上传旧内容。
- 与上次相同、空文本、UTF-8 >32KiB 都跳过；收到远端内容写入剪贴板后记录到 `runtime.clip_last_applied`，
  轮询看到同一文本只更新水位，不再回传（防回流）。
- 上行失败不重试（`401/403` 触发重新注册）；`429`/网络错误只记日志。

### 19.4 Windows Toast

- 未打包应用必须注册 AUMID：启动时写
  `HKCU\Software\Classes\AppUserModelId\com.todo.windows` 的 `DisplayName` / `IconUri`。
- 直接调用 `tauri-winrt-notification`（不用 `tauri-plugin-notification`，后者在后台线程里吞掉错误）；
  自定义 AUMID 失败自动回落 `Toast::POWERSHELL_APP_ID`。
- 等级映射：0–2 静音，3–5 默认声音，6–7 长时显示；点击通知恢复主窗口并 emit `open-task`。

### 19.5 设置与验证

- 设置新增 `pushEnabled` / `clipEnabled`（剪贴板默认关闭）；「推送与剪贴板」分区显示设备 ID、
  实时通道、最近拉取/剪贴板时间，并提供立即拉取、重连、发送当前剪贴板、发送测试通知、打开日志目录。
- 自动化：`cargo test --lib --no-default-features`（协议/调度单测）、
  `npm run verify:dsh`（起临时 uvicorn + `tests/dsh_e2e.rs` 验证注册/push/pull/ack/clip）。
- MQTT 实时链路仍需手工验证（本机登录 + 手机输入法插件或第二台设备）。

## 二十、Android App 通道委托（设计稿）

当前 Android App **尚未接入 dsh**（无 `/v1/dsh/*`、无 MQTT），提醒仍是纯本地 AlarmManager；
输入法 dsh-kit 收到服务端提醒时会自己弹通知，因此两者会双弹。

目标设计与契约见 [`android-ime-dsh-channel.md`](./android-ime-dsh-channel.md)：

- 输入法通道可用时，App 依赖它的 nudge，**自己 pull/ack 并管理通知/提醒游标**；
- 输入法通道不可用时，App 自建 Paho MQTT / 回退轮询；
- App 是单一提醒展示者，输入法只 ack 不弹；App 不可用时输入法兜底；
- **插件不保存账号密码**：App 通过 `dsh_authorize` 代为注册 `android-ime` 设备并下发短票据；
- **剪贴板逻辑全部留在插件**：App 后台权限无法持续监听剪贴板；插件未运行时剪贴板同步不可用；
- App → 插件新增设置变更广播（带 `channel_token`），供输入法兜底时读取 DND/提前量；
- 去重键统一为 `(workspace_id, task_id, remind_at_ms)`，消息级用 `msg_id`。
## 二十一、网络与凭证自愈（2026-11 修订）

### 21.1 MQTT 双栈

`todo.ieew.cc` 同时有 A/AAAA 记录。只连一种地址会踩两种坑：只连 IPv6 时服务端
没监听 IPv6 → `ECONNREFUSED`（Paho 报 `code=32103`、message 为空）；只连 IPv4 时
IPv6-only 客户端连不上。现在的约定：

- **服务端**：`TODO_SERVER_DSH_MQTT_BIND` 默认 `[::]`；由于 Windows/macOS 的 `[::]`
  通常是 v6-only，端口固定时会额外绑 `0.0.0.0:<port>`（`ipv4` listener），保证局域网
  IPv4 设备也能连。没有 IPv6 栈时启动失败自动降级到 `0.0.0.0` 并记 warning。裸 IPv6 自动补方括号。
- **插件**：`DualStackNetworkModule` 替换 Paho 的 TCP network module，按 IPv6 优先、
  逐地址尝试（每个最多 3 秒），任一可用即用；全部失败抛最后一个异常。
- **App**：`DshMqtt.connect` 先做 TCP 探活（1.5 秒），把可达地址写字面量进 MQTT URI
  （IPv6 带方括号），避免 Paho 再次解析出不可用地址。

### 21.2 凭证失效与撤销终态

插件续期（`POST /v1/dsh/devices/refresh`）的三种失败必须分开处理，混在一起会让撤销失效：

**网络错误（无状态码 / `ConnectException` / `UnknownHost`）—— 什么也没证明。**
请求根本没送到服务端，本地凭证必须原样保留，`lastError` 继续描述网络问题，
按退避重连即可。

v0.3.33 之前这里是个坑：只要续期没成功、又没能从 App 拿到新凭证，就无条件改成
「设备凭证已失效，请在待办 App 中重新授权输入法通道」。而 App 往往因为包可见性
也连不上（见 §17.1.1）——用户被指去一个根本走不通的入口，越修越懵。
诊断文本还因为匹配不到网络关键字，一路落到 `default`，显示成「正在连接…」，
于是「明明有数据、却一直说在连接」的现象就出现了。

现在的判定：只有 `refreshWithCredential()` 真的收到 `401` / `invalid_credential`
（它会调 `clearCredential()`），`hasCredential()` 变 false 之后才算凭证失效。
`diagnose()` 也补了 `ConnectException` 一类关键字，未识别的错误直接显示原文。

**401 `invalid_credential` —— 可自愈。** 凭证轮换后旧值失效，属于正常竞态：

1. 插件清本地凭证，并通过 provider `dsh_credential_update` 回写**空凭证**；
2. App 的 `updateImeCredential("")` 删除 `dsh_ime_credential` / `_exp` 映射；
3. 插件下一次 `dsh_authorize` 时 App 发现无凭证，用自身 Bearer 重新签发。

**409 `device_revoked` —— 终态，禁止再加自愈。** 用户在 App 里撤销后，服务端对这台设备的
注册、签发、续期一律 `409`，重试只会变成每 60 秒打一次服务端：

1. 清本地凭证**与 `device_id`**，停连接、停一切定时任务（退避重连不再排队）；
2. 进入 `revoked` 终态，`status()` 返回 `{"state":"revoked","revoked":true}`；
3. 面板显示「已在 App 中撤销推送权限」，并给出「重新授权」入口；
4. 退出终态只有两条路：用户在面板点「重新授权」，或输入法重启后 `start()` 主动问一次
   `dsh_authorize` —— App 重新启用后那里才有新凭证。

MQTT 侧会先于 HTTP 感知到吊销（broker 的 revoked 集合直接拒绝连接，Paho 报
`Not authorized` / `code=5`）。这条错误本身不带 409，插件在**节流 30 秒**的前提下主动调一次
`refresh` 求证：确实是撤销就进终态，是别的网络问题就照常退避重连。

#### 插件不得持有比设备凭证更大的凭证

设备凭证可以被撤销，账号级凭证不能 —— 所以插件只走设备凭证一条路（破坏性变更）：

| 旧行为 | 现在 |
| --- | --- |
| `prefs.json` 明文存 `refresh`（账号级 refresh_token） | 不再落盘；升级后首次启动清除旧值，`saveTokens()` 只写 access |
| `config.json` 明文存 `username`/`password`，`autoLogin()` 自动登录 | 废弃。读到就警告一次「已废弃且是明文保存，请删除，改用 App 授权」；`ensureToken()` 不再主动登录 |

否则偷到 `refresh_token` 或密码的人可以换 access、自己注册新设备、直接拉全量数据，
撤销那台 `dsh-ime-*` 毫无意义。

#### 撤销的范围

推送与剪贴板共用同一张设备凭证，**撤销是整体的**：通知推送和剪贴板同步一起停，
没有「只停推送保留剪贴板」的粒度。App 的确认框必须写明这一点。

### 21.3 版本协商与启动自检（§3.0.1）

插件是用户自己装到 `/sdcard/Documents/rime/` 的，App 升级和插件升级互不同步，
所以两边版本一定会漂移。**不做版本绑定，做版本协商**：

| 谁 | 上报什么 | 何时 |
| --- | --- | --- |
| 插件 | `dsh_status` 里带 `version`（dex 版本，如 `0.3.22`）与 `protocol`（整数协议版本） | 每次连接状态变化 |
| App | 把它写进 `dsh_ime_status`，界面上按协议号比对 | 收到即存，进程重启后从 meta 恢复 |

比对规则（`DshProtocol.VERSION` 是 App 侧期望值，当前 `1`）：

| 情况 | 处理 | 界面 |
| --- | --- | --- |
| `protocol == VERSION` | 正常 | 无提示 |
| `protocol < VERSION`（含老插件根本没上报，读成 0） | **降级使用**：只走协议子集，不调新方法 | 「输入法插件版本过旧（vX）」+ 更新 dex 的路径 |
| `protocol > VERSION` | **忽略不认识的能力**，不报错 | 「App 版本过旧」 |

关键在于「偏旧也照常工作」：通知、剪贴板这些核心能力不依赖协议版本，
新能力只是新字段。**协议只增不改**是硬约定——比任何版本号都可靠，
所以版本号只用来提示，不用来拒绝服务。

#### 启动时先查 App 装没装

插件拿凭证要靠 App 的 provider。App 没装（或用户刷机后还没装）时，`Session.start()`
会一直按退避重试授权，表现是「日志里每 60 秒一条失败、电池在掉、面板不解释原因」。

所以 `Kit` 构造时查一次 `com.todo.android`：

- 装了 → 正常启动（`session.start()`、剪贴板、网络监听、通知跟随）；
- 没装 → **停在未授权**，不建连接、不排定时任务，`boot` 日志写一行
  「未检测到待办 App（com.todo.android）：停在未授权状态，不建连接」。

只查包管理器，不扫描文件系统——App 不申请存储权限，插件也不该反过来窥探目录。


## 二十二、通道判活与互斥（§6.7）

### 22.1 为什么不能看「是不是默认输入法」

`sTrimeDefaultIme()` 只能回答「用户把谁设成默认输入法」，不能回答「插件此刻活着」。
插件 dex 加载失败、用户关掉 dsh-kit 通道开关、插件崩溃后没被重启，这三种情况下
默认输入法仍然是 trime，App 就会一直等一个不存在的通道——**两条通道同时沉默，
界面上还显示一切正常**。这是整套设计里唯一会让用户「什么都没收到也不知道为什么」的状态。

### 22.2 App 主动 ping（不是插件心跳）

方向反过来：App 去问插件。

```
App                                  插件（trime 进程）
 │ sendOrderedBroadcast(com.dshkit.CMD, op=ping, setPackage=com.nirenr.trime)
 │ resultReceiver, 超时 800ms          │ cmdReceiver.onReceive
 │                                     │ 校验发送方 uid ∈ com.todo.android
 │                                     │ session.status() → setResult(200, {"json": …})
 │◄────────────────────────────────────┘
 │ 800ms 内 200 且 connected=true → 主通道可用
 │ 超时 / 没有接收方 / connected=false → App 接管
```

为什么不做插件心跳：插件上报要调 App 的 ContentProvider，而 provider 调用会把
没运行的 App 进程**拉起来**。主通道正常工作时反而每 60 秒唤醒一次 App，与省资源冲突；
而且心跳是「自己说自己活着」，进程卡死或半连接时照样为真。反方向则零常驻开销：
没有 ping 就没有任何动作，插件死了就没人应答——这正是需要的信息。

### 22.3 双向限定

| 侧 | 做法 | 防的是 |
| --- | --- | --- |
| App | `intent.setPackage("com.nirenr.trime")` | 广播被别人收到；Android 8+ 隐式广播限制 |
| 插件 | `onReceive` 里校验发送方 uid，`getPackagesForUid(uid)` 必须是 `com.todo.android` | 任何本机 App 发 `dsh.reconnect` / `clip.set` 操纵插件（P10） |

插件 receiver 注册的是 `RECEIVER_EXPORTED`：不导出的话 App 的广播根本进不来，
安全由 uid 校验承担。取 uid 用反射兜底（`getSentFromUid` 是 API 34 才公开的），
拿不到就按旧行为放行——宁可临时宽松，也不让判活整个失效。

### 22.4 互斥策略：宁可短暂双连

| 情况 | 行为 |
| --- | --- |
| ping 成功且 `connected=true` | App 断开自己的 MQTT，只留 60s 兜底 pull |
| ping 超时 / `connected=false` | **立即**建立自己的连接并把形态切到「降级通道」，不等下一轮轮询 |
| App 已连、之后 ping 又成功 | 连续 **3 次**成功才断开自己的连接 |

最后一条是刻意的：让切换瞬间完成是不可能的（ping 本身有 800ms 窗口），
追求「任何时刻恰好一条连接」必然出现空档。允许几百毫秒双连的代价是两倍流量，
双份投递由 `msg_id` 幂等 + `dsh_claim` 去重兜住（§8.1）。

ping 时机：通道 boot、网络恢复、用户点开设置页、以及主通道「看起来在线」时每 15 分钟一次。

### 22.5 界面三态

「通道形态」一行直接说明当前是谁在工作：

| 显示 | 含义 |
| --- | --- |
| 主通道（输入法插件）· 实时 nudge | ping 通且插件已连 MQTT |
| 主通道（输入法插件）· 当前未连接 | ping 通但插件没连上服务端 |
| 降级通道（App 自建 MQTT）· 插件无应答 | 插件不该答（没装/没启动）或答「没连」 |
| 降级通道（App 自建 MQTT）· 当前未连接 | App 接管了但自己也没连上 |
| **两条通道都不通**（红色） | 上面最后一种，且通道是开着的——必须显式说出来 |

静默失败是这套设计最想避免的状态，所以「两条都不通」不做成灰色小字，而是红色整行。

## 二十三、降级通道的本地投递（§6.1–6.3）

### 23.1 为什么加一张表

改动前 App 侧的顺序是「pull → 丢进 `SharedFlow(128)` → ack → 推进游标」。
中间那步是内存缓冲：`extraBufferCapacity=128`、无 replay，满了 `tryEmit` 返回 false
且**没有任何补偿**。于是「已 ack 但没展示」在结构上是可能的——进程被杀、缓冲区溢出，
消息都回不来了。

`dsh_inbox`（Room v3）把这段变成：

```
pull 一页 ──► insertIgnore(整页, 一个事务) ──► ack ──► 推进游标
                     │
                     └─► 通知展示器「有新消息」，展示器从表里读未展示的
```

顺序不可交换：**落库失败就整页不 ack**。服务端会重投，`insertIgnore` 让重投天然幂等。
`_messages` 这个流因此降级成「提示」——它丢了也不影响正确性，展示的真相在表里。

### 23.2 表与状态

```sql
CREATE TABLE dsh_inbox (
  msg_id TEXT PRIMARY KEY, seq INTEGER, kind TEXT, payload TEXT,
  received_at INTEGER, displayed_at INTEGER, display_result TEXT,
  attempts INTEGER, expires_at INTEGER
)
```

| 列 | 含义 |
| --- | --- |
| `displayed_at` | null = 还没展示过；展示成功后写时间戳 |
| `display_result` | `shown` / `skipped` / `failed` |
| `attempts` | 展示尝试次数（失败不写 `displayed_at`，下次启动重试） |
| `expires_at` | 服务端给的过期时刻；没给就按收到时间 + 24h |

### 23.3 展示器（`DshReminderBridge`）

三个入口都会触发一次 `flushPending()`，保证「进程被谁拉起来都能补上」：

1. `KeepAliveService.onStartCommand`（降级通道的主入口，前台服务）
2. `AppViewModel.bootstrap()`（用户打开 App）
3. `dsh.messages` 的新消息提示（在线时即时展示）

展示规则（§6.3 统一通知）：

| 消息 | 行为 |
| --- | --- |
| `kind=notify` 且 `payload.type=reminder` | 认领 `dsh_claim`（`workspace\|task\|remind_at`）→ `notifier.notifyReminder` → 回写 `task_local.lastFiredAt/firedSource=server` |
| `kind=notify` 其它 | **通用通知**：`title`/`body`/`url` 直接弹，不认领（没有任务语义） |
| `kind` 不认识 | `display_result=skipped`，仍然标为已处理（否则它会永远堵在表里） |

通用通知是 A5 的修复点：这类消息以前到了 App 只进内存流、没人展示，
表现是「服务端说推送成功、用户永远看不到」。

### 23.4 补显窗口

`flushPending()` 只展示「收到不超过 10 分钟」的记录。更早的直接写
`display_result=skipped`——进程死了一晚上，早上开机不该弹二十条昨天的通知。
这条也保证 `attempts` 不会无限增长。

### 23.5 注意：Room v2 → v3 不可回退

迁移 `MIGRATION_2_3` 只建表，没有删改任何既有列。但**装回 v2 的旧 APK 会因为
数据库版本号不匹配直接崩**（Room 不会自动降级）。回退需要清数据或重装。

验收（JVM，Robolectric）：`DshInboxTest` 3 项——
重复 `msgId` 落库只留一行；已展示/已过期的记录不再返回；展示失败不写 `displayed_at` 可重放。

## 二十四、自适应轮询（§6.4 / §7.2）

### 24.1 为什么固定 60s 是错的

固定间隔在两种场景下各错一半：主通道正常时，它只是每 60 秒白烧一次请求与一次唤醒；
插件挂了或刚接管时，它又太慢——欠下的消息要等满一分钟才开始补。
真正需要区分的是「现在有没有信号源」。

App 侧节奏（`DshPollPolicy`）：

| 状态 | 间隔 | 醒来后 |
| --- | --- | --- |
| 在线 且 5 分钟内收到过 nudge | 5 分钟 | **不请求**，只把计时器往后推 |
| 在线 但 5 分钟没信号 | 15 分钟 | 拉一次（防 QoS0 丢 nudge） |
| 离线，进程刚起的前 15 分钟 | 2 分钟 | 拉一次（补投） |
| 离线，之后 | 15 分钟 | 拉一次 |

插件侧同理：兜底 tick 仍是 30 秒（只是判断，不发请求），真正 pull 的间隔是
「在线 15 分钟 / 面板可见 30 秒 / 离线 5 分钟 / 面板可见且离线 60 秒」。

**离线也轮询**（2026-12 修正）。早先写的是「离线不轮询，`onOnline` 会立刻补一次」——
这个前提只在「MQTT 断了就代表网络断了」时成立。实际上两者是分开的：broker 的 1883
被挡、Broker 拒绝连接、服务端没开 MQTT，都不影响 HTTP 的 8001。真实的故障长这样：

```
启动 → pull 成功（拿到业务数据）
     → MQTT 连不上，online 一直是 false
     → safetyTick 里 `!online` 直接 return
     → 数据永久停在最后一次 pull
     → 面板顶部还挂着「正在连接…」
```

用户看到的就是「明明有数据，却一直说在连接」。所以现在：

- 离线时按 5 分钟兜底拉取（可见时 60 秒），真断网时也就 5 分钟空转一次，可接受；
- 状态机多一档 `pull_only`：MQTT 没连、但 `lastPullAt` 落在 10 分钟内 → 报
  「推送未连：数据靠拉取更新」，`state` 输出 `degraded`，面板用中性色而不是红色；
- 超过 10 分钟没拉成功，才退回真正的网络类错误文案。

### 24.2 预算核算（§10 要求 App 空闲 24h HTTP ≤300）

| 情形 | 24h 请求数 |
| --- | --- |
| 稳定在线、无 nudge | 96 次 |
| 一直离线（启动补投 + 长间隔） | 102 次 |
| 有持续 nudge | 更少（信号期内不轮询） |

都远低于预算。这四个数字有单测守着（`DshPollPolicyTest`）——节奏错了不会崩，
只会悄悄耗电，是最难在真机上发现的一类问题。

### 24.3 顺带修掉的写放大（A4）

`pullUntilIdle` 以前每轮结束都写 `CURSOR` 和 `LAST_PULL_AT` 两条 meta，
**即使这轮什么都没拉到**。轮询变频繁后这就是 2 次写/轮的纯浪费。

现在：

- `CURSOR` 只在真正有消息推进时写；
- `LAST_PULL_AT` 内存态为主，每 5 分钟最多落一次盘。

两者都只是「下次启动少走一点路」的优化，丢了不影响正确性——真正的事实源是服务端的 `seq`。

### 24.4 错误分层：传输层失败不能算成业务拒绝（2026-12 补充）

`SyncEngine` 拿到 `ApiFailure` 后必须分三档，混档会直接把用户数据判死：

| 档位 | 典型 code | 处理 |
| --- | --- | --- |
| 传输层 | `network_error`、`decode_error`、`request_timeout`(408)、5xx | `Stop` + `OFFLINE`/`RETRYING`，**不动 op** |
| 鉴权层 | `unauthorized`、`invalid_refresh_token` | 先 refresh，只有服务端明确失效才 `AUTH_REQUIRED` |
| 业务层 | 400 / 403 / 413 / 字段校验 | `markRejectedAll` + 提示用户 |

曾经有两处混了档：

1. **`decode_error` 标的是 `retryable = false`**，于是掉进最后的 `else` 被
   `markRejectedAll`。它最常见的来源是网络中间层——WiFi 认证门户、运营商劫持、
   CDN 错误页，都是 200 + 一段 HTML。用户的修改会被永久标成「未被接受」，
   网络恢复也不会重推（`markRejected` 是不再重试的）。现在它是可重试的，
   并且**不判 `OFFLINE`**：网络明明是通的，判离线会把人引去找网络设置。
2. **408 没有 fallback code**，落进 `invalid_request`（`retryable = false`），
   同样被当成业务拒绝。现在 `408 → request_timeout`、`retryable = true`。

插件侧一个对应物：`ensureDevice()` 曾把续期失败一律说成「设备凭证已失效」，
而失败原因往往只是 `ConnectException`（见 §21.2）。两边犯的是同一个错——
**把不同层级的故障塞进最坏的那一档**。

## 二十五、日志降噪与自诊断（§7.4 / §7.7）

### 25.1 日志：分级 + 批量 + 上限

- `config.json` 新增 `log_level`（`debug` / `info` / `warn` / `error`，默认 `info`）。
  每条消息的「入站消息 …」降到 `debug`，默认不落盘——它是最容易把日志刷爆的一行。
- `Log` 改为持有一个 `FileWriter` 直到换天或轮转（以前每行 open/close 一次，
  高频时 IO 次数是行数的两倍）；非错误日志攒 **200ms** 刷一次，错误立即刷
  （崩溃现场最重要）。
- 轮转保留当前 + 两份历史（`.log.1` / `.log.2`），单文件 512KB，总上限 **1.5MB**。
  写满后旧文件依次改名，最旧的删掉。

有单测守着：debug 默认不落盘、开了才写、错误立即生效、轮转后文件数 2–3、总量不超上限。

### 25.2 自诊断：说清「为什么不可靠」

「未连接」三个字什么也说明不了——用户不知道该去 App 授权、还是该检查网络。所以状态里带一个原因码：

| `reason` | 面板文案 | 用户该做什么 |
| --- | --- | --- |
| `ok` | 主通道正常（插件） | 无 |
| `auth_failed` | 未授权：打开待办 App 开启输入法通道 | 去 App 授权 |
| `credential_expired` | 凭证过期：打开待办 App 重新授权 | 去 App 授权 |
| `revoked` | 已撤销：打开待办 App 重新授权 | 去 App 重新启用 |
| `broker_refused` | 服务端拒绝了连接：检查地址与端口 | 检查配置 |
| `network_unreachable` | 网络不可达：检查手机网络 | 检查网络 |
| `connecting` / `stopped` | 正在连接… / 已停止 | 等 / 检查开关 |

这行固定显示在面板顶部，红色表示不可用、灰色表示正常。

### 25.3 状态日志节流

重连时 `online` 会反复翻转，如果每次 `fireStatus()` 都写一行，日志里就只剩噪声。规则是：

- 结论（`reason|online|revoked`）**变化**时写一行「通道状态变化 → …」；
- 没变化时 **5 分钟最多一行**摘要。

这样正常时日志几乎只有心跳，出问题时第一行就能看到从「ok」变成了什么。

### 时延显示（§8.2）

客户端 pull 到一批消息时，取 `max(now - created_at)` 记为「最近一条端到端时延」，
显示在设置页「连接状态」行（`已连接 · 游标 5 · 时延 197ms`）。

取这一批里**最慢**的一条而不是平均：平均值会把长尾抹平，而用户感受到的恰恰是长尾。
服务端的 `deliver_latency_ms` 分位是权威口径，客户端这个数字只用来让人当场看出「推得慢不慢」。

## 二十五点五、判活的三个坑（§6.7 实现记录）

这一节记的是把判活真正跑通时踩到的东西，都表现为「App 一直认为插件不在」，
但三种原因完全不同：

1. **插件 `status()` 里没有 `connected` 字段**。它只有 `state`（`online`/`offline`/`stopped`/`revoked`），
   而 App 的解析器读的是 `optBoolean("connected", false)` —— 永远读到 false。
   于是插件明明在线（`cursor` 在推进、`last_pull_at` 刚刚），App 却永远判定「没连上」，
   永远不切回主通道。修法：插件补 `connected` 字段（协议只增不改），App 同时兼容
   `connected` 缺失时回落到 `state == "online"`（旧插件也能被正确识别）。
2. **连接被拒时 `failStreak` 不递增**。`MqttSecurityException code=5` 在 Paho 的异步回调里发生，
   `attempt()` 的 `catch` 走不到，失败计数恒为 0，`restoreTicket()` 反复复用已被作废的票据，
   卡在「连上→被拒→重连」，「连续失败 3 次强制续期」永不触发。
3. **判活间隔 15 分钟太长**。ping 是本机广播、不出网，但插件被系统杀掉又自己起来很常见；
   15 分钟意味着用户要在降级通道上多等一下刻钟。降到 60 秒；点「重建」时立即探一次。

## 二十六、通用通知的跨端认领（补 §8.1）

§8.1 的认领原本只用在提醒上：提醒有 `workspace|task|remind_at` 三个字段可以当键，
而通用通知没有——所以 `displayGeneric()` 里当时直接写了「不认领，也不会和插件抢同一个东西」。

这句话是错的。**两条通道同时在线**（插件刚连上、App 还没来得及让出，或者反过来）时，
同一条 `kind=notify` 会被两端各自拉走、各自展示，用户看到两条一模一样的通知。
实测复现过。

修法：`msg_id` 本身就是键。

| 侧 | 展示前 | 拿不到结果时 |
| --- | --- | --- |
| 插件 | `dsh_claim_message(msg_id)`，`claimed=false` 就记账不弹 | 照常展示 |
| App | `claimMessage(msgId, "app")`，返回 false 就标 `skipped` | 照常展示 |

键统一成 `msg|<msg_id>`，落在 App 的 `dsh_claim` 表里（提醒用 `workspace|task|remind_at`），
TTL 沿用 7 天。认领仍然只是去重优化：provider 不可用、超时、异常，一律按「我抢到了」处理——
宁可重复一次，也不要两边都不弹（§8.1 的取舍）。

顺带修的另一处：插件连接被 broker 拒绝（`MqttSecurityException code=5`）时，
失败发生在异步回调里，`attempt()` 的 `catch` 走不到，`failStreak` 永远是 0，
于是 `restoreTicket()` 每次都拿回那张已经被服务端作废的票据，**死在「连上→被拒→重连」的循环里**，
「连续失败 3 次强制完整续期」这条自愈路径永远不触发。现在 `onOffline` 里也计一次失败。
