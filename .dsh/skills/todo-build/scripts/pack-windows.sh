#!/usr/bin/env bash
# 把 Windows exe 打成便携 zip：exe + WebView2Loader.dll + 运行说明 + SHA256。
# 用法：bash scripts/pack-windows.sh <exe 路径> <版本号> [输出目录，默认 dist]
set -euo pipefail

if [ $# -lt 2 ] || [ "$1" = -h ] || [ "$1" = --help ]; then
  printf "%s\n" '用法：bash scripts/pack-windows.sh <exe 路径> <版本号> [输出目录]' \
    '产物：<输出目录>/Todo-Windows-<版本>-x64-portable.zip 与 .sha256'
  [ $# -ge 2 ] || exit 2
  exit 0
fi

exe=$1
version=$2
out_dir=${3:-dist}

[ -f "$exe" ] || { printf "exe 不存在：%s\n" "$exe" >&2; exit 1; }
case $version in
  [0-9]*.[0-9]*.[0-9]*) ;;
  *) printf "版本号应形如 0.2.0，收到：%s\n" "$version" >&2; exit 1 ;;
esac

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
dll=$(bash "$script_dir/find-webview2-dll.sh") || exit 1

mkdir -p -- "$out_dir"
out_dir=$(cd -- "$out_dir" && pwd -P)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT

cp -- "$exe" "$work/Todo-Windows.exe"
cp -- "$dll" "$work/WebView2Loader.dll"

cat > "$work/如何运行.txt" <<EOF
待办清单 Windows 客户端 $version（便携版）

运行方式
  解压后双击 Todo-Windows.exe。Todo-Windows.exe 与 WebView2Loader.dll
  必须放在同一目录 —— 少了任何一个都启动不了。

为什么需要 WebView2Loader.dll
  Tauri 在运行期动态加载它（静态导入表里看不到这个依赖），
  缺了这个文件程序会直接报错退出。

另需系统安装 Microsoft Edge WebView2 Runtime：
  Windows 11 自带；Windows 10 多数已随 Edge 装上；
  若提示缺失，从 https://developer.microsoft.com/microsoft-edge/webview2/ 安装。

数据位置
  与 exe 同目录的 data\ 文件夹（首次运行自动创建）。
  连同 data\ 一起拷走即可迁移，删除该目录即清空本地数据。
EOF

zip=$out_dir/Todo-Windows-$version-x64-portable.zip
rm -f -- "$zip"
python3 - "$work" "$zip" <<'PY'
import os, sys, zipfile
work, zip_path = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as archive:
    for name in sorted(os.listdir(work)):
        archive.write(os.path.join(work, name), name)
PY

digest=$(sha256sum "$zip" | cut -d" " -f1)
printf "%s  %s\n" "$digest" "$(basename "$zip")" > "$zip.sha256"
printf "打包完成：%s\n" "$zip"
printf "SHA256：%s\n" "$digest"
printf "内含：Todo-Windows.exe + WebView2Loader.dll（%s）+ 如何运行.txt\n" "$(basename "$dll")"