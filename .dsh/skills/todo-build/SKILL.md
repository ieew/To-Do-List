---
name: todo-build
description: 编译、测试、打包 To-Do-List 仓库的四个端（Android APK、Trime 输入法 dsh-kit.dex、Windows Tauri 客户端、Python 服务端），升级发布版本号并产出可发布归档。用户提到构建、编译、打包、出包、跑单测、改版本号、发版，或要用 gradlew、docker 交叉编译、cargo-xwin、apksigner、D8、pytest 时使用。
---

# To-Do-List 编译与打包

## 四条铁律

1. **不在宿主机装任何东西**。本机是 fnOS，`apt` / `dpkg` / `snap` / `npm -g` / 改 `/etc` 一律禁止，即使缺工具、即使"批准了"。缺工具就报出缺什么、影响什么，把决定交回用户。所有构建脚本的报错格式也是这个意思：`xxx不存在。请酌情安装或更换构建环境`。
2. **工具链不在仓库里**。JDK、Android SDK、Gradle 缓存、签名库都在 `.toolchain/`（被 `.gitignore` 忽略，属于本机私有）。干净检出必须自己补齐这些，或改用 Docker 镜像。
3. **构建产物不进仓库**。`android/out-linux/`、`ime-plugin/out-linux/`、`windows/out-win64/`、各模块 `build/` 都已被忽略，别改这个规矩，也别 `git add -f`。
4. **改版本号是显式操作**。普通编译绝不自动改号；要发版就显式跑 `tools/bump-version.py`。

## 速查

| 目标 | 命令 | 产物 |
| --- | --- | --- |
| Android 全量单测 | `source .dsh/skills/todo-build/scripts/android-env.sh` 后 `cd android && ./gradlew test` | `android/**/build/test-results/` |
| Android 签名 APK | `bash android/build-linux.sh` | `android/out-linux/app-release.apk` |
| 输入法 dex | `bash ime-plugin/build-linux.sh` | `ime-plugin/out-linux/dsh-kit.dex` |
| 输入法 JVM 单测 | `bash ime-plugin/tools/test.sh` | 控制台输出 |
| Windows exe | 见「Windows 客户端」一节 | `windows/out-win64/todo-windows.exe` |
| Windows 前端检查 | `cd windows && npm run check && npm test` | — |
| 服务端单测 | `cd server && .venv/bin/python -m pytest -q` | — |
| 服务端静态检查 | `cd server && .venv/bin/ruff check .` | — |
| 升版本号 | `python3 tools/bump-version.py android patch` | 改 1–4 个版本文件 |

所有脚本都支持 `-h` 看用法，都遵守同一条约定：**只使用已有工具，缺什么报什么，不联网安装**。

## 本机工具链（.toolchain）

本机（这台 fnOS）已经把工具链备在仓库根 `.toolchain/` 下。Android 相关的环境变量集中在：

```bash
source .dsh/skills/todo-build/scripts/android-env.sh
```

它导出 `JAVA_HOME`（JDK 21）、`ANDROID_HOME` / `ANDROID_SDK_ROOT`（platform 37.0 + build-tools 37.0.0）、`GRADLE_USER_HOME`（内含 Gradle 9.7.1 分发）、`TODO_TEST_HOME`（Robolectric 的 `user.home`）、`DSH_KEYSTORE` 与两个签名口令（从 `android/local.properties` 读取，**口令只存在于那个被忽略的文件里，不要打印、不要写进任何脚本**）。

> `TODO_TEST_HOME` 必须是绝对路径。给 Robolectric 传相对路径会让它在锁文件上报错。

`PATH` 里会加上 `android-sdk/platform-tools`，`adb` 可用。真机安装用 `.toolchain/adb.sh`（它会先连固定 IP、再退化为 mDNS 发现，用 `transport_id` 定位设备）。

## Android

模块 Gradle 工程，Gradle 9.7.1、JDK 17+（本机 21）、`compileSdk`/`targetSdk` 37、`minSdk` 26。

```bash
source .dsh/skills/todo-build/scripts/android-env.sh
cd android

./gradlew test                          # 全部 JVM 单测（含 Robolectric、MockWebServer）
./gradlew :core:domain:test             # 只跑一致性向量 + 性质测试
./gradlew :app:testDebugUnitTest        # 只跑 app 模块
./gradlew :app:assembleDebug            # 调试包
./gradlew :app:assembleRelease          # 签名 release 包（签名配置见下）
```

单测结果汇总（含失败详情）：

```bash
python3 .dsh/skills/todo-build/scripts/summarize-tests.py
```

### 签名

debug 与 release 共用同一个 `dsh` keystore，这样调试包和发布包能互相覆盖安装。取值优先级写在 `android/app/build.gradle.kts`：

