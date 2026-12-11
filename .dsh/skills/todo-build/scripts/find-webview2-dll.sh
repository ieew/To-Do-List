#!/usr/bin/env bash
# 定位 x64 的 WebView2Loader.dll —— Tauri 在运行期动态加载它，缺了 exe 直接退出。
# 用法：bash scripts/find-webview2-dll.sh     打印绝对路径；找不到退出码 1。
set -euo pipefail

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../../.." && pwd -P)
shopt -s nullglob

candidates=()
[ -n "${WEBVIEW2_LOADER_DLL:-}" ] && candidates+=("$WEBVIEW2_LOADER_DLL")
candidates+=("$repo/windows/runtime/WebView2Loader.dll")
# 本机做过 Windows 构建时，cargo 的 webview2-com-sys 构建脚本会把 DLL 解到 target 下。
candidates+=("$repo"/windows/src-tauri/target/x86_64-pc-windows-msvc/*/build/webview2-com-sys-*/out/x64/WebView2Loader.dll)
candidates+=("$repo"/.toolchain/win-build/build/src-tauri/target/x86_64-pc-windows-msvc/*/build/webview2-com-sys-*/out/x64/WebView2Loader.dll)
candidates+=("$repo/.toolchain/win-pkg/WebView2Loader.dll")

for candidate in "${candidates[@]}"; do
  if [ -f "$candidate" ] && [ -r "$candidate" ]; then
    printf "%s\n" "$candidate"
    exit 0
  fi
done

cat >&2 <<'EOF'
找不到 x64 的 WebView2Loader.dll。可选做法：
  1) 显式指定：WEBVIEW2_LOADER_DLL=/path/to/WebView2Loader.dll bash scripts/find-webview2-dll.sh
  2) 从旧的 Windows 发布 zip 里解出来；
  3) 在本机跑一次 Windows 交叉构建（DLL 会出现在 cargo target 下）。
长期解法是把 DLL 提交到 windows/runtime/，见 SKILL.md「打包便携版」。
EOF
exit 1