# 待办清单 · Windows 端 UI 原型

按 `docs/` 设计文档实现的 Windows 端界面原型：Tauri 2 + Svelte 5 + Vite，设计令牌与 `docs/design-tokens.md` 一致。

> 数据层已切换为 **Rust + SQLite `op_log` 投影**：主窗口与所有便利贴窗口都通过 Tauri 命令读取同一份投影，写操作生成 op 并广播 `projection-updated`。首次启动只生成默认工作区、默认清单（今天/工作/生活/学习，即系统级分类标签）与预设附加标签（重要/本周），不写入任何演示任务或协作成员。浏览器预览（`npm run dev`）没有 Tauri 运行时，自动降级为同样的干净内存初始态，仅供视觉与交互验收。

## 启动与首屏

启动链路的目标是**不出现白色或空白窗口**，具体约定：

- **主窗口隐藏创建**：`tauri.conf.json` 里 `"visible": false`；`index.html` 末尾的内联脚本在启动占位进入 DOM 后调用 `plugin:window|show`，`main.ts` 挂载时再显示一次兜底。Rust 侧另起 3 秒兜底线程，前端脚本异常时强制显示，避免窗口永久隐藏。
- **单层启动占位**：`#boot`（Logo + 进度条）一直覆盖到 `bootstrap` 完成、Svelte 挂载之后，再 180ms 淡出；`prefers-reduced-motion` 下直接移除。不再出现「占位 → 骨架 → 内容」多层接力。
- **先取数再渲染**：Tauri 模式 `store.loading` 初值为 `true`，`main.ts` 先 `await store.init()`（上限 3 秒）再 `mount`，不会先渲染一遍种子数据；失败时显示可重试错误。
- **首屏分包**：`StickyMode`、`FloatingSticky`、`CalendarView`、`StatsView`、`GlobalHistory` 按需动态 `import()`，启动 1.2 秒后空闲预取。构建产物 `dist/index.html` 不再预加载浏览器预览专用的便利贴 chunk。
- **主题一致**：`App.svelte` 把 `settings.theme` 写入 `localStorage['todo.theme']`，仅供 `index.html` 首帧占位选色（纯 UI 偏好缓存，业务数据仍只存 Rust 投影）；`main.ts` 在显示窗口**之前**就把 `body` 置为透明，暗色用户重启不会闪白。
- **窗口边界用描边，不用投影**：所有独立窗口（主窗口、便利贴、浮动便利贴、新建任务）都是 `transparent: true` + `decorations: false` + `shadow: false`，卡片**铺满整个窗口**，边界由卡片自身的 `1px solid var(--color-border)` 表达。不再给窗口留边、也不使用 `box-shadow`（原先为投影预留的 8–12px 透明留边已废弃）。**不要调用 `set_background_color(None)`**：tauri-runtime-wry 2.12 会把它映射成不透明白（`255,255,255,255`），透明处会被涂成白边（曾表现为「主窗口边上多出一圈」）。
- **最大化贴边**：`src/lib/window-frame.svelte.ts` 用 `isMaximized()` + `onResized` 维护最大化状态，根节点据此加 `is-maximized`，CSS 把圆角与描边一并隐去；实测最大化时内容贴满工作区（1920×1080、任务栏上方无缝、四角为直角）。
- **便利贴同样隐藏创建**：`StickyApp` 在投影与上下文就绪后 `show()`，再调用 `hide_main_window` 隐藏主窗口完成换手；Rust 侧 2.5 秒兜底（显示便利贴并隐藏主窗口）。细节见 [`sticky-note-spec.md`](../docs/sticky-note-spec.md) 二。

实测（本机 release，1120×720）：无纯白帧；窗口约 0.8s 出现且首帧即启动占位，约 1.0–1.2s 可交互。剩余耗时主要来自 WebView2 初始化，属于 Tauri 的启动下限。完整规格见 [`windows-frontend-spec.md`](../docs/windows-frontend-spec.md) 六。

## 任务附件（仅 Windows，保存在当前设备）

