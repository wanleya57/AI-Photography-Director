#!/usr/bin/env bash
# 统一环境变量：所有脚本先 source 本文件。
# 复审 F14：不再把 JDK/SDK/TMP 绑死到本机 D 盘或旧“04_端侧实现”目录。
# 可用环境变量覆盖：JAVA_HOME / ANDROID_HOME / GRADLE_USER_HOME / GRADLE_BIN /
#                    ADB_SERIAL / OUT_ROOT / PDTMP
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")/../.." && pwd)"

export JAVA_HOME="${JAVA_HOME:-$ROOT/.toolchain/jdk-17}"
export ANDROID_HOME="${ANDROID_HOME:-$ROOT/.toolchain/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$ROOT/.toolchain/gradle-home}"
export ANDROID_USER_HOME="${ANDROID_USER_HOME:-$ROOT/.toolchain/android-user}"

# 仅当调用方显式给出 PDTMP 时才改 TMP/TEMP；默认沿用系统临时目录。
# 说明：工程路径含中文时 AGP 需要 android.overridePathCheck=true（已在 gradle.properties）。
if [ -n "${PDTMP:-}" ]; then
  export TMP="$PDTMP"
  export TEMP="$PDTMP"
  mkdir -p "$TMP" 2>/dev/null || true
fi

export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

# 仓库实际布局：<repo>/android（不再有 04_端侧实现 前缀）
PROJECT="$ROOT/android"
GRADLE_BIN="${GRADLE_BIN:-$ROOT/.toolchain/gradle-8.11.1/bin/gradle}"
OUT_ROOT="${OUT_ROOT:-$ROOT/experiments}"

# 多机时用 ADB_SERIAL 指定设备；所有脚本统一通过 adb() 调用，避免串机。
ADB_BIN="${ADB_BIN:-adb}"
adb() {
  if [ -n "${ADB_SERIAL:-}" ]; then
    command "$ADB_BIN" -s "$ADB_SERIAL" "$@"
  else
    command "$ADB_BIN" "$@"
  fi
}

# 连接多于一台设备且未指定 serial 时直接失败，绝不猜设备。
require_single_device() {
  local n
  n=$(command "$ADB_BIN" devices | awk 'NR>1 && $2=="device" {c++} END {print c+0}')
  if [ -z "${ADB_SERIAL:-}" ] && [ "$n" -gt 1 ]; then
    echo "检测到 $n 台设备：请设置 ADB_SERIAL=<serial> 后重试" >&2
    return 1
  fi
  if [ -z "${ADB_SERIAL:-}" ] && [ "$n" -eq 1 ]; then
    ADB_SERIAL=$(command "$ADB_BIN" devices | awk 'NR>1 && $2=="device" {print $1; exit}')
    export ADB_SERIAL
  fi
  return 0
}
