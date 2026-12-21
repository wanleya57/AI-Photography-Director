#!/usr/bin/env bash
# A02 / PoC-01 的 AR 子集：SharedCamera 下 50 张间隔 still（默认 12s，约 10 分钟）
#
# 安全约束（防止误触其它 App）：
# - 每次点击前必须确认当前焦点是本 App 的 ArProbeActivity；否则先重进 AR，绝不在别的界面盲点；
# - 不保留任何“兜底坐标”（上一版正是它点到了桌面/微信）。
set -uo pipefail
source "$(dirname "$0")/env.sh"
require_single_device || exit 1

PKG=com.dafeiyu.photodirector
AR_ACT="$PKG/.ar.ArProbeActivity"
OUT="$OUT_ROOT/a02_ar_smoke50"
mkdir -p "$OUT"
LOG="$OUT/logcat_ar_smoke.txt"
INTERVAL="${INTERVAL:-12}"
SHOTS="${SHOTS:-50}"

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }

focus() {
  adb shell dumpsys window 2>/dev/null | grep -m1 mCurrentFocus | sed -E 's/.*mCurrentFocus=Window\{[^ ]+ [^ ]+ ([^}]+)\}.*/\1/'
}

in_ar() {
  focus | grep -q "ArProbeActivity"
}

count() {
  adb shell run-as "$PKG" wc -l files/captures/index.jsonl 2>/dev/null | grep -oE '^[0-9]+' || echo 0
}

wait_tracking() {
  local old="$1" i epoch
  for i in 1 2 3 4 5 6 7 8 9 10; do
    epoch=$(adb exec-out run-as "$PKG" cat files/ar_diag.txt 2>/dev/null | grep -m1 '^run_epoch=' | cut -d= -f2)
    if [ -n "$epoch" ] && [ "$epoch" != "$old" ] && \
       adb exec-out run-as "$PKG" cat files/ar_diag.txt 2>/dev/null | grep -q "tracking=TRACKING"; then
      return 0
    fi
    sleep 2
  done
  return 1
}

epoch_now() {
  adb exec-out run-as "$PKG" cat files/ar_diag.txt 2>/dev/null | grep -m1 '^run_epoch=' | cut -d= -f2
}

enter_ar() {
  local i old
  for i in 1 2 3; do
    old=$(epoch_now)
    adb shell am start -W -n "$AR_ACT" >/dev/null 2>&1
    sleep 5
    if in_ar; then
      wait_tracking "$old" && return 0
    fi
    log "  重进 AR 失败（第 $i 次），当前焦点：$(focus)"
    sleep 2
  done
  return 1
}

adb shell svc power stayon true >/dev/null 2>&1
adb shell settings put system screen_off_timeout 1800000 >/dev/null 2>&1
adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1

if ! enter_ar; then
  log "无法进入 AR 探针，终止（不进行任何盲点）"
  exit 1
fi

START=$(count)
log "开始：已有 $START 条，目标 +$SHOTS，间隔 ${INTERVAL}s"

adb logcat -c
adb logcat -v time > "$LOG" 2>/dev/null &
LOGCAT_PID=$!
trap 'kill $LOGCAT_PID 2>/dev/null' EXIT

FAIL=0
for i in $(seq 1 "$SHOTS"); do
  if ! in_ar; then
    log "  第 $i 张前焦点不是 AR：$(focus)，尝试重进"
    if ! enter_ar; then
      log "  重进失败，停止测试"
      FAIL=1
      break
    fi
  fi

  BEFORE=$(count)
  adb shell input tap 700 1180
  # 只等终态，不再第二次点击：重复点击会造成第二次物理曝光
  for _ in 1 2 3 4 5; do
    sleep 2
    AFTER=$(count)
    [ "$AFTER" -gt "$BEFORE" ] && break
  done

  if [ "$AFTER" -le "$BEFORE" ]; then
    log "  第 $i 张未落盘（焦点：$(focus)），停止以避免误操作/重复曝光"
    FAIL=1
    break
  fi

  if [ $((i % 10)) -eq 0 ]; then
    log "  进度 $i/$SHOTS，总条数 $(count)"
  fi

  if [ "$i" -eq 20 ]; then
    log "注入：Home -> 回 App -> 重进 AR"
    adb shell input keyevent KEYCODE_HOME
    sleep 3
    if ! enter_ar; then
      log "  重进 AR 失败，停止测试"
      FAIL=1
      break
    fi
  fi

  REM=$(( INTERVAL - 6 ))
  [ "$REM" -gt 0 ] && sleep "$REM"
done

sleep 2
END=$(count)
log "结束：start=$START end=$END added=$((END - START)) fail=$FAIL"

adb exec-out run-as "$PKG" cat files/captures/index.jsonl > "$OUT/index.jsonl" 2>/dev/null
adb exec-out run-as "$PKG" cat files/ar_diag.txt > "$OUT/ar_diag.txt" 2>/dev/null
adb exec-out screencap -p > "$OUT/ar_final.png" 2>/dev/null
kill "$LOGCAT_PID" 2>/dev/null
log "证据：$OUT"
exit "$FAIL"