- **图片**：新建任务或打开任务详情后，可按 `Ctrl+V` 粘贴截图，也可以点「导入图片」多选。单击图片缩略图会立即打开应用内查看器：滚轮以光标为中心缩放、拖拽平移、双击在「适应窗口 / 原始大小」间切换、`Esc` 关闭。图片使用内存中的 Blob URL，点击后无需等待外部程序启动。每个任务最多 8 张、每张最多 10 MB。
- **本地文件**：在资源管理器里选中文件（可多选）并按 `Ctrl+C`，回到任务里按 `Ctrl+V` 或点「粘贴文件」。也可粘贴文件完整路径。附件优先显示系统缩略图，没有缩略图时显示文件图标。单击卡片时，图片与 PDF 用同一个内置查看器打开（PDF 由 pdf.js 逐页渲染，工具栏缩放）；其他类型文件交给 Windows 默认关联程序打开。只记录路径，不复制或上传原文件；文件移动后需要重新添加。不支持网络路径和符号链接/重解析点；快捷方式或可执行文件会交给系统默认程序，请只添加可信文件。
- **右键菜单**：所有附件右键都有「另存为…」，保存对话框的默认文件名保持附件存入待办时的名称（粘贴图片没有扩展名时按图片类型补全）。本地文件附件还提供「用默认程序打开」与「打开文件所在位置」；图片/PDF 路径附件也可直接定位到原文件，方便复制或做其他操作。
- 图片和路径都不随任务同步，也不包含在任务导出中。任务详情中的附件改动即时保存；清除应用的 WebView 数据会丢失附件。
- 实现上，本地图片与 PDF 先由 Rust 校验路径（本地盘、非符号链接、真实扩展名），再加入 Tauri asset 协议白名单供查看器流式读取，避免把大文件塞进 IPC 或写临时文件；图片查看器的前端代码是独立按需组件，PDF 渲染库只在打开 PDF 时动态加载。

Windows 验收：用 `npm run tauri:dev` 启动桌面应用，新建任务并粘贴一张截图、导入一张图片，再从资源管理器复制 PDF、本地图片和压缩包并粘贴到任务。确认后两项是文件路径，不是导入的图片附件。退出并重启应用，在详情中确认缩略图或文件图标仍能显示。单击截图应打开内置查看器，验证滚轮缩放、拖拽、双击、`Esc` 关闭；单击 PDF 应打开内置查看器并显示页面，验证工具栏缩放；单击压缩包应交给默认关联程序打开。右键压缩包应出现菜单，点「打开文件所在位置」应在资源管理器中打开所在文件夹并选中文件；点「另存为…」应弹出保存对话框，且默认文件名是当初添加的压缩包名。移走 PDF 后点击原条目，确认界面提示无法打开，并可点「打开文件所在位置」或另存为其他副本。

## 在 Linux 上生成 Windows 安装包

在仓库根目录运行 `bash windows/build-linux.sh`。脚本直接使用本机 Node.js、npm、Rust（含 `x86_64-pc-windows-msvc` 标准库）、`cargo-xwin`、LLVM 和项目中已安装的 npm 依赖；打包还需要 `makensis`。不使用 Docker，也不自动安装工具或执行 `npm ci`。缺少工具会逐项提示并退出；构建工具仍可能联网获取 SDK 或依赖。

- 默认产出未签名的 Windows x64 NSIS 安装包，位于 `windows/out-win64/`。目标电脑缺少 WebView2 时，安装器需要联网下载。
- 只编译应用、不生成安装器：`bash windows/build-linux.sh --exe-only`。裸 EXE 要求目标电脑已有 WebView2。
- 自定义产物目录：`TODO_WINDOWS_OUTPUT=/path/to/output bash windows/build-linux.sh`。编译使用当前工作区源码（包含尚未提交的修改）。

### 使用已下载的 Docker 镜像构建

运行 `bash windows/build-docker.sh`（可加 `--exe-only`）。脚本只使用 Docker 本地镜像，缺少默认镜像 `todo-windows-cross:bookworm-xwin0.23.1` 时会列出名称并退出。若已取得镜像归档，可自行运行 `docker load -i <镜像归档>`；若已有其他兼容的 `linux/amd64` 工具链镜像，可设置 `TODO_WINDOWS_DOCKER_IMAGE` 指定它。

