#!/usr/bin/env bash
# Build the Android Trime extension (no APK): javac -> patch Paho -> D8.
set -euo pipefail

missing() {
    printf '%s不存在。请酌情安装或更换构建环境\n' "$1" >&2
}

failed=0
for tool in java javac python3 mktemp mkdir rm cp; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        missing "${tool} 工具"
        failed=1
    fi
done

script=${BASH_SOURCE[0]}
[[ $script == */* ]] || script=./$script
base=$(cd -- "${script%/*}" && pwd)
ajar=${AJAR:-/usr/lib/android-sdk/platforms/android-23/android.jar}
r8=${R8:-/tmp/r8.jar}
paho=${PAHO:-$base/tools/lib/org.eclipse.paho.client.mqttv3-1.2.5.jar}
output=${TODO_IME_OUTPUT:-$base/out-linux}
check_jar() {
    if [[ ! -f "$2" || ! -r "$2" ]]; then
        missing "$1：$2"
        failed=1
    fi
}
check_jar 'android.jar（AJAR）' "$ajar"
check_jar 'D8 工具（R8）' "$r8"
check_jar 'Paho JAR（PAHO）' "$paho"
(( failed == 0 )) || exit 1

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir -p -- "$work/classes" "$work/dex"
shopt -s globstar nullglob
sources=("$base"/src/java/**/*.java)
(( ${#sources[@]} > 0 )) || { printf '没有找到 Java 源码。\n' >&2; exit 1; }

javac -source 8 -target 8 -encoding UTF-8 -nowarn \
    -classpath "$ajar:$paho" -d "$work/classes" "${sources[@]}"

patched="$work/paho-dex.jar"
python3 - "$paho" "$patched" <<'PY'
import sys
from zipfile import ZipFile

with ZipFile(sys.argv[1]) as source, ZipFile(sys.argv[2], 'w') as target:
    for entry in source.infolist():
        if entry.filename != 'org/eclipse/paho/client/mqttv3/internal/NetworkModuleService.class':
            target.writestr(entry, source.read(entry))
PY

classes=("$work"/classes/**/*.class)
java -cp "$r8" com.android.tools.r8.D8 --min-api 21 --lib "$ajar" \
    --output "$work/dex" "${classes[@]}" "$patched"

dex=("$work"/dex/*.dex)
if (( ${#dex[@]} != 1 )) || [[ ${dex[0]} != "$work/dex/classes.dex" ]]; then
    printf 'D8 未生成预期的单个 classes.dex。\n' >&2
    exit 1
fi
python3 - "${dex[0]}" <<'PY'
import re
import sys

with open(sys.argv[1], 'rb') as dex:
    if not re.fullmatch(rb'dex\n[0-9]{3}\x00', dex.read(8)):
        sys.exit('D8 产物的 DEX 文件头无效。')
PY

mkdir -p -- "$output"
cp -- "${dex[0]}" "$output/dsh-kit.dex"
printf '已生成 %s\n' "$output/dsh-kit.dex"
