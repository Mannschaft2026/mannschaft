#!/usr/bin/env bash
# ベースライン（$OUT_DIR/$BASELINE_FILE_NAME）+ R__ を fresh な MySQL に Flyway で適用する。
# 所要秒を $OUT_DIR/time-new.txt に記録。db/migration 自体は変更せず、一時ディレクトリで再現する。
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
SRC="$OUT_DIR/$BASELINE_FILE_NAME"
[ -s "$SRC" ] || { echo "baseline not found: $SRC (先に 02-generate-baseline.sh)" >&2; exit 1; }

LOC="$OUT_DIR/new-locations"
rm -rf "$LOC"; mkdir -p "$LOC"
cp "$SRC" "$LOC/"
cp "$MIG_DIR"/R__*.sql "$LOC/"      # R__ は存続（凍結後の db/migration を模す）

start_mysql "$NEW_CT"
log "flyway migrate (baseline + R__)"
t0=$(date +%s)
flyway_migrate "$NEW_CT" "$LOC" 2>&1 | tee "$OUT_DIR/flyway-new.log" | tail -n 15
t1=$(date +%s)
echo $((t1 - t0)) > "$OUT_DIR/time-new.txt"
log "baseline apply done in $(fmt_sec $((t1 - t0)))  (container: $NEW_CT)"