要由脚本先构建工具链镜像，再构建客户端，请显式传入 `--build-image`：

```bash
bash windows/build-docker.sh --build-image
bash windows/build-docker.sh --build-image --exe-only
```

Rust 和 Node 基础镜像默认分别为 `rust:1-bookworm` 和 `node:24-bookworm`。工具链固定使用 `cargo-xwin 0.23.1` 和 NSIS 3.13；旧镜像的 cargo-xwin 和 NSIS 版本可能无法读取当前 Windows SDK 或打包模板。如果 Docker Hub 加速站返回 `401 Unauthorized`，可设置 `TODO_WINDOWS_RUST_BASE_IMAGE` 和 `TODO_WINDOWS_NODE_BASE_IMAGE`，分别指向能访问的非 Docker Hub 仓库中的兼容镜像（两者都需要 `linux/amd64`）。仓库需要认证时，请先自行登录该仓库。

`--build-image` 会执行 Docker 构建（可复用构建缓存），可能联网获取基础镜像；不传该参数时不会自动创建或下载镜像。两种模式启动容器时都禁止拉取镜像，但容器内的 npm、Cargo 和 cargo-xwin 仍可能联网获取项目依赖或 Windows SDK。产物目录与本机构建脚本相同。

## 快速查看

### 方式一：浏览器预览（最快）

```bat
cd windows
npm install
npm run dev
```

打开 <http://127.0.0.1:1420>。或直接双击 [`start-preview.bat`](start-preview.bat)。

### 方式二：原生 Windows 窗口

```bat
cd windows
npm install
npm run tauri dev
```

或双击 [`start-desktop.bat`](start-desktop.bat)。需要 Node.js、Rust 与 MinGW/MSVC 链接器；脚本会自动寻找 WinLibs。

已构建的 release 桌面版可直接运行 [`desktop/TodoWindows.exe`](desktop/TodoWindows.exe)（同目录需保留 `WebView2Loader.dll`），或双击 [`run-built.bat`](run-built.bat)。

> 说明：当前机器上 WebView2 的初始逻辑视口为 800×600，原生窗口的三栏布局在该视口下仍可用；若要看设计稿 1120×720 的完整比例，请使用浏览器预览（同一套前端）。

## 数据位置

原生版默认把数据放在**软件同目录下的 `data` 文件夹**：

```text
<软件目录>\data\todo.sqlite3        # 主库（WAL 模式）
<软件目录>\data\todo.sqlite3-wal    # WAL 提交日志
<软件目录>\data\todo.sqlite3-shm    # WAL 共享内存索引
<软件目录>\data\logs\todo-windows-YYYY-MM-DD.log  # 运行日志（提醒/推送/剪贴板，不含剪贴板原文）
```

- 可用环境变量 `TODO_DATA_DIR` 覆盖数据目录；[`start-desktop.bat`](start-desktop.bat) 会把它设为 `windows\data`，方便开发时查看与备份。
- 直接执行 `npm run tauri dev` 时，「软件目录」是可执行文件所在目录，通常是 `src-tauri\target\debug`，或 `CARGO_TARGET_DIR` 指向的目录；启动时控制台会打印实际数据目录。
- 若软件目录不可写（例如安装在 `Program Files`），启动时会自动回退到系统应用数据目录 `%APPDATA%\com.todo.windows`，避免无法启动。
- 首次切换到新路径时，如果 `data` 里还没有数据库，会把旧版本 `%APPDATA%\com.todo.windows` 下的 `todo.sqlite3`（含 `-wal` / `-shm`）复制过来；已有数据不会被覆盖。
- 备份或迁移时，关闭应用后整体拷贝 `data` 文件夹即可。

## 托盘与提醒

