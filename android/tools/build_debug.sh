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
  "$ANDROID_HOME/build-tools/35.0.0/aapt2.exe" dump badging "$APK" 2>/dev/null | head -6 || true
fi
