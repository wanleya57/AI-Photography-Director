#!/usr/bin/env bash
# 便携工具链安装：全部落在工作区 .toolchain/，不改系统环境、不需要管理员权限。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TC="$ROOT/.toolchain"
DL="$TC/downloads"
SDK="$TC/android-sdk"
mkdir -p "$DL" "$SDK"

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }

fetch() { # url dest
  local url="$1" dest="$2"
  if [ -s "$dest" ]; then log "已存在，跳过 $(basename "$dest")"; return; fi
  log "下载 $(basename "$dest") …"
  curl -L -sS --fail --retry 3 --retry-delay 2 --connect-timeout 20 -o "$dest.part" "$url"
  mv "$dest.part" "$dest"
  log "完成 $(basename "$dest") $(du -h "$dest" | cut -f1)"
}

# 1) JDK 17 (Temurin)
fetch "${JDK_URL:-https://mirrors.tuna.tsinghua.edu.cn/Adoptium/17/jdk/x64/windows/OpenJDK17U-jdk_x64_windows_hotspot_17.0.21.1_2.zip}" "$DL/jdk17.zip"
if [ ! -d "$TC/jdk-17" ]; then
  log "解压 JDK …"
  rm -rf "$TC"/tmp-jdk && mkdir -p "$TC/tmp-jdk"
  unzip -q "$DL/jdk17.zip" -d "$TC/tmp-jdk"
  src="$(find "$TC/tmp-jdk" -maxdepth 1 -type d -name 'jdk-17*' | head -1)"
  mv "$src" "$TC/jdk-17"; rm -rf "$TC/tmp-jdk"
fi

# 2) Gradle 8.11.1
fetch "${GRADLE_URL:-https://mirrors.cloud.tencent.com/gradle/gradle-8.11.1-bin.zip}" "$DL/gradle-8.11.1-bin.zip"
if [ ! -d "$TC/gradle-8.11.1" ]; then
  log "解压 Gradle …"
  unzip -q "$DL/gradle-8.11.1-bin.zip" -d "$TC"
fi

# 3) Android cmdline-tools
fetch "https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip" "$DL/cmdline-tools.zip"
if [ ! -d "$SDK/cmdline-tools/latest" ]; then
  log "解压 cmdline-tools …"
  rm -rf "$TC/tmp-cmdline" && mkdir -p "$TC/tmp-cmdline"
  unzip -q "$DL/cmdline-tools.zip" -d "$TC/tmp-cmdline"
  mkdir -p "$SDK/cmdline-tools"
  mv "$TC/tmp-cmdline/cmdline-tools" "$SDK/cmdline-tools/latest"
  rm -rf "$TC/tmp-cmdline"
fi

export JAVA_HOME="$TC/jdk-17"
export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"
export GRADLE_USER_HOME="$TC/gradle-home"
export ANDROID_USER_HOME="$TC/android-user"
export PATH="$JAVA_HOME/bin:$PATH"
mkdir -p "$GRADLE_USER_HOME" "$ANDROID_USER_HOME/cache"

log "JDK: $("$JAVA_HOME/bin/java" -version 2>&1 | head -1)"
log "Gradle: $("$TC/gradle-8.11.1/bin/gradle" --version 2>/dev/null | grep '^Gradle' | head -1)"

# Windows 版 cmdline-tools 只带 .bat，直接用 java 调 SdkManagerCli，避免 cmd/bash 引号问题
sm() {
  "$JAVA_HOME/bin/java" -Dcom.android.sdklib.toolsdir="$SDK/cmdline-tools/latest" -Duser.home="$ANDROID_USER_HOME" \
    -classpath "$SDK/cmdline-tools/latest/lib/sdkmanager-classpath.jar" \
    com.android.sdklib.tool.sdkmanager.SdkManagerCli --sdk_root="$SDK" "$@"
}

log "接受 SDK licenses …"
yes | sm --licenses > "$TC/licenses.log" 2>&1 || true

log "安装 platform-tools / platforms;android-35 / build-tools;35.0.0 …"
if ! sm "platform-tools" "platforms;android-35" "build-tools;35.0.0" > "$TC/sdkmanager.log" 2>&1; then
  log "sdkmanager 安装失败，见 $TC/sdkmanager.log"
  tail -20 "$TC/sdkmanager.log"
  exit 1
fi

log "刷新 licenses 后再次确认 …"
yes | sm --licenses > /dev/null 2>&1 || true

PROJ="$ROOT/04_端侧实现/android"
printf 'sdk.dir=%s\n' "$(cygpath -m "$SDK" 2>/dev/null || echo "$SDK")" > "$PROJ/local.properties"
log "写入 $PROJ/local.properties"

log "SDK 组件："
ls "$SDK/platforms" "$SDK/build-tools" 2>/dev/null || true
log "全部完成"
