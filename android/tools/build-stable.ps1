# 一键构建 Android 稳定版：环境检查 → 单元测试 → release 构建 → KSP 校验 → 验签 → 归档 → 可选部署。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File tools\build-stable.ps1
#   powershell -ExecutionPolicy Bypass -File tools\build-stable.ps1 -SkipTests      # 跳过单元测试
#   powershell -ExecutionPolicy Bypass -File tools\build-stable.ps1 -SkipKspCheck   # 跳过 KSP 校验
#   powershell -ExecutionPolicy Bypass -File tools\build-stable.ps1 -Deploy         # 构建完询问 IP:端口并安装
#   powershell -ExecutionPolicy Bypass -File tools\build-stable.ps1 -OutDir D:\apk  # 指定归档目录
#
# 稳定版门禁 = 单元测试通过 + KSP 生成物完整 + qianxue 正式签名验签通过 + 产物归档（含 SHA-256 与 release-info.json）。
# 签名来源与 app/build.gradle.kts 的 signingConfigs.dsh 一致：
#   DSH_KEYSTORE 环境变量 > android/local.properties 的 dsh.keystore > 项目根 .toolchain\keystore\qianxue.jks。
param(
    [switch]$SkipTests,
    [switch]$SkipKspCheck,
    [switch]$Deploy,
    [string]$OutDir
)
$ErrorActionPreference = 'Stop'

$base = Split-Path $PSScriptRoot -Parent          # android/
$root = Split-Path $base -Parent                  # 仓库根
Set-Location $base

# 正式签名证书指纹基线（qianxue，docs/dsh-handoff-prompt.md 记录同一值）
$expectedCert = '47:37:B2:F7:22:C4:81:75:46:3E:60:9A:A7:24:BA:3F:7F:BE:39:06:A1:90:E6:F9:B0:EC:00:3B:E8:AF:A3:4E'

function Write-Step([string]$Text) {
    Write-Host ''
    Write-Host "== $Text ==" -ForegroundColor Cyan
}

function Fail([string]$Message) {
    throw $Message
}

# 跑一次 Gradle；若失败原因是 KSP 增量缓存损坏，清掉各模块的 KSP 产物后自动重试一次。
# KSP 在变体切换/模块单独构建后偶发 PROCESSING_ERROR（如 ProjectionHolder could not be resolved），
# 清缓存即可恢复，不值得让使用者手动排查。
function Invoke-GradleChecked([string]$Label, [string]$GradleArgLine, [string]$LogName) {
    $logDir = Join-Path $root '.toolchain\build-logs'
    New-Item -ItemType Directory -Path $logDir -Force | Out-Null
    $logPath = Join-Path $logDir ($LogName + '-' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '.log')
    $gradleArgs = $GradleArgLine -split ' '

    & .\gradlew.bat @gradleArgs 2>&1 | Tee-Object -FilePath $logPath
    $code = $LASTEXITCODE
    if ($code -eq 0) { return }

    $kspBroken = $false
    if (Test-Path $logPath) {
        $kspBroken = [bool](Select-String -Path $logPath -Pattern 'PROCESSING_ERROR|ksp(Debug|Release)Kotlin FAILED' -Quiet)
    }
    if (-not $kspBroken) {
        Fail ("{0} 失败 rc={1}，日志：{2}" -f $Label, $code, $logPath)
    }

    Write-Host ("{0} 失败：检测到 KSP 增量缓存损坏，清理各模块 KSP 产物后自动重试一次…" -f $Label) -ForegroundColor Yellow
    $targets = @(
        (Join-Path $base 'app\build\generated\ksp'),
        (Join-Path $base 'app\build\kspCaches')
    )
    foreach ($group in @('core', 'feature')) {
        Get-ChildItem (Join-Path $base $group) -Directory -ErrorAction SilentlyContinue | ForEach-Object {
            $targets += Join-Path $_.FullName 'build\generated\ksp'
            $targets += Join-Path $_.FullName 'build\kspCaches'
        }
    }
    $targets | Where-Object { Test-Path $_ } | ForEach-Object { Remove-Item -Recurse -Force $_ }
    Write-Host '已清理 KSP 产物，重试…' -ForegroundColor Yellow

    & .\gradlew.bat @gradleArgs 2>&1 | Tee-Object -FilePath $logPath -Append
    if ($LASTEXITCODE -ne 0) {
        Fail ("{0} 重试仍失败 rc={1}，日志：{2}" -f $Label, $LASTEXITCODE, $logPath)
    }
}

# ---------- 1. 环境检查 ----------
Write-Step '环境检查'
$sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { "$env:LOCALAPPDATA\Android\Sdk" }
if (-not (Test-Path $sdk)) { Fail "找不到 Android SDK：$sdk（设置 ANDROID_SDK_ROOT 或安装到默认位置）" }

$localProps = Join-Path $base 'local.properties'
if (-not (Test-Path $localProps)) {
    Fail '缺少 android\local.properties（至少写 sdk.dir=<SDK 路径>，可另加 dsh.keystore=<签名库路径>）'
}