- 关闭主窗口默认隐藏到托盘（设置 → 提醒 → 关闭到托盘）；托盘左键恢复主窗口，右键菜单可显示主窗口 / 打开便利贴 / 立即同步 / 退出。
- 提醒调度依赖进程常驻；完全退出后不会触发。需要开机即生效请在设置中开启「开机自启」。
- 新建任务面板的「提醒」与「开始 / 截止」用同一个月历式时间选择器（含农历），与「截止」并排；时间框右侧内嵌启用复选框（在日历图标左边）。点时间框打开的是居中的时间选择弹窗（带遮罩，点遮罩或 Esc 关闭），窗口偏矮时自动压缩月历行高、保证「确定 / 取消」可见。默认不勾选（不写 `remind_at`，时间框显示「不提醒」）；勾选后默认取任务开始时间，改开始时间时未手动改过的提醒会跟随平移，手动改过不再跟随；取消勾选即清空。
- 详情抽屉的「提醒」同样是「月历选择器 + 内嵌复选框」的结构（紧凑尺寸）；保存时与其它字段一起 diff，仅写有变化的 `remind_at`。
- 提前提醒取「提醒时间 − 提前量」，每条 `remind_at` 只触发一次；修改提醒时间会重置触发记录。
- 免打扰时段支持跨天；期间提醒不丢弃，延后到时段结束合并补弹一次。
- 稍后提醒：右键任务 → 稍后提醒 10 分钟 / 1 小时（仅对已设置提醒的任务显示）。
- 本地态存于 `data/todo.sqlite3` 的 `task_local` / `reminder_deferred` 表，不进 `op_log`、不同步。
- **提醒扫描全部工作区**（不只当前工作区）；通知展示成功后才写 `last_fired_at`，失败会在下一轮重试。
- **Windows Toast 必须注册 AUMID**：启动时写 `HKCU\Software\Classes\AppUserModelId\com.todo.windows`；失败自动回落 PowerShell AUMID。点击通知会恢复主窗口并定位到任务（进程退出后也能通过 `todo-ieew://` 协议唤起）。
- 排查用日志在 `data/logs/`，设置页「推送与剪贴板 → 打开日志目录」可直接打开。

## 推送与剪贴板（dsh 通道）

复用服务端 `/v1/dsh/*`：登录后自动注册本机设备，MQTT 只推一个极小 nudge，权威消息走 HTTP `pull` 再 `ack`。

- **服务端通知**：支持 `kind=notify` 与任务提醒（`payload.type=reminder`）。提醒与本地 30 秒调度按 `task_id + remind_at` 去重；免打扰期间压入 `reminder_deferred`，结束后合并补弹。
- **剪贴板同步**：自动双向、静默，默认**关闭**；只同步纯文本、上限 32KiB，内容会以明文经服务端转发（服务端默认不落库，只实时转发给其他在线设备）。
- **实时通道**：MQTT 连不上时降级为 30 秒定时 pull；此时通知仍可收到，但默认配置下剪贴板实时接收不可用。
- **设备票据**：仅存内存，约 8 分钟续期一次；剪贴板上行必须用票据，服务端据此排除来源、避免回显。
- 设置项：`pushEnabled`（接收通知/提醒）、`clipEnabled`（剪贴板同步）；另有「立即拉取 / 重连 / 发送当前剪贴板 / 发送测试通知」。

## 预览截图

| 主界面 | 详情抽屉 |
| --- | --- |
| ![主界面](shots/main.png) | ![详情抽屉](shots/detail.png) |

| 主窗口便利贴 | 设置 |
| --- | --- |
| ![便利贴](shots/sticky.png) | ![设置](shots/settings.png) |

更多截图：`shots/calendar.png`、`shots/stats.png`、`shots/global.png`、`shots/dark.png`、`shots/ai.png`、`shots/floating.png`。

## 已实现内容

