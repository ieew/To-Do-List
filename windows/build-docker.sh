#!/usr/bin/env bash
set -euo pipefail

usage() {
  printf '%s\n' '用法：bash windows/build-docker.sh [--build-image] [--exe-only]' \
    '默认只使用本地镜像；--build-image 先构建工具链镜像，再构建客户端。' \
    '构建工具链镜像可能联网下载基础镜像。' \
    'TODO_WINDOWS_RUST_BASE_IMAGE 和 TODO_WINDOWS_NODE_BASE_IMAGE 可分别指定 Rust 和 Node 基础镜像。' \
    'TODO_WINDOWS_DOCKER_IMAGE 可覆盖默认镜像 todo-windows-cross:bookworm-xwin0.23.1。' \
    'TODO_WINDOWS_OUTPUT 可指定产物目录，默认 windows/out-win64。'
}
build_image=false
client_args=()
for arg in "$@"; do
  case $arg in
    -h|--help) usage; exit 0 ;;
    --build-image) build_image=true ;;
    --exe-only) client_args=(--exe-only) ;;
    *) usage >&2; exit 2 ;;
  esac
done
command -v docker >/dev/null || {
  printf '%s\n' 'Docker不存在。请酌情安装或更换构建环境' >&2; exit 1;
}
docker info --format '{{.OSType}}' >/dev/null
src=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
image=${TODO_WINDOWS_DOCKER_IMAGE:-todo-windows-cross:bookworm-xwin0.23.1}
if "$build_image"; then
  docker build --platform linux/amd64 --build-arg "RUST_BASE_IMAGE=${TODO_WINDOWS_RUST_BASE_IMAGE:-rust:1-bookworm}" \
    --build-arg "NODE_BASE_IMAGE=${TODO_WINDOWS_NODE_BASE_IMAGE:-node:24-bookworm}" \
    -t "$image" - < "$src/scripts/windows-cross.Dockerfile"
fi
if ! metadata=$(docker image inspect --format '{{.Id}} {{.Os}}/{{.Architecture}}' -- "$image" 2>/dev/null); then
  printf '缺失的本地 Docker 镜像：\n  %s\n请自行准备镜像后重试。\n' "$image" >&2
  exit 1
fi
read -r image_id platform <<< "$metadata"
if [[ $platform != linux/amd64 ]]; then
  printf '镜像 %s 的平台是 %s，需要 linux/amd64。\n' "$image" "$platform" >&2
  exit 1
fi
out=${TODO_WINDOWS_OUTPUT:-"$src/out-win64"}
mkdir -p -- "$out"
out=$(cd -- "$out" && pwd -P)

docker run --rm --pull=never --platform linux/amd64 \
  --user "$(id -u):$(id -g)" \
  --env HOME=/tmp/todo-home --env CARGO_HOME=/tmp/todo-home/.cargo \
  --env TODO_WINDOWS_OUTPUT=/output \
  --mount "type=bind,source=$src,target=/source,readonly" \
  --mount "type=bind,source=$out,target=/output" \
  "$image_id" bash -euo pipefail -c '
    mkdir -p "$HOME"
    work=$(mktemp -d)
    # Debian 的 clang 包可能没有 clang-cl 别名；Clang 按调用名选择 CL 驱动。
    if ! command -v clang-cl >/dev/null && clang=$(type -P clang); then
      mkdir -p "$work/bin"
      ln -s "$clang" "$work/bin/clang-cl"
      export PATH="$work/bin:$PATH"
    fi
    cd "$work"
    tar -C /source --exclude=target -cf - build-linux.sh \
      package.json package-lock.json tsconfig.json vite.config.ts \
      index.html quick-add.html sticky.html src src-tauri | tar -xf -
    npm ci --no-audit --no-fund
    bash ./build-linux.sh "$@"
  ' build "${client_args[@]}"
printf '宿主机产物目录：%s\n' "$out"