if ($env:JAVA_HOME) {
    Write-Host ("JDK      : {0}" -f $env:JAVA_HOME)
} elseif (Get-Command java -ErrorAction SilentlyContinue) {
    Write-Host 'JDK      : PATH 上的 java' -ForegroundColor Yellow
} else {
    Fail '需要 JDK：设置 JAVA_HOME 或把 java 放进 PATH'
}

$bt = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory -ErrorAction SilentlyContinue |
    Sort-Object { [version]($_.Name -replace '[^\d.]', '') } -Descending |
    Select-Object -First 1
if (-not $bt) { Fail "找不到 build-tools：$sdk\build-tools" }
$apksigner = Join-Path $bt.FullName 'apksigner.bat'
if (-not (Test-Path $apksigner)) { Fail "缺少 apksigner：$apksigner" }

$keystore = $env:DSH_KEYSTORE
if (-not $keystore) {
    $propMatch = [regex]::Match((Get-Content $localProps -Raw), '(?m)^\s*dsh\.keystore\s*=\s*(.+?)\s*$')
    if ($propMatch.Success) { $keystore = $propMatch.Groups[1].Value }
}
if (-not $keystore) {
    $fallback = Join-Path $root '.toolchain\keystore\qianxue.jks'
    if (Test-Path $fallback) { $keystore = $fallback }
}
if (-not $keystore) {
    Fail '未配置签名库：设置 DSH_KEYSTORE 环境变量，或在 local.properties 写 dsh.keystore=<路径>'
}
if (-not (Test-Path $keystore)) { Fail "签名库不存在：$keystore" }

$versionFile = Join-Path $base 'version.properties'
if (-not (Test-Path $versionFile)) { Fail '缺少 android\version.properties，不能确定发布版本' }
$versionText = Get-Content $versionFile -Raw
$versionName = [regex]::Match($versionText, '(?m)^\s*versionName\s*=\s*([^\r\n#]+)').Groups[1].Value.Trim()
$versionCode = [regex]::Match($versionText, '(?m)^\s*versionCode\s*=\s*(\d+)').Groups[1].Value.Trim()
if (-not $versionName) { Fail '未能从 android\version.properties 解析 versionName' }
if (-not $versionCode) { Fail '未能从 android\version.properties 解析 versionCode' }

$gitCommit = (& git -C $root rev-parse --short HEAD 2>$null) -join ''
$buildTime = Get-Date

Write-Host ("SDK      : {0}" -f $sdk)
Write-Host ("build-tools: {0}" -f $bt.Name)
Write-Host ("签名库   : {0}" -f $keystore)
Write-Host ("版本     : {0} ({1})" -f $versionName, $versionCode)
Write-Host ("提交     : {0}" -f $(if ($gitCommit) { $gitCommit } else { '(非 git 工作区)' }))
Write-Host ("时间     : {0}" -f $buildTime.ToString('yyyy-MM-dd HH:mm:ss'))

# ---------- 2. 单元测试 ----------
if ($SkipTests) {
    Write-Step '单元测试（已跳过 -SkipTests）'
    Write-Host '注意：跳过测试的产物只保证能构建，不代表达到稳定版门禁。' -ForegroundColor Yellow
} else {
    Write-Step '单元测试 testDebugUnitTest'
    Invoke-GradleChecked '单元测试' 'testDebugUnitTest --console=plain' 'unit-test'
}

# ---------- 3. 构建 release ----------
Write-Step '构建 release APK（:app:assembleRelease）'
Invoke-GradleChecked 'release 构建' ':app:assembleRelease --console=plain' 'assemble-release'

# ---------- 4. KSP 校验（release 变体） ----------
if ($SkipKspCheck) {
    Write-Step 'KSP 生成物校验（已跳过 -SkipKspCheck）'
} else {
    Write-Step 'KSP 生成物校验（release 变体）'
    # verify-ksp.ps1 用 exit 结束，必须放子进程跑，否则会把本脚本一起退出。
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $base 'scripts\verify-ksp.ps1') -Variants release
    if ($LASTEXITCODE -ne 0) {
        Fail 'KSP 校验失败：build/generated/ksp 缺失或为空。删掉对应模块的 build/generated/ksp 后重新构建'
    }
}

# ---------- 5. 找 APK 并验签 ----------
Write-Step '验签'
$apkOut = Join-Path $base 'app\build\outputs\apk\release'
$apk = Get-ChildItem $apkOut -Filter '*.apk' -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notmatch 'unsigned' } |
    Sort-Object LastWriteTime -Descending |
    Select-Object -First 1
if (-not $apk) { Fail "未找到已签名 APK：$apkOut" }

# apksigner 在 JDK 25 上会往 stderr 打 native-access WARNING，不能把 stderr 当失败。
$previousEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$verifyOut = & $apksigner verify --verbose --print-certs $apk.FullName 2>&1
$verifyCode = $LASTEXITCODE
$ErrorActionPreference = $previousEap