- **S1 主窗口**：Windows 11 风格自绘标题栏（左侧图标、标题、同步状态；右侧业务按钮与最小化/最大化/关闭，控制按钮贴窗口右边缘，最大化后切换为还原图标）、可拖拽侧栏（150–300px，双击重置）、清单/标签/成员/AI 入口。
- **Rust 数据层**：SQLite `op_log` 只追加；HLC 全序、字段级 LWW、标签与子任务 OR-Set、确定性投影 reducer；写操作同事务写 `op_log` + 推进 `local_hlc` + 广播 `projection-updated`。
- **云端同步**：`src-tauri/src/sync/` 提供注册/登录/刷新/登出、push/pull 后台循环、HLC 校正与指数退避；令牌存 Windows 凭据管理器；设置页「同步与数据」内嵌账户登录，标题栏显示真实同步状态，时钟偏差/权限变更用黄色/红色提示条。首次登录到不同账户会先 `VACUUM INTO` 备份本地库再全量拉取；同账户重复登录保留本地 op。详见 [`../docs/client-sync-integration.md`](../docs/client-sync-integration.md)。
- **提醒与托盘**：`src-tauri/src/reminder/` 每 30 秒重算计划（扫描全部工作区），支持提前 N 分钟、稍后提醒（10 分钟 / 1 小时）、免打扰跨天时段结束后合并补弹、60 分钟补发窗口；Windows 直接调用 WinRT Toast 并注册 AUMID，点击通知可恢复主窗口并定位任务；通知优先用 `activationType="protocol"`（`todo-ieew://open?taskId=…&workspaceId=…`）发送，进程已退出时点击也能由协议唤起应用，单实例插件负责把 argv 转发给主进程；Windows 会把该 URL 规范成 `todo-ieew://open/?…`，解析时两端都容忍；关闭主窗口默认隐藏到托盘，托盘菜单可显示主窗口 / 打开便利贴 / 立即同步 / 退出。
- **推送与剪贴板**：`src-tauri/src/dsh/` 实现设备注册、MQTT nudge、HTTP pull/ack、剪贴板双向同步与 `dsh_seen` 去重；设置页新增「推送与剪贴板」分区（状态、开关、立即拉取/重连/发送剪贴板/测试通知/打开日志）。详见 [`../docs/ime-push-client.md`](../docs/ime-push-client.md)。
- **单实例与开机自启**：第二次启动聚焦已有窗口；设置页可切换开机自启（写注册表 Run 项）。
- **IPC bindings**：命令注册统一由 `lib.rs` 的 `specta_builder()` 声明（55 个命令），`npm run gen:bindings` 生成 [`src/lib/ipc-bindings.generated.ts`](src/lib/ipc-bindings.generated.ts)，`npm run check:bindings` 校验生成结果与 Rust 端一致。时间戳都是 epoch 毫秒（远小于 2^53），所以开启 `dangerously_cast_bigints_to_number()` 让 `i64` 直出 TS `number`。
- **增量投影**：`bootstrap` 与提醒循环按 workspace 缓存 reducer 状态，只应用 `rowid` 水位之后的 op；被拒 op 或换账户时整体失效，`TODO_DISABLE_PROJECTION_CACHE=1` 可回退全量重建。
- **分类 / 标签管理**：任务分类是系统级标签（`kind=category`，由清单派生，任务至少一个、可多选），附加标签是 `kind=tag`。侧栏分「清单」「标签」两组，分组标题 `+` 内联新建，右键菜单重命名/删除/标签侧栏显示；设置页「任务与清单」提供分类与标签的改名、删除、侧栏开关；附加标签编辑处只列出 `kind=tag` 的项，分类只能在此处改名/删除，不能当普通标签编辑。删除清单会把任务迁到 `*-today` 智能清单。
- **多工作区**：侧栏工作区切换 popover，支持切换与新建；`bootstrap` 按 `workspace_id` 读取工作区、成员、清单、标签、任务与历史；`active_workspace_id` 存本地偏好。
- **成员列表**：侧栏与设置页均来自 `membership` 投影，按当前工作区过滤，角色徽章中文化；支持角色变更与移除，已登录时走服务端 REST，未登录保留本地模拟。
- **AI 密钥**：设置页密钥框可编辑、可显示/隐藏、可保存/清除，状态徽章「已配置/未配置」；Windows 落 Credential Manager，明文不写 SQLite / op_log / 日志；API 直连未配置时生成按钮禁用并引导到设置。
- **独立便利贴窗口（S2/S3）**：点击「便利贴」后由 Rust 创建隐藏的 `sticky-main` 独立 `WebviewWindow`，其渲染就绪后显示自身并调用 `hide_main_window` 隐藏主窗口（换手过程不露桌面空白）；浮动便利贴各自独立窗口，最多 5 个；所有窗口从 Rust 投影取数并监听 `projection-updated`。
- **任务**：分组统一按开始时间（已开始 →「今天」，未开始 →「即将到来」，另有「已完成」；截止时间不参与分组）、优先级、截止与提醒、开始时间、分类与标签 chip、子任务进度、AI 徽章、逾期高亮、拖拽排序。侧栏清单区末尾提供「全部」虚拟清单（展示所有未完成任务）。「已完成」按范围保留：今天清单最近 3 个自然日、普通清单与标签最近 7 个自然日、全部清单保留全部历史（默认 5 条，「加载更多已完成」每次追加 7 条）。
- **开始时间**：`startAt` 默认取创建时刻，详情抽屉与快速新建均可修改；开始时间未到的任务不进入「今天」，任务行显示「HH:mm 开始」标记。
- **视图联动**：今天 / 全部 / 普通清单 / 标签会同时作用于任务列表、日历、统计与进度卡；「全部」是前端虚拟清单，不写入 `lists` 或 `op_log`。规则详见 `../docs/task-time-and-scope-model.md`。
- **日历与统计增强**：日历支持周 / 月切换与拖拽改期（只写截止时间，保留原 HH:mm，无值 09:00，不联动提醒）；统计支持本周 / 本月 / 近 30 天 / 全部。
- **详情抽屉**：320px 固定宽、详情/历史 Tab、字段编辑、分类与标签增删、子任务增删勾选、备注、删除确认、保存生成历史 op。
- **历史时间线**：人工/AI/系统节点样式、全部/仅 AI/仅我筛选、diff、op_id/model/source、撤销生成反向 op（不删除原 op）。
- **全局历史（S4）**：侧栏入口、跨任务时间线、点击任务跳转。推送与剪贴板、
- **设置覆盖层**：外观（浅色/暗色、密度、侧栏宽度）、任务、提醒、AI、同步与数据（账户登录/注册/同步状态/立即同步/退出）、成员、快捷键、关于；脏状态、保存/放弃。
- **AI 助手**：API 直连兼容 OpenAI Chat Completions（DeepSeek / Ollama / LM Studio 等），密钥仅在 Rust 侧读取；模型输出**操作列表**（创建 / 修改字段 / 标签 / 子任务 / 状态 / 删除），预览后一次事务写入（`source="ai"`），toast 可批量撤销；危险操作默认关闭，需在设置中开启并二次确认；支持图片输入（≤5 张、压缩到 ≤1568px / ≤5MB、仅内存不落盘）。网页版 DeepSeek 桥接源码保留，当前通过 `SHOW_WEB_BRIDGE = false` 在界面上隐藏，改为 `true` 即可恢复。
- **快捷添加与右键菜单**：延期、钉为便利贴、查看历史、删除。
- **键盘**：`Esc`、`Ctrl+N`、`Ctrl+F`、`Ctrl+Shift+T`、`Ctrl+,`、`Ctrl+Enter`、`↑/↓`、`Enter`、`Space`。
- **视觉**：暗色令牌、焦点环、骨架屏、空态、错误提示、`prefers-reduced-motion`、图标全部替换为 `lucide-svelte`（无 emoji 图标）；应用启动使用内联 Logo 占位并淡出，不出现白色窗口。

