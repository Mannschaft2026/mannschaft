#!/usr/bin/env bash
# ベースライン生成 → 適用 → 同値性検証を通しで実行する（Docker 必須。約 5 分）。
# 使い方: backend/scripts/migration-baseline/run-all.sh [--keep]   （--keep: 終了後も検証用コンテナを残す）
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
KEEP=0; [ "${1:-}" = "--keep" ] && KEEP=1
cleanup() { [ "$KEEP" = 1 ] || { stop_mysql "$OLD_CT"; stop_mysql "$NEW_CT"; docker network rm "$NET" >/dev/null 2>&1 || true; }; }
trap cleanup EXIT

"$SCRIPT_DIR/01-apply-old.sh"
"$SCRIPT_DIR/02-generate-baseline.sh"
"$SCRIPT_DIR/03-apply-baseline.sh"
rc=0
"$SCRIPT_DIR/04-verify-equivalence.sh" || rc=$?

OUT="$OUT_DIR/$BASELINE_FILE_NAME"
{
  echo "旧 全適用:           $(fmt_sec "$(cat "$OUT_DIR/time-old.txt")")"
  echo "ベースライン+R__ 適用: $(fmt_sec "$(cat "$OUT_DIR/time-new.txt")")"
  echo "ベースライン:         $(wc -l < "$OUT") 行 / $(du -h "$OUT" | cut -f1) ($OUT)"
  echo "seed 表:             $(wc -l < "$OUT_DIR/seed-tables.txt")"
  echo "同値性:              $([ $rc -eq 0 ] && echo '差分 0' || echo '差分あり')"
} | tee "$OUT_DIR/summary.txt" >&2
exit $rc
