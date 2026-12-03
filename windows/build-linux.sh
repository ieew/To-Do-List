#!/usr/bin/env bash
set -euo pipefail

usage() {
  printf '%s\n' '用法：bash windows/build-linux.sh [--exe-only]' \
    '默认生成 Windows x64 NSIS 安装包；--exe-only 只生成应用 EXE。' \
    '使用本机 Node.js、npm、Rust、cargo-xwin、LLVM 和已安装的项目依赖。' \
    '可用 TODO_WINDOWS_OUTPUT 指定产物目录，默认 windows/out-win64。'
}
missing() {
  printf '%s不存在。请酌情安装或更换构建环境\n' "$1" >&2
}

if (( $# > 1 )); then usage >&2; exit 2; fi
flags=(--bundles nsis --no-sign)
case "${1-}" in
  '') ;;
  --exe-only) flags=(--no-bundle) ;;
  -h|--help) usage; exit 0 ;;
  *) usage >&2; exit 2 ;;
esac

src=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
target=x86_64-pc-windows-msvc
tools=(node npm cargo rustc cargo-xwin clang-cl lld-link llvm-rc)
if [[ ${flags[0]} == --bundles ]]; then tools+=(makensis); fi
failed=0
for tool in "${tools[@]}"; do
  if ! command -v "$tool" >/dev/null; then
    missing "$tool"
    failed=1
  fi
done
if [[ ! -x "$src/node_modules/.bin/tauri" ]]; then
  missing '项目本地 Tauri CLI（windows/node_modules/.bin/tauri）'
  failed=1
fi
if command -v rustc >/dev/null; then
  if ! libdir=$(cd -- "$src/src-tauri" && rustc --print target-libdir --target "$target") \
    || ! compgen -G "$libdir/libstd-*.rlib" >/dev/null; then
    missing "Rust 目标 $target 的标准库"
    failed=1
  fi
fi
if (( failed )); then exit 1; fi

out=${TODO_WINDOWS_OUTPUT:-"$src/out-win64"}
mkdir -p -- "$out"
out=$(cd -- "$out" && pwd -P)
# 明确指定 Cargo 产物路径，避免外部 CARGO_TARGET_DIR 影响产物查找。
export CARGO_TARGET_DIR="$src/src-tauri/target"
cd -- "$src"
npm run tauri -- build --runner cargo-xwin --target "$target" "${flags[@]}" -- --locked

release="$CARGO_TARGET_DIR/$target/release"
if [[ ${flags[0]} == --bundles ]]; then
  shopt -s nullglob
  artifacts=("$release"/bundle/nsis/*.exe)
else
  artifacts=("$release/todo-windows.exe")
fi
if (( ${#artifacts[@]} == 0 )); then
  printf '未找到 Windows 安装包：%s\n' "$release/bundle/nsis" >&2
  exit 1
fi
cp -v -- "${artifacts[@]}" "$out/"
printf '构建完成：%s\n' "$out"