## 演示状态参数

浏览器预览可用查询参数直接打开某个界面，便于逐屏查看：

| 参数 | 效果 |
| --- | --- |
| `?demo=detail` | 打开首条任务详情 |
| `?demo=history` | 打开首条任务历史 |
| `?demo=global` | 打开全局历史 |
| `?demo=settings` | 打开设置 |
| `?demo=ai` | 打开 AI 助手 |
| `?demo=sticky` | 主窗口收起为便利贴 |
| `?demo=floating` | 打开 2 个浮动便利贴 |
| `?demo=calendar` | 日历视图 |
| `?demo=stats` | 统计视图 |
| `?demo=dark` | 暗色模式 |
| `?skeleton=1` | 演示任务列表骨架屏（默认直接出内容，无模拟加载延迟） |

例如 <http://127.0.0.1:1420/?demo=detail>。

## 目录

```text
windows/
├── src/
│   ├── styles/tokens.css         设计令牌（唯一视觉参数来源）
│   ├── lib/
│   │   ├── types.ts              Task / Workspace / Member / HistoryOp / Settings 等领域类型
│   │   ├── utils.ts              时间、截止、优先级格式化
│   │   ├── demo-data.ts          浏览器预览用的干净初始数据（Tauri 模式不加载）
│   │   ├── ipc.ts                Tauri 命令薄封装 + 浏览器降级路由
│   │   ├── ipc-bindings.generated.ts  tauri-specta 生成产物（勿手改）
│   │   └── store.svelte.ts       投影缓存、工作区切换、写操作、设置
│   ├── components/               TitleBar / Sidebar / WorkspaceSwitcher / TaskRow / DetailDrawer …
│   ├── StickyApp.svelte          独立便利贴窗口的轻量入口
│   ├── sticky-main.ts            sticky.html 的启动脚本
│   ├── main.ts                   主窗口入口：显示窗口、等待 bootstrap、淡出启动占位、空闲预取
│   └── App.svelte                主窗口三栏布局、快捷键、窗口控制
├── index.html                    主窗口入口（内联启动占位 + 主题恢复 + 尽早 show）
├── sticky.html                   便利贴独立 Vite 入口
├── src-tauri/src/
│   ├── lib.rs                    Tauri Builder、命令注册、窗口生命周期
│   ├── core_domain.rs            HLC / op / LWW / OR-Set / reducer
│   ├── storage.rs                SQLite schema、迁移、op_log、本地偏好
│   ├── commands.rs               bootstrap / task / workspace / history / settings / ai key
│   ├── ai.rs                     AI 命令层：上下文、keyring、HTTP 调用、意图写入
│   ├── reminder/                 提醒调度（scheduler 纯逻辑 + 计时循环 + 通知）
│   └── windows.rs                sticky 窗口创建、关闭、主窗口显示隐藏
│   ai-core/                      纯 AI 逻辑：提示词、JSON 提取、schema 归一化、端点拼接
├── scripts/                      Edge/Puppeteer 视觉验收与原生窗口枚举脚本
├── desktop/                      已构建的调试版 exe
└── shots/                        验收截图
```

