#!/usr/bin/env bash
# 载入 To-Do-List 在本机（fnOS）的 Android 构建环境。
# 用法：source .dsh/skills/todo-build/scripts/android-env.sh
# 只导出变量、不做安装；缺什么只打印一行提示，由使用者决定怎么补。

_todo_repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../../../.." && pwd -P)
_todo_tc=$_todo_repo/.toolchain

_todo_missing=0
_todo_export_dir() {
  if [ -d "$2" ]; then
    export "$1=$2"
  else
    printf "[env] 缺少 %s：%s\n" "$1" "$2" >&2
    _todo_missing=1
  fi
}

_todo_export_dir JAVA_HOME     "$_todo_tc/jdk"
_todo_export_dir ANDROID_HOME  "$_todo_tc/android-sdk"
if [ -n "${ANDROID_HOME:-}" ]; then export ANDROID_SDK_ROOT=$ANDROID_HOME; fi

# Gradle 缓存与 AGP 的用户级目录；GRADLE_USER_HOME 里带着 Gradle 9.7.1 的分发，
# build-linux.sh 靠它绕过 wrapper 下载。
[ -d "$_todo_tc/gradle-home" ] && export GRADLE_USER_HOME=$_todo_tc/gradle-home
[ -d "$_todo_tc/android-user-home" ] && export ANDROID_USER_HOME=$_todo_tc/android-user-home
[ -d "$_todo_tc/xdg-data" ] && export XDG_DATA_HOME=$_todo_tc/xdg-data

# Robolectric 在 user.home 下建下载锁；这里必须是绝对路径，相对路径会让它报锁文件错误。
mkdir -p "$_todo_tc/test-home" 2>/dev/null && export TODO_TEST_HOME=$_todo_tc/test-home

if [ -n "${JAVA_HOME:-}" ]; then PATH=$JAVA_HOME/bin:$PATH; fi
if [ -n "${ANDROID_HOME:-}" ]; then PATH=$ANDROID_HOME/platform-tools:$PATH; fi
export PATH

# 签名材料。keystore 在 .toolchain（被忽略），口令只在 android/local.properties（也被忽略）。
# 绝不把口令写进脚本或提交 —— Gradle 自己读 local.properties，build-linux.sh 需要环境变量。
if [ -f "$_todo_tc/keystore/qianxue.jks" ]; then
  export DSH_KEYSTORE=$_todo_tc/keystore/qianxue.jks
else
  printf "[env] 缺少签名库：%s\n" "$_todo_tc/keystore/qianxue.jks" >&2
  _todo_missing=1
fi
export DSH_KEY_ALIAS=${DSH_KEY_ALIAS:-qianxue}

_todo_props=$_todo_repo/android/local.properties
if [ -f "$_todo_props" ]; then
  if [ -z "${DSH_KEYSTORE_PASS:-}" ]; then
    DSH_KEYSTORE_PASS=$(sed -n "s/^[[:space:]]*dsh\.storePassword[[:space:]]*=[[:space:]]*//p" "$_todo_props" | head -n1)
  fi
  if [ -z "${DSH_KEY_PASS:-}" ]; then
    DSH_KEY_PASS=$(sed -n "s/^[[:space:]]*dsh\.keyPassword[[:space:]]*=[[:space:]]*//p" "$_todo_props" | head -n1)
  fi
  export DSH_KEYSTORE_PASS DSH_KEY_PASS
else
  printf "[env] 缺少 %s；签名口令需自己导出 DSH_KEYSTORE_PASS / DSH_KEY_PASS\n" "$_todo_props" >&2
fi

# D8 工具：ime-plugin/build-linux.sh 默认找 /tmp/r8.jar（本机不存在），这里指到 .toolchain 里那份。
if [ -f "$_todo_tc/tmp/r8.jar" ] && [ -z "${R8:-}" ]; then export R8=$_todo_tc/tmp/r8.jar; fi

if [ "$_todo_missing" -eq 0 ]; then
  _todo_java=$( "$JAVA_HOME/bin/java" -version 2>&1 | head -n1 )
  printf "[env] OK：%s；SDK %s\n" "${_todo_java:-JDK 版本未知}" "${ANDROID_HOME:-未设置}"
fi

unset _todo_repo _todo_tc _todo_missing _todo_props _todo_java
unset -f _todo_export_dir 2>/dev/null || true
