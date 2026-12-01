#!/usr/bin/env bash
# A02 长时间运行观测：10 分钟，每分钟记录温度/内存/AR 统计
set -uo pipefail
source "$(dirname "$0")/env.sh"
require_single_device || exit 1

PKG=com.dafeiyu.photodirector
OUT="$OUT_ROOT/a02_longrun"
mkdir -p "$OUT"
SAMPLES="$OUT/samples.txt"
: > "$SAMPLES"
START_MS=$(date +%s)

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }

adb shell svc power stayon true >/dev/null 2>&1
adb shell settings put system screen_off_timeout 1800000 >/dev/null 2>&1

log "开始 10 分钟观测（AR 保持前台）"
adb logcat -c

for i in $(seq 0 10); do
  TS=$(date +%H:%M:%S)
  ELAPSED=$(( $(date +%s) - START_MS ))
  BATT=$(adb shell dumpsys battery 2>/dev/null | grep -E "level:|temperature:" | tr '\n' ' ' | tr -s ' ')
  MEM=$(adb shell dumpsys meminfo "$PKG" 2>/dev/null | grep -E "TOTAL PSS|TOTAL:" | head -1 | tr -s ' ')
  THERM=$(adb shell dumpsys thermalservice 2>/dev/null | grep -m1 "Thermal Status" | tr -s ' ')
  DIAG=$(adb exec-out run-as "$PKG" cat files/ar_diag.txt 2>/dev/null | grep -E "tracking=|frames=|images=" | tr '\n' ' ' | tr -s ' ')
  echo "$TS elapsed=${ELAPSED}s | $BATT| $MEM | $THERM | $DIAG" >> "$SAMPLES"
  log "sample $i: elapsed=${ELAPSED}s $BATT"
  [ "$i" -lt 10 ] && sleep 60
done

TOTAL=$(( $(date +%s) - START_MS ))
echo "total_seconds=$TOTAL" >> "$SAMPLES"
if [ "$TOTAL" -lt 600 ]; then
  log "长跑实际仅 ${TOTAL}s（<600s），判失败"
  exit 1
fi

adb logcat -d 2>/dev/null | grep -aE "FATAL EXCEPTION|CAMERA_ERROR|ImageReader.*fail|BufferQueue.*abandon" > "$OUT/errors.txt"
adb exec-out run-as "$PKG" cat files/ar_diag.txt > "$OUT/final_diag.txt" 2>/dev/null
adb exec-out screencap -p > "$OUT/final.png" 2>/dev/null
log "完成：$OUT"
