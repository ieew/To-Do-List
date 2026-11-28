# 构建带正式签名的 Android release APK，并校验签名指纹。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File tools\build-release.ps1
#   powershell -ExecutionPolicy Bypass -File tools\build-release.ps1 -SkipBuild   # 只验签已有产物
#   powershell -ExecutionPolicy Bypass -File tools\build-release.ps1 -Deploy      # 构建后 adb install -r
#
# 签名来源与 app/build.gradle.kts 的 signingConfigs.dsh 一致：
#   DSH_KEYSTORE 环境变量 > android/local.properties 的 dsh.keystore > 手机默认路径。
# 本机签名库：项目根 .toolchain\keystore\qianxue.jks（已被 .gitignore 忽略，勿提交）。
param(
    [switch]$SkipBuild,
    [switch]$Deploy
)
$ErrorActionPreference = 'Stop'

$base = Split-Path $PSScriptRoot -Parent          # android/
$root = Split-Path $base -Parent                  # 仓库根
Set-Location $base

# 指纹基线：qianxue 正式签名证书（docs/dsh-handoff-prompt.md 记录同一值）
$expected = '47:37:B2:F7:22:C4:81:75:46:3E:60:9A:A7:24:BA:3F:7F:BE:39:06:A1:90:E6:F9:B0:EC:00:3B:E8:AF:A3:4E'

$sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { "$env:LOCALAPPDATA\Android\Sdk" }
$bt = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory |
    Sort-Object { [version]($_.Name -replace '[^\d.]', '') } -Descending |
    Select-Object -First 1
if (-not $bt) { throw "找不到 build-tools：$sdk\build-tools" }
$apksigner = Join-Path $bt.FullName 'apksigner.bat'
$zipalign = Join-Path $bt.FullName 'zipalign.exe'
foreach ($tool in @($apksigner, $zipalign)) {
    if (-not (Test-Path $tool)) { throw "缺少工具：$tool" }
}

if (-not $SkipBuild) {
    Write-Host '== gradlew :app:assembleRelease =='
    & .\gradlew.bat :app:assembleRelease --console=plain
    if ($LASTEXITCODE -ne 0) { throw "assembleRelease 失败 rc=$LASTEXITCODE" }
}

$outDir = Join-Path $base 'app\build\outputs\apk\release'
$apk = Get-ChildItem $outDir -Filter '*.apk' -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notmatch 'unsigned' } |
    Sort-Object LastWriteTime -Descending |
    Select-Object -First 1
if (-not $apk) { throw "未找到已签名 APK：$outDir" }

Write-Host ''
Write-Host ("APK : {0}" -f $apk.FullName)
Write-Host ("大小: {0:N0} 字节（{1:N1} MB）" -f $apk.Length, ($apk.Length / 1MB))
Write-Host ("SHA-256: {0}" -f (Get-FileHash $apk.FullName -Algorithm SHA256).Hash)

# apksigner 要求 zipalign 之后的包；AGP 产出的包已经对齐，这里只读校验。
# apksigner 在 JDK 25 上会往 stderr 打 native-access WARNING，不能把 stderr 当失败。
$previousEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$verify = & $apksigner verify --verbose --print-certs $apk.FullName 2>&1
$exit = $LASTEXITCODE
$ErrorActionPreference = $previousEap
$certLine = $verify | Select-String 'certificate SHA-256 digest' | Select-Object -First 1
$fingerprint = if ($certLine) { ($certLine.ToString() -split ':', 2)[1].Trim() } else { $null }
if ($fingerprint) {
    # apksigner 输出可能是无分隔符大写，统一归一化后比较。
    $normalized = ($fingerprint -replace '[^0-9A-Fa-f]', '').ToUpper()
    $expectedNormalized = ($expected -replace '[^0-9A-Fa-f]', '').ToUpper()
    Write-Host ("证书 SHA-256: {0}" -f $fingerprint)
    if ($normalized -eq $expectedNormalized) {
        Write-Host '签名指纹：与 qianxue 正式签名一致 ✓'
    } else {
        Write-Warning "签名指纹与预期不一致：期望 $expected"
    }
} else {
    Write-Warning '未能从 apksigner 输出解析证书指纹'
}
$verify | Select-String 'Verifies|WARNING|ERROR' | ForEach-Object { $_.Line }

if ($exit -ne 0) {
    Write-Warning "apksigner 校验返回 $exit（JKS 旧格式的过时算法告警可忽略）"
}

if ($Deploy) {
    $adb = Join-Path $sdk 'platform-tools\adb.exe'
    if (-not (Test-Path $adb)) { throw "缺少 adb：$adb" }

    $online = (& $adb devices 2>$null) | Select-String '\s+device$'
    if (-not $online) {
        # 无线调试的 IP:端口 每次重新开启都会变，这里绝不写死，向用户询问。
        Write-Host ''
        Write-Host '未检测到已连接设备。'
        Write-Host '请在手机上打开「开发者选项 → 无线调试」，把页面上显示的 IP:端口 填进来。'
        Write-Host '注意：每次重新打开无线调试，端口都会变，请以手机当前显示为准。'
        $target = Read-Host '请输入 IP:端口（例：192.168.x.x:xxxxx）'
        if ([string]::IsNullOrWhiteSpace($target)) { throw '未输入无线调试地址，已跳过部署' }
        & $adb connect $target.Trim()
        if ($LASTEXITCODE -ne 0) { throw "adb connect 失败：$target" }
        Start-Sleep -Seconds 1
        $online = (& $adb devices 2>$null) | Select-String '\s+device$'
        if (-not $online) { throw "设备仍未就绪：$target" }
    }

    Write-Host '== adb install -r =='
    & $adb install -r $apk.FullName
    if ($LASTEXITCODE -ne 0) { throw "adb install 失败 rc=$LASTEXITCODE" }
    & $adb shell am start -n com.todo.android/.MainActivity | Out-Null
    Write-Host '已安装并启动 com.todo.android'
}
