#!/usr/bin/env bash
# 统一环境变量：所有脚本先 source 本文件。
# 用 BASH_SOURCE 而不是 $0：source 时 $0 是父 shell，会算错 ROOT。
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")/../.." && pwd)"

export JAVA_HOME="$ROOT/.toolchain/jdk-17"
export ANDROID_HOME="$ROOT/.toolchain/android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export GRADLE_USER_HOME="$ROOT/.toolchain/gradle-home"
export ANDROID_USER_HOME="$ROOT/.toolchain/android-user"

# 说明：
# 1) 工程路径含中文，AGP 默认拒绝，已在 gradle.properties 打开 android.overridePathCheck；
# 2) C:\Users\<name>\AppData\Local\Temp 在当前机器不可写，JVM/adb 的临时目录统一指到 ASCII 路径；
#    首次使用请先执行 tools/make_tmp_junction.ps1（管理员不需要，普通用户可以建 junction）。
export TMP="D:/pdtmp"
export TEMP="$TMP"
mkdir -p "$TMP" 2>/dev/null || true

export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

PROJECT="$ROOT/04_端侧实现/android"
GRADLE_BIN="$ROOT/.toolchain/gradle-8.11.1/bin/gradle"
