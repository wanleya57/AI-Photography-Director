#!/usr/bin/env bash
# 安装到已连接手机并启动。用法：bash tools/install_debug.sh
set -euo pipefail
source "$(dirname "$0")/env.sh"

APK="$PROJECT/app/build/outputs/apk/debug/app-debug.apk"
if [ ! -f "$APK" ]; then
  echo "APK 不存在，先运行 tools/build_debug.sh"
  exit 1
fi

adb start-server >/dev/null 2>&1 || true
DEVICES="$(adb devices | awk 'NR>1 && $2=="device" {print $1}')"
if [ -z "$DEVICES" ]; then
  echo "没有已授权的设备。请插 USB、开“开发者选项 → USB 调试”，然后在手机上点“允许”。"
  adb devices
  exit 1
fi
echo "设备：$DEVICES"
adb install -r "$APK"
adb shell am start -n com.dafeiyu.photodirector/.MainActivity
echo
echo "查看日志： adb logcat -s Camera2 CaptureController AndroidRuntime"
