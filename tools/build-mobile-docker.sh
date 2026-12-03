#!/usr/bin/env bash
set +x # 不跟踪签名配置的展开。
set -euo pipefail
project=$1; shift
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
case $project in
  android) image=${TODO_ANDROID_DOCKER_IMAGE:-todo-android-build:local}; out=${TODO_ANDROID_OUTPUT:-"$root/android/out-linux"}; output_var=TODO_ANDROID_OUTPUT ;;
  ime-plugin) image=${TODO_IME_DOCKER_IMAGE:-todo-ime-build:local}; out=${TODO_IME_OUTPUT:-"$root/ime-plugin/out-linux"}; output_var=TODO_IME_OUTPUT ;;
  *) exit 2 ;;
esac
build_image=false
if [[ ${1-} == --build-image ]]; then build_image=true; shift; fi
if [[ ${1-} == -h || ${1-} == --help || $# -ne 0 ]]; then
  printf '用法：bash %s/build-docker.sh [--build-image]\n默认仅使用本地镜像；--build-image 先构建工具链镜像（可能联网）。\n' "$project"
  if [[ ${1-} == -h || ${1-} == --help ]]; then exit 0; fi
  exit 2
fi
missing_tools=0
for tool in docker git tar; do
  if ! command -v "$tool" >/dev/null; then
    printf '%s不存在。请酌情安装或更换构建环境\n' "$tool" >&2
    missing_tools=1
  fi
done
(( missing_tools == 0 )) || exit 1
docker info --format '{{.OSType}}' >/dev/null
opts=()
if [[ $project == android ]]; then
  missing=0
  for var in DSH_KEYSTORE DSH_KEYSTORE_PASS DSH_KEY_PASS; do
    if [[ -z ${!var:-} ]]; then printf '%s不存在。请酌情安装或更换构建环境\n' "$var" >&2; missing=1; fi
  done
  if (( missing )); then signing_ok=false
  elif [[ ! -f $DSH_KEYSTORE || ! -r $DSH_KEYSTORE ]]; then
    echo 'DSH_KEYSTORE 指定的可读签名文件不存在。请酌情安装或更换构建环境' >&2
    signing_ok=false
  else
    signing_ok=true
    key=$(realpath -- "$DSH_KEYSTORE")
    opts+=(--mount "type=bind,source=$key,target=/signing.keystore,readonly" --env DSH_KEYSTORE=/signing.keystore
           --env DSH_KEYSTORE_PASS --env DSH_KEY_PASS --env DSH_KEY_ALIAS)
  fi
fi
if "$build_image" && [[ ${signing_ok:-true} == true ]]; then
  docker build --platform linux/amd64 -t "$image" - < "$root/$project/scripts/linux-cross.Dockerfile"
fi
if ! metadata=$(docker image inspect --format '{{.Id}} {{.Os}}/{{.Architecture}}' -- "$image" 2>/dev/null); then
  printf '缺失的本地 Docker 镜像：\n  %s\n请自行准备镜像，或显式传入 --build-image。\n' "$image" >&2
  exit 1
fi
[[ ${signing_ok:-true} == true ]] || exit 1
read -r image_id platform <<< "$metadata"
if [[ $platform != linux/amd64 ]]; then
  printf '镜像 %s 的平台是 %s，需要 linux/amd64。\n' "$image" "$platform" >&2; exit 1
fi
mkdir -p -- "$out"
out=$(cd -- "$out" && pwd -P)
# 仅复制工程文件，不把 .git、签名材料或本地构建配置传给容器。
{
  git -C "$root" ls-files --cached --others --exclude-standard -z -- "$project" shared |
    while IFS= read -r -d '' file; do
      case $file in */local.properties|*/keystore.properties|*.jks|*.keystore|*.p12|*.pfx) continue ;; esac
      if [[ -n ${key:-} && $root/$file -ef $key ]]; then continue; fi
      if [[ -f $root/$file && ! -L $root/$file ]]; then printf '%s\0' "$file"; fi
    done
} | tar -C "$root" --null -T - -cf - | docker run -i --rm --pull=never --platform linux/amd64 \
  --user "$(id -u):$(id -g)" --env HOME=/tmp/todo-home --env "$output_var=/output" \
  --mount "type=bind,source=$out,target=/output" "${opts[@]}" \
  "$image_id" bash -euo pipefail -c '
    mkdir -p "$HOME"
    work=$(mktemp -d)
    cd "$work"
    tar -xf -
    bash "$1/build-linux.sh" </dev/null
  ' build "$project"
printf '宿主机产物目录：%s\n' "$out"