## 与设计文档的对应

| 文档 | 实现 |
| --- | --- |
| `docs/design-tokens.md` | [`src/styles/tokens.css`](src/styles/tokens.css) |
| `docs/windows-frontend-spec.md` | Svelte 5 Runes、无外部状态库、前端不持久化业务数据 |
| `docs/ui-implementation-spec.md` S1 | [`App.svelte`](src/App.svelte)、[`TaskRow.svelte`](src/components/TaskRow.svelte)、[`DetailDrawer.svelte`](src/components/DetailDrawer.svelte) |
| S2 / S3 便利贴 | [`sticky.html`](sticky.html)、[`StickyApp.svelte`](src/StickyApp.svelte)、[`StickyMode.svelte`](src/components/StickyMode.svelte)、[`FloatingSticky.svelte`](src/components/FloatingSticky.svelte) |
| S4 全局历史 | [`GlobalHistory.svelte`](src/components/GlobalHistory.svelte)、[`HistoryTimeline.svelte`](src/components/HistoryTimeline.svelte) |
| 工作区与成员 | [`WorkspaceSwitcher.svelte`](src/components/WorkspaceSwitcher.svelte)、[`Sidebar.svelte`](src/components/Sidebar.svelte)、[`SettingsOverlay.svelte`](src/components/SettingsOverlay.svelte) |
| 设置与快捷键 | [`SettingsOverlay.svelte`](src/components/SettingsOverlay.svelte) |
| `docs/ai-local-integration.md` | [`AiIntentModal.svelte`](src/components/AiIntentModal.svelte)，意图操作预览/确认/撤销，`source="ai"`；密钥走 Rust + Credential Manager |

## 常用命令

