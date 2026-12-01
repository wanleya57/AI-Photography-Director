#!/usr/bin/env bash
# 编译 debug APK。用法：bash tools/build_debug.sh [额外的 gradle 参数]
set -euo pipefail
source "$(dirname "$0")/env.sh"

cd "$PROJECT"
"$GRADLE_BIN" :app:assembleDebug --console=plain "$@"

APK="$PROJECT/app/build/outputs/apk/debug/app-debug.apk"
if [ -f "$APK" ]; then
  echo
  echo "APK: $APK"
  ls -lh "$APK"
  AAPT2="$ANDROID_HOME/build-tools/35.0.0/aapt2"
  [ -x "$AAPT2" ] || AAPT2="$ANDROID_HOME/build-tools/35.0.0/aapt2.exe"
  [ -x "$AAPT2" ] && "$AAPT2" dump badging "$APK" 2>/dev/null | head -6 || true
fi
