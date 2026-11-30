#!/usr/bin/env bash
# 编译离线回放工具（JVM）。需要 kotlinc 与 org.json 的 jar。
# 用法：JSON_JAR=/path/json.jar KOTLINC=/path/kotlinc tools/replay/build.sh
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
SRC=$ROOT/app/src/main/java/com/busnotice/commute
OUT=${OUT:-$ROOT/build/replay}
mkdir -p "$OUT/gen"
# MetroCells.kt 中与 Android 存储相关的部分不参与回放，只取纯逻辑部分
sed -n '1,/^\/\*\* 本机存取/p' "$SRC/MetroCells.kt" | sed '$d' | grep -v '^import android\.' > "$OUT/gen/MetroCellsPure.kt"
"${KOTLINC:-kotlinc}" -nowarn -cp "$JSON_JAR" -d "$OUT/replay.jar" \
  "$SRC/AccMotion.kt" "$OUT/gen/MetroCellsPure.kt" "$SRC"/engine/*.kt "$ROOT/tools/replay/Replay.kt" "$ROOT/tools/replay/Score.kt"
echo "$OUT/replay.jar"