```bat
npm run dev             # 浏览器预览
npm run build           # 前端生产构建（含 index.html + sticky.html 多入口）
npm run check           # svelte-check
npm run gen:bindings    # 重新生成 src/lib/ipc-bindings.generated.ts
npm run check:bindings  # 校验 bindings 与 Rust 命令签名一致（CI 用，无 diff 时输出 BINDINGS_OK）
npm run tauri dev       # 原生窗口开发
npm run tauri:build     # 原生构建（no bundle）
npm run shoot           # 用 Edge 批量截图（需先启动 dev）
npm run interact        # 端到端交互回归（需先启动 dev）
npm run verify:changes  # 工作区/成员/密钥/独立便利贴专项验收（需先启动 dev）
npm run verify:native   # 原生双窗口 + Rust 投影 DOM 自检（需先构建调试版）
npm run verify:sync     # 同步单测 + 临时 uvicorn 端到端（无需手工启服务端）
npm run verify:dsh      # dsh HTTP 端到端（注册/推送/pull/ack/剪贴板上行）

纯逻辑单测请用 `cd src-tauri; cargo test --lib --no-default-features`：Windows GNU 下带 Tauri 的测试二进制缺少 Common-Controls v6 清单，会在启动时以 `0xc0000139` 退出。
cd src-tauri/ai-core && cargo test   # AI 提示词/JSON 解析/schema 归一化单元测试
```

原生构建说明：本机使用 `x86_64-pc-windows-gnu`，Tauri 的 `crate-type` 已收窄为 `rlib`，避免 MinGW/UCRT 下 cdylib 导出序号过大；`start-desktop.bat` / `build-desktop.bat` 会把 WinLibs 加入 `PATH`，并把 `CARGO_TARGET_DIR` 指到 `%TEMP%\todo-target`。在中文路径下直接 `cargo check` 可能触发 MinGW 临时文件链接失败，请沿用脚本环境。`src-tauri/build.rs` 会自动把图标复制到 `%TEMP%\todo-build-icons` 并通过 `TAURI_CONFIG` 覆盖 `bundle.icon`，避免 `windres` 读取中文路径下的 `.ico` 失败。

## 双窗口自检

`npm run verify:native` 会以 `TODO_VERIFY_WINDOWS=1` 启动调试版，自动创建主形态便利贴窗口（创建时隐藏，由 `StickyApp` 就绪后自行显示），读取实际 WebviewWindow 列表与两个窗口的 DOM 状态后退出。预期输出：

```text
windows=2
main
sticky-main
mainDom=http://127.0.0.1:1420/#MAIN_OK:8
stickyDom=http://127.0.0.1:1420/sticky.html#STICKY_OK:4
```

`MAIN_OK` / `STICKY_OK` 表示两个窗口都成功从 Rust `op_log` 投影加载了任务；`STICKY_ERROR` 表示便利贴初始化投影失败。该自检钩子只在 `debug_assertions` 构建中存在。

## 后续工作

1. ✅ `ipc.ts` 已改为调用 `ipc-bindings.generated.ts` 的 `commands.*`（保留 `errorMessage`、`isTauri`
   与事件监听）；命令声明变化后先 `npm run gen:bindings`，`npm run check:bindings` 校验生成文件与 Rust 一致。
2. ✅ Toast 点击跳转已覆盖两种情形：进程存活时由 WinRT `on_activated` 回调定位任务；进程已退出时由
   `todo-ieew://` 协议激活（启动时写 `HKCU\Software\Classes\todo-ieew`，单实例插件把第二个实例的
   argv 转发给主进程，前端 `store.init()` 里注册的 `open-task` 监听完成定位）。诊断：`TodoWindows.exe --test-toast`
   启动 3 秒后弹一条带 `demo-task` 定位的测试通知，点它应唤起主窗口并定位。
3. 托盘通知点击跳转仍需人工实测（通知区域点击行为依赖系统设置）；不支持时保持「通知 + 右键稍后提醒」的降级形态。
4. Android 端按同一套 `op_log` reducer 与 `shared/testvectors/` 实现，并对齐提醒、日历、统计与 AI 意图契约（见 `docs/ai-intent-contract.md` 第九节）。
