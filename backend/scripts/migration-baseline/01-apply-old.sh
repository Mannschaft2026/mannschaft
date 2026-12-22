#!/usr/bin/env bash
# 旧 migration（V 全部 + R__）を fresh な MySQL に Flyway で全適用する。所要秒を $OUT_DIR/time-old.txt に記録。
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
mkdir -p "$OUT_DIR"
start_mysql "$OLD_CT"
log "flyway migrate (old, all V + R__) from $MIG_DIR"
t0=$(date +%s)
flyway_migrate "$OLD_CT" "$MIG_DIR" 2>&1 | tee "$OUT_DIR/flyway-old.log" | tail -n 15
t1=$(date +%s)
echo $((t1 - t0)) > "$OUT_DIR/time-old.txt"
log "old apply done in $(fmt_sec $((t1 - t0)))  (container: $OLD_CT)"
