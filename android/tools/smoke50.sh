#!/usr/bin/env bash
# A01 / PoC-01 烟测：50 张间隔 still（默认 12s 一张，约 10 分钟）
# 中途注入：前后台切换（第 20 张后）、旋转（第 35 张后）。
# 每张后校验 index 行数是否 +1；未增加则用另一方向的坐标重试一次。
set -uo pipefail
source "$(dirname "$0")/env.sh"
require_single_device || exit 1

PKG=com.dafeiyu.photodirector
OUT="$OUT_ROOT/a01_smoke50"
mkdir -p "$OUT"
LOG="$OUT/logcat_smoke.txt"
INTERVAL="${INTERVAL:-12}"
SHOTS="${SHOTS:-50}"

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }

dump_bounds() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb exec-out cat /sdcard/ui.xml 2>/dev/null \
    | sed 's/></>\n</g' | grep 'photodirector:id/btn_capture' \
    | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1
}

center_of() {
  local nums x1 y1 x2 y2
  nums=$(echo "$1" | grep -oE '[0-9]+')
  x1=$(echo "$nums" | sed -n 1p); y1=$(echo "$nums" | sed -n 2p)
  x2=$(echo "$nums" | sed -n 3p); y2=$(echo "$nums" | sed -n 4p)
  if [ -z "$x1" ] || [ -z "$y1" ] || [ -z "$x2" ] || [ -z "$y2" ]; then
    echo ""
  else
    echo "$(( (x1 + x2) / 2 )) $(( (y1 + y2) / 2 ))"
  fi
}

tap_point() {
  local b pt
  b=$(dump_bounds)
  pt=$(center_of "$b")
  if [ -n "$pt" ]; then echo "$pt"; else echo "930 2660"; fi
}

count_saved() {
  adb shell run-as "$PKG" wc -l files/captures/index.jsonl 2>/dev/null | grep -oE '^[0-9]+' || echo 0
}

foreground() {
  adb shell am start -n "$PKG/.MainActivity" >/dev/null 2>&1
}

# 0) 准备
adb shell svc power stayon true >/dev/null 2>&1
adb shell settings put system accelerometer_rotation 0 >/dev/null 2>&1
adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1
foreground
sleep 5
log "开始：目标 $SHOTS 张，间隔 ${INTERVAL}s，输出 $OUT"
adb logcat -c
adb logcat -v time > "$LOG" 2>/dev/null &
LOGCAT_PID=$!
trap 'kill $LOGCAT_PID 2>/dev/null' EXIT

START=$(date +%s)
FAIL=0

for i in $(seq 1 "$SHOTS"); do
  if ! adb shell dumpsys activity activities 2>/dev/null | grep -q "topResumedActivity.*photodirector"; then
    log "  第 $i 张前不在前台，重新拉起"
    foreground
    sleep 5
  fi

  read -r X Y <<< "$(tap_point)"
  BEFORE=$(count_saved)
  adb shell input tap "$X" "$Y"
  # 只等终态，不因 timeout 再点：第二次点击可能产生第二次物理曝光
  for _ in 1 2 3 4 5; do
    sleep 2
    AFTER=$(count_saved)
    [ "$AFTER" -gt "$BEFORE" ] && break
  done

  if [ "$AFTER" -le "$BEFORE" ]; then
    log "  第 $i 张未落盘（tap $X,$Y），停止并保留失败日志，不再重点"
    FAIL=1
    break
  fi

  if [ $((i % 10)) -eq 0 ] || [ "$AFTER" -le "$BEFORE" ]; then
    log "  进度 $i/$SHOTS，已落盘 $(count_saved) 张（本次 tap $X,$Y）"
  fi

  if [ "$i" -eq 20 ]; then
    log "注入：Home -> 返回（前后台恢复）"
    adb shell input keyevent KEYCODE_HOME
    sleep 3
    foreground
    sleep 6
  fi

  if [ "$i" -eq 35 ]; then
    log "注入：旋转到竖屏"
    adb shell settings put system user_rotation 0
    sleep 6
  fi

  # 补足间隔（上面已用约 6s）
  REM=$(( INTERVAL - 6 ))
  [ "$REM" -gt 0 ] && sleep "$REM"
done

sleep 3
END=$(date +%s)
DUR=$((END - START))
log "采集结束：耗时 ${DUR}s，落盘 $(count_saved) 张"

adb exec-out run-as "$PKG" cat files/captures/index.jsonl > "$OUT/index.jsonl" 2>/dev/null
adb shell run-as "$PKG" ls -l files/captures > "$OUT/files_list.txt" 2>/dev/null
adb shell run-as "$PKG" cat files/capability/latest.json > "$OUT/capability.json" 2>/dev/null
sleep 2
kill "$LOGCAT_PID" 2>/dev/null
log "证据已导出到 $OUT，耗时 ${DUR}s"
exit "$FAIL"
