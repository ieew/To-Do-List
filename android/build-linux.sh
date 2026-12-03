#!/usr/bin/env bash
set +x # 不跟踪签名凭据的展开。
set -euo pipefail

usage() {
  printf '%s\n' '用法：bash android/build-linux.sh [--offline]' \
    '使用项目的 DSH 签名构建并验证 Release APK；不会安装构建工具。' \
    '需要 JDK 17+、Gradle 9.7.1、Android SDK 37.0 / Build Tools 37.0.0。' \
    '可用 JAVA_HOME、ANDROID_HOME、GRADLE_USER_HOME 或 TODO_ANDROID_GRADLE 指定已安装工具。' \
    '签名变量：DSH_KEYSTORE、DSH_KEYSTORE_PASS、DSH_KEY_PASS、DSH_KEY_ALIAS（默认 qianxue）。' \
    '签名文件也可通过 android/local.properties 的 dsh.keystore 指定。' \
    'TODO_ANDROID_OUTPUT 默认 android/out-linux；--offline 仅使用已备好的 Gradle 依赖。'
}
missing() { printf '%s不存在。请酌情安装或更换构建环境\n' "$1" >&2; exit 1; }
fail() { printf '%s\n' "$1" >&2; exit 1; }

gradle_options=()
for arg in "$@"; do
  case $arg in
    -h|--help) usage; exit 0 ;;
    --offline) gradle_options=(--offline) ;;
    *) usage >&2; exit 2 ;;
  esac
done
[[ $(uname -s) == Linux && $(uname -m) == x86_64 ]] || missing 'Linux x86_64 构建环境'
project=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
out=${TODO_ANDROID_OUTPUT:-"$project/out-linux"}
[[ $out == /* ]] || out=$PWD/$out

if [[ -n ${JAVA_HOME:-} ]]; then
  java=$JAVA_HOME/bin/java
  [[ -x $java && -x $JAVA_HOME/bin/javac ]] || missing 'JAVA_HOME 中的 JDK'
  JAVA_HOME=$(cd -- "$JAVA_HOME" && pwd -P)
  export JAVA_HOME
  java=$JAVA_HOME/bin/java
else
  java=$(command -v java) || missing 'Java'
  command -v javac >/dev/null || missing 'JDK（javac）'
fi
java_version=$("$java" -version 2>&1) || missing '可运行的 JDK'
[[ $java_version =~ version\ \"([0-9]+) && ${BASH_REMATCH[1]} -ge 17 ]] || missing 'JDK 17 或更高版本'

# 采用 Java properties 的解析规则（例如转义的空格和 Unicode），与 AGP 保持一致。
sdk_from_props= keystore_from_props=
if [[ -f $project/local.properties ]]; then
  props_reader=$(mktemp --suffix=.java)
  trap 'rm -f -- "$props_reader"' EXIT
  printf '%s\n' 'import java.nio.file.*;' 'import java.util.Properties;' \
    'class LocalProperties {' \
    '  public static void main(String[] args) throws Exception {' \
    '    var p = new Properties();' \
    '    try (var stream = Files.newInputStream(Path.of(args[0]))) { p.load(stream); }' \
    '    for (String name : new String[]{"sdk.dir", "dsh.keystore"}) {' \
    '      String value = p.getProperty(name, "");' \
    '      if (value.indexOf(10) >= 0 || value.indexOf(13) >= 0) System.exit(2);' \
    '      System.out.println(value);' \
    '    }' '  }' '}' > "$props_reader"
  props=$("$java" "$props_reader" "$project/local.properties") || fail '无法解析 android/local.properties。'
  sdk_from_props=${props%%$'\n'*}
  if [[ $props == *$'\n'* ]]; then keystore_from_props=${props#*$'\n'}; fi
  rm -f -- "$props_reader"
  trap - EXIT
fi

sdk=${sdk_from_props:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}}
[[ -n $sdk ]] || missing 'Android SDK'
if [[ $sdk != /* ]]; then
  if [[ -n $sdk_from_props ]]; then sdk=$project/$sdk; else sdk=$PWD/$sdk; fi
fi
[[ -d $sdk ]] || missing 'Android SDK 目录'
sdk=$(cd -- "$sdk" && pwd -P)
[[ -f $sdk/platforms/android-37.0/android.jar ]] || missing 'Android SDK 平台 platforms;android-37.0'
for tool in aapt2 zipalign apksigner; do
  [[ -x $sdk/build-tools/37.0.0/$tool ]] || missing "Android Build Tools 37.0.0 的 $tool"
done
apksigner_jar=$sdk/build-tools/37.0.0/lib/apksigner.jar
[[ -r $apksigner_jar ]] || missing 'Android Build Tools 37.0.0 的 apksigner.jar'
export ANDROID_HOME=$sdk ANDROID_SDK_ROOT=$sdk

# 直接运行已安装的发行包，避免 Gradle wrapper 在缓存为空时自行下载 Gradle。
gradle=${TODO_ANDROID_GRADLE:-}
if [[ -z $gradle ]]; then
  for candidate in "${GRADLE_USER_HOME:-$HOME/.gradle}"/wrapper/dists/gradle-9.7.1-bin/*/gradle-9.7.1/bin/gradle; do
    if [[ -x $candidate ]]; then gradle=$candidate; break; fi
  done
fi
gradle=$(command -v "${gradle:-gradle}") || missing 'Gradle 9.7.1'
[[ $gradle == /* ]] || gradle=$PWD/$gradle
gradle_version=$("$gradle" --version) || missing '可运行的 Gradle 9.7.1'
[[ $gradle_version =~ (^|$'\n')Gradle\ 9\.7\.1($'\n'|$) ]] || missing 'Gradle 9.7.1'

keyfile=${DSH_KEYSTORE:-${keystore_from_props:-/storage/emulated/0/MT2/keystore/qianxue.jks}}
[[ $keyfile == /* ]] || keyfile=$project/$keyfile
[[ -f $keyfile && -r $keyfile ]] || missing 'DSH 签名密钥库（DSH_KEYSTORE 或 dsh.keystore 指定的可读文件）'
[[ ${DSH_KEYSTORE_PASS:-} == *[![:space:]]* ]] || missing '签名库密码（DSH_KEYSTORE_PASS）'
[[ ${DSH_KEY_PASS:-} == *[![:space:]]* ]] || missing '签名密钥密码（DSH_KEY_PASS）'
export DSH_KEYSTORE=$keyfile DSH_KEY_ALIAS=${DSH_KEY_ALIAS:-qianxue}

cd -- "$project"
"$gradle" --no-daemon --console=plain "${gradle_options[@]}" -Pandroid.builder.sdkDownload=false :app:assembleRelease
apk=app/build/outputs/apk/release/app-release.apk
[[ -s $apk ]] || missing '签名 Release APK'
# 使用同一 JDK 启动验证工具；不要把签名密码传给验证工具。
unset DSH_KEYSTORE_PASS DSH_KEY_PASS
"$java" -jar "$apksigner_jar" verify "$apk"
mkdir -p -- "$out"
if [[ ! $apk -ef $out/app-release.apk ]]; then
  cp -- "$apk" "$out/app-release.apk"
fi
printf '已验证签名的 APK：%s\n' "$out/app-release.apk"
