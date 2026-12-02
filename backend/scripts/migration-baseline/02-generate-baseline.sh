#!/usr/bin/env bash
# 旧 全適用済み DB（01-apply-old.sh で作った $OLD_CT）からベースライン SQL を生成する。
#   出力: $OUT_DIR/$BASELINE_FILE_NAME（db/migration の外。コミットしない）
#   seed 表 = 「migration 内で INSERT/REPLACE される表」∩「最終 DB に存在」− 一時表・履歴表
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
mkdir -p "$OUT_DIR"
BASE_SHA="${BASE_SHA:-$(git -C "$BACKEND_DIR" rev-parse HEAD 2>/dev/null || echo unknown)}"
OUT="$OUT_DIR/$BASELINE_FILE_NAME"
DUMP_COMMON=(--no-tablespaces --set-gtid-purged=OFF --skip-comments --default-character-set=utf8mb4)

# 1) seed 対象表の判定
python3 -I "$SCRIPT_DIR/extract_seed_tables.py" "$MIG_DIR" > "$OUT_DIR/seed-candidates.txt"
mysql_cli "$OLD_CT" -N -B -e "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='$DB_NAME' AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_NAME" > "$OUT_DIR/existing-tables.txt"
grep -x -F -f "$OUT_DIR/seed-candidates.txt" "$OUT_DIR/existing-tables.txt" | grep -v -E "$SEED_EXCLUDE_REGEX" > "$OUT_DIR/seed-tables.txt" || true
log "seed tables: $(wc -l < "$OUT_DIR/seed-tables.txt") (candidates $(wc -l < "$OUT_DIR/seed-candidates.txt"))"

# 2) 安全網: seed 対象外なのに行が残っている表があれば失敗（動的 SQL 等での見逃し検出）
python3 -I - "$OUT_DIR" "$OLD_CT" "$DB_NAME" "$DB_PASSWORD" "$SEED_EXCLUDE_REGEX" <<'PY'
import re, subprocess, sys
out, ct, db, pw, excl = sys.argv[1:6]
seed = set(open(f"{out}/seed-tables.txt").read().split())
tables = open(f"{out}/existing-tables.txt").read().split()
def q(sql):
    return subprocess.run(["docker","exec","-i",ct,"mysql","-uroot",f"-p{pw}","-N","-B",db,"-e",sql],
                          capture_output=True,text=True,check=True).stdout
sql = " UNION ALL ".join(f"SELECT '{t}', EXISTS(SELECT 1 FROM `{t}`)" for t in tables)
bad = [l.split("\t")[0] for l in q(sql).splitlines() if l.endswith("\t1")]
bad = [t for t in bad if t not in seed and not re.match(excl, t)]
if bad:
    print("ERROR: seed 対象外だが行を持つ表:", ", ".join(bad), file=sys.stderr)
    sys.exit(1)
PY

# 3) スキーマ（DEFINER・AUTO_INCREMENT 値を除去）
log "mysqldump schema"
docker exec "$OLD_CT" mysqldump -uroot -p"$DB_PASSWORD" "${DUMP_COMMON[@]}" \
  --no-data --routines --triggers --events --skip-add-drop-table "$DB_NAME" 2>/dev/null \
  | sed -E \
      -e 's/ AUTO_INCREMENT=[0-9]+//' \
      -e 's/DEFINER=`[^`]*`@`[^`]*`//g' \
  > "$OUT_DIR/schema.sql"
# flyway_schema_history は dump に含まれるため除去（CREATE TABLE ブロック単位）
python3 -I - "$OUT_DIR/schema.sql" <<'PY'
import re, sys
p = sys.argv[1]
s = open(p, encoding="utf-8").read()
s = re.sub(r"--[^\n]*\n", "", s)
s = re.sub(r"CREATE TABLE `flyway_schema_history` \(.*?\n\) [^\n]*;\n", "", s, flags=re.S)
s = re.sub(r"DROP TABLE IF EXISTS `flyway_schema_history`;\n", "", s)
open(p, "w", encoding="utf-8").write(s)
PY

# 4) seed（主キー順・1行1 INSERT・列名付き）
log "mysqldump seed"
if [ -s "$OUT_DIR/seed-tables.txt" ]; then
  # shellcheck disable=SC2046
  docker exec "$OLD_CT" mysqldump -uroot -p"$DB_PASSWORD" "${DUMP_COMMON[@]}" \
    --no-create-info --skip-triggers --skip-add-locks --skip-disable-keys --skip-extended-insert \
    --complete-insert --hex-blob --order-by-primary "$DB_NAME" $(tr '\n' ' ' < "$OUT_DIR/seed-tables.txt") 2>/dev/null \
    > "$OUT_DIR/seed.sql"
else
  : > "$OUT_DIR/seed.sql"
fi

# 5) 結合
{
  echo "-- ベースライン（生成物。手編集禁止）。生成: backend/scripts/migration-baseline/"
  echo "-- 基準 SHA: $BASE_SHA / Flyway: $FLYWAY_IMAGE / MySQL: $MYSQL_IMAGE"
  echo "-- 旧 migration $(ls "$MIG_DIR" | grep -c -E '^V') 本の全適用結果（スキーマ + seed 表 $(wc -l < "$OUT_DIR/seed-tables.txt") 表）。R__ は別ファイルで存続。"
  echo "SET NAMES utf8mb4;"
  echo "SET FOREIGN_KEY_CHECKS = 0;"
  cat "$OUT_DIR/schema.sql"
  echo
  echo "-- ===== seed ====="
  cat "$OUT_DIR/seed.sql"
  echo
  echo "SET FOREIGN_KEY_CHECKS = 1;"
} > "$OUT"
log "baseline: $OUT ($(wc -l < "$OUT") lines, $(du -h "$OUT" | cut -f1))"

# 6) マニフェスト（この B に含めた V の一覧 = 版 ≤ BASELINE_VERSION の V）。
#    番人 FlywayBaselineVersionGuardTest が「版 ≤ B なのにマニフェストに無い V」（後から入った V）を拒否するために使う。
#    scripts/migration-baseline/manifests/ へ B と一緒にコミットする（README「再生成手順」）。
MANIFEST="$OUT_DIR/${BASELINE_FILE_NAME%__baseline.sql}__baseline.v-files.txt"
python3 -I - "$MIG_DIR" "$BASELINE_VERSION" > "$MANIFEST" <<'PY'
import os, re, sys
mig, base = sys.argv[1], sys.argv[2]
key = lambda v: [int(x) for x in v.split(".")]
names = [n for n in os.listdir(mig) if re.match(r"^V[0-9.]+__.*\.sql$", n)]
for n in sorted(names):
    if key(re.match(r"^V([0-9.]+)__", n).group(1)) <= key(base):
        print(n)
PY
log "manifest: $MANIFEST ($(wc -l < "$MANIFEST") V files)"
