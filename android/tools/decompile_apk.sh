#!/usr/bin/env bash
# 把 APK 反编译成可读的 Java（近似）代码。用法：
#   bash tools/decompile_apk.sh [apk路径] [输出目录]
set -euo pipefail
source "$(dirname "$0")/env.sh"

APK="${1:-$ROOT/04_端侧实现/out/app-debug-a02-runtime.apk}"
OUT_DIR="${2:-$ROOT/04_端侧实现/out/decompiled}"

# jadx 默认写 C:\Users\<name>\AppData\Roaming，本机不可写，改到工作区
export JADX_CONFIG_DIR="$ROOT/.toolchain/jadx-config"
export JADX_CACHE_DIR="$ROOT/.toolchain/jadx-cache"
mkdir -p "$JADX_CONFIG_DIR" "$JADX_CACHE_DIR"

JADX="$ROOT/.toolchain/jadx-run/build/install/jadx-run/bin/jadx-run"
if [ ! -x "$JADX" ]; then
  echo "jadx 未安装：先运行 .toolchain/jadx-run 下的 gradle installDist"
  exit 1
fi

rm -rf "$OUT_DIR"
"$JADX" -d "$OUT_DIR" --no-res --no-imports "$APK"
echo
echo "输出：$OUT_DIR"
echo "本工程代码：$OUT_DIR/sources/com/dafeiyu/photodirector"