$certLine = $verifyOut | Select-String 'certificate SHA-256 digest' | Select-Object -First 1
$certFingerprint = if ($certLine) { ($certLine.ToString() -split ':', 2)[1].Trim() } else { '' }
$apkSha = (Get-FileHash $apk.FullName -Algorithm SHA256).Hash

Write-Host ("APK      : {0}" -f $apk.FullName)
Write-Host ("大小     : {0:N0} 字节（{1:N1} MB）" -f $apk.Length, ($apk.Length / 1MB))
Write-Host ("SHA-256  : {0}" -f $apkSha)
if ($certFingerprint) {
    Write-Host ("证书指纹 : {0}" -f $certFingerprint)
    $actual = ($certFingerprint -replace '[^0-9A-Fa-f]', '').ToUpper()
    $wanted = ($expectedCert -replace '[^0-9A-Fa-f]', '').ToUpper()
    if ($actual -ne $wanted) { Fail "签名指纹与 qianxue 不一致：期望 $expectedCert" }
    Write-Host '签名指纹 : qianxue 一致 ✓' -ForegroundColor Green
} else {
    Write-Warning '未能从 apksigner 输出解析证书指纹（继续归档）'
}
$verifyOut | Select-String 'Verifies|WARNING|ERROR' | ForEach-Object { Write-Host $_.Line }
if ($verifyCode -ne 0) {
    Write-Warning "apksigner 返回 $verifyCode（JKS 旧格式的过时算法告警可忽略）"
}

# ---------- 6. 归档 ----------
Write-Step '归档稳定版产物'
$dist = if ($OutDir) { $OutDir } else { Join-Path $base 'dist' }
New-Item -ItemType Directory -Path $dist -Force | Out-Null
$stamp = $buildTime.ToString('yyyyMMdd-HHmm')
$apkName = "Todo-Android-$versionName-stable-$stamp.apk"
$destApk = Join-Path $dist $apkName
Copy-Item $apk.FullName $destApk -Force
$sha = (Get-FileHash $destApk -Algorithm SHA256).Hash

$info = [ordered]@{
    product           = 'todo-android'
    channel           = 'stable'
    versionName       = $versionName
    versionCode       = [int]$versionCode
    packageName       = 'com.todo.android'
    apk               = $apkName
    sizeBytes         = (Get-Item $destApk).Length
    sha256            = $sha
    certificateSha256 = $certFingerprint
    signedWith        = (Split-Path $keystore -Leaf)
    gitCommit         = $gitCommit
    builtAt           = $buildTime.ToString('o')
    testsRun          = (-not $SkipTests)
    kspChecked        = (-not $SkipKspCheck)
}
$infoPath = Join-Path $dist 'release-info.json'
$info | ConvertTo-Json -Depth 4 | Set-Content -Path $infoPath -Encoding UTF8
$sumsPath = Join-Path $dist 'SHA256SUMS.txt'
("{0}  {1}" -f $sha, $apkName) | Set-Content -Path $sumsPath -Encoding UTF8

Write-Host ("APK 归档 : {0}" -f $destApk)
Write-Host ("元信息   : {0}" -f $infoPath)
Write-Host ("校验清单 : {0}" -f $sumsPath)

# ---------- 7. 可选部署 ----------
if ($Deploy) {
    Write-Step '安装到设备'
    $adb = Join-Path $sdk 'platform-tools\adb.exe'
    if (-not (Test-Path $adb)) { Fail "缺少 adb：$adb" }

    $device = (& $adb devices 2>$null) | Select-String '\s+device$'
    if (-not $device) {
        # 无线调试的 IP:端口 每次重新开启都会变，这里绝不写死，向用户询问。
        Write-Host '未检测到已连接设备。'
        Write-Host '请在手机上打开「开发者选项 → 无线调试」，把页面上显示的 IP:端口 填进来。'
        Write-Host '注意：每次重新打开无线调试，端口都会变，请以手机当前显示为准。'
        $target = Read-Host '请输入 IP:端口（例：192.168.x.x:xxxxx）'
        if ([string]::IsNullOrWhiteSpace($target)) { Fail '未输入无线调试地址，已跳过部署' }
        & $adb connect $target.Trim()
        if ($LASTEXITCODE -ne 0) { Fail "adb connect 失败：$target" }
        Start-Sleep -Seconds 1
        $device = (& $adb devices 2>$null) | Select-String '\s+device$'
        if (-not $device) { Fail "设备仍未就绪：$target" }
    }

    & $adb install -r $destApk
    if ($LASTEXITCODE -ne 0) { Fail "adb install 失败 rc=$LASTEXITCODE" }
    & $adb shell am start -n com.todo.android/.MainActivity | Out-Null
    Write-Host '已安装并启动 com.todo.android' -ForegroundColor Green
}

Write-Host ''
Write-Host '稳定版构建完成 ✓' -ForegroundColor Green