- 路径：`DSH_KEYSTORE` > `local.properties` 的 `dsh.keystore` > 手机上的默认路径。
- 口令：`DSH_KEYSTORE_PASS` / `DSH_KEY_PASS` > `local.properties` 的 `dsh.storePassword` / `dsh.keyPassword`。

签名材料绝不入库（`*.jks`、`local.properties` 都被忽略）。**不要**让 Gradle 自动生成 `debug.keystore`：签名不同会装不上去。

### 一键 Release（推荐）

```bash
bash android/build-linux.sh              # 使用本机 JDK/SDK/Gradle，构建并 apksigner 验签
bash android/build-linux.sh --offline    # 只用已备好的 Gradle 依赖
```

它做的事：校验 JDK≥17 → 解析 `local.properties` 的 SDK 与 keystore → 直接调用 `GRADLE_USER_HOME` 里那份 Gradle 9.7.1（避免 wrapper 在缓存为空时下载）→ `:app:assembleRelease` → 用同一个 JDK 跑 `apksigner verify`。口令在验签前被 `unset`，不会传给验签工具。

Docker 路径（`bash android/build-docker.sh`）需要本地镜像 `todo-android-build:local`，**本机没有这个镜像**；要用的先 `--build-image`（会联网）或自己准备。

## 输入法插件（Trime / dsh-kit.dex）

产物是 **dex 不是 APK**：`javac`（`-source 8 -target 8`）→ 打补丁去掉 Paho 的 `NetworkModuleService.class` → D8 生成 `classes.dex` → 校验 DEX 头 → 输出 `dsh-kit.dex`。

```bash
R8=.toolchain/tmp/r8.jar bash ime-plugin/build-linux.sh
AJAR=$PWD/.toolchain/android-sdk/platforms/android-37.0/android.jar \
  R8=$PWD/.toolchain/tmp/r8.jar bash ime-plugin/build-linux.sh   # 指定 android.jar 与 D8
```

- 缺省 `AJAR=/usr/lib/android-sdk/platforms/android-23/android.jar`、`R8=/tmp/r8.jar`，这两个路径在本机都**不存在**，所以每次都要显式传（或导出）。
- `TODO_IME_OUTPUT` 覆盖输出目录；Docker 路径需要镜像 `todo-ime-build:local`（本机也没有）。
- 单测：`bash ime-plugin/tools/test.sh`（纯 JVM，`tools/jvmtest/CoreTest.java`）。
- 端到端：`bash ime-plugin/tools/e2e.sh`（真起服务端 + 内嵌 broker，验登录→MQTT→pull→ack→重连）。它需要 `REPO/.venv/bin/python`，本机是 `server/.venv`，显式传 `PY=$PWD/server/.venv/bin/python`。

## Windows 客户端（Tauri 2 + Svelte 5）

本机只能交叉编译。可用的交叉镜像：**`todo-windows-cross:rust1.95-xwin0.23.1-nsis3.13`**（脚本默认的 `todo-windows-cross:bookworm-xwin0.23.1` 在本机不存在，必须用 `TODO_WINDOWS_DOCKER_IMAGE` 指定）。

```bash
TODO_WINDOWS_DOCKER_IMAGE=todo-windows-cross:rust1.95-xwin0.23.1-nsis3.13 \
TODO_WINDOWS_OUTPUT=$PWD/.toolchain/win-out \
bash windows/build-docker.sh --exe-only
```

- `--exe-only` 只出 `todo-windows.exe`；不带则出 NSIS 安装包（`bundle/nsis/*.exe`）。
- 一次全量构建约 7 分钟；脚本用 `--pull=never`，镜像必须事先存在。
- 容器内会先 `npm ci`，**需要网络**。本机 Docker 连不上宿主的 `127.0.0.1:7890` 代理（代理只监听 loopback），表现为 `npm ci` 超时或 `ECONNRESET`。临时修法见「坑」第 1 条。
- 本机原生构建（`bash windows/build-linux.sh`）要求本机有 `cargo-xwin`、`clang-cl`、`lld-link`、`llvm-rc`、`makensis`，当前不满足，别选这条路。

### 打包便携版（必做）

Tauri 在**运行期**动态加载 `WebView2Loader.dll`，它不出现在 exe 的导入表里，所以静态检查会误判"不需要 DLL"。缺了这个文件，用户双击就报错退出。

```bash
bash .dsh/skills/todo-build/scripts/pack-windows.sh \
  .toolchain/win-out/todo-windows.exe 0.2.0 dist
```

产出 `<dist>/Todo-Windows-<版本>-x64-portable.zip`（exe + `WebView2Loader.dll` + `如何运行.txt`）和同名 `.sha256`。DLL 由 `scripts/find-webview2-dll.sh` 定位：显式 `WEBVIEW2_LOADER_DLL` > `windows/runtime/WebView2Loader.dll` > cargo target 里 `webview2-com-sys` 的 `out/x64/` > `.toolchain/win-pkg/`。

> DLL 目前没有入库，只能从本机构建缓存或旧发布包里取。**长期解法**（已建议用户但未定）：把 132KB 的 `WebView2Loader.dll` 提交到 `windows/runtime/`，并在 `build-linux.sh` 里顺手拷进输出目录，就不必每次手工找。

### 前端检查

```bash
cd windows && npm run check   # svelte-check
cd windows && npm test        # 纯 node 单测（store / selectors / task-tree / 任务创建）
```

`npm run verify:sync` / `verify:dsh` 依赖 PowerShell，Linux 上跑不了。

## 服务端

Python 3.12 + FastAPI，虚拟环境在 `server/.venv`。

```bash
cd server
.venv/bin/python -m pytest -q                 # 全部测试
.venv/bin/python -m pytest -q tests/test_x.py  # 单个文件
.venv/bin/ruff check .                         # 静态检查（line-length 100）
.venv/bin/python -m uvicorn app.main:app --host 0.0.0.0 --port 8000 --workers 1
```

起服务端前需要 `TODO_SERVER_JWT_SECRET`（32 字节以上）。`--workers 1` 是硬要求：单写者模型，多 worker 会破坏 `op_log` 追加的串行性。

## 版本号

```bash
python3 tools/bump-version.py android patch --dry-run   # 先预览
python3 tools/bump-version.py windows minor
python3 tools/test_versioning.py                        # 脚本自身的单测
```

- `android`：`android/version.properties` 的 `versionName` + 单调递增的 `versionCode`。
- `ime`：`ime-plugin/src/java/com/dshkit/core/Session.java` 里的版本常量。
- `windows`：**四处必须一起改** —— `package.json`、`src-tauri/tauri.conf.json`、`src-tauri/Cargo.toml`，以及 `src-tauri/Cargo.lock` 里 `name = "todo-windows"` 那一条（不改它会因 `--locked` 直接构建失败）。

Windows 的「关于」页从 `@tauri-apps/api/app` 的 `getVersion()` 运行时读取，跟着 `tauri.conf.json` 走，不需要单独改前端。**如果哪天发现界面版本号不对，先查这一步有没有被写死成字符串。**

## 坑（都是踩过的）

1. **Docker 构建要联网时的代理**。容器进不了宿主的 `127.0.0.1:7890`（`172.17.0.1:7890` 也拒绝）。临时给 `windows/build-docker.sh` 的 `docker run` 加 `--network host` 和 `--env HTTP_PROXY/HTTPS_PROXY/ALL_PROXY=http://127.0.0.1:7890`、`--env NO_PROXY=localhost,127.0.0.1`，**构建完立刻还原**：
   ```bash
   cp windows/build-docker.sh .toolchain/tmp/build-docker.sh.orig   # 先备份
   # …改、构建…
   git checkout -- windows/build-docker.sh                          # 还原
   git status --short                                              # 必须干净
   ```
   这个补丁只为本机网络环境服务，绝不能提交。
2. **`--locked` 会因 `Cargo.lock` 未同步而失败**。改 Windows 版本号必须连 `Cargo.lock` 一起改，`bump-version.py` 已经处理。
3. **Robolectric 的锁文件**。`TODO_TEST_HOME` 必须是绝对路径，否则报锁文件错误；沙箱里 `HOME` 只读时尤其明显。
4. **并行构建会打出闪退包**。`gradle.properties` 里 `org.gradle.parallel=false`、`ksp.incremental=false` 是刻意的：并行会让 KSP/Hilt 在依赖 jar 未产出时开始处理，编过但一进页面就 `NoSuchMethodException`。不要为了提速改回来。
5. **仓库路径含中文**。`android.overridePathCheck=true` 必须保留，否则 AGP 直接拒绝构建。
6. **`/tmp` 不跨命令持久**。日志、脚本、临时产物一律写到 `.toolchain/` 下。
7. **D8 只接受单个 `classes.dex`**。`ime-plugin/build-linux.sh` 会校验这一点和 DEX 文件头，别绕过。

## 交付前检查

```bash
cd android && ./gradlew test                       # Android 单测全绿
python3 .dsh/skills/todo-build/scripts/summarize-tests.py
bash ime-plugin/tools/test.sh                      # 输入法单测
cd windows && npm run check && npm test            # Windows 前端
cd server && .venv/bin/python -m pytest -q         # 服务端
cd server && .venv/bin/ruff check .                # 服务端静态检查
git status --short                                 # 临时脚本、补丁、产物都不该出现在这里
```

发布归档还要求：APK 用 `apksigner verify` 通过、Windows zip 里 DLL 与 exe 同目录、每个产物都有 SHA256 校验和、版本号与 tag 一致。
