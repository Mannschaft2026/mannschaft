#!/usr/bin/env bash
# 旧 全適用 DB（$OLD_CT）とベースライン+R__ 適用 DB（$NEW_CT）の同値性を検証する。差分 0 なら exit 0、あれば一覧を出して exit 1。
#   1) information_schema 正規化ダンプ（infoschema.sql）
#   2) SHOW CREATE 相当（mysqldump --no-data --routines --triggers --events、AUTO_INCREMENT/DEFINER 正規化）
#   3) seed 表の全行（主キー順。DEFAULT CURRENT_TIMESTAMP / ON UPDATE の時刻列だけは実行時刻依存のためマスク）
#   4) 全表の行数（seed 外の表が空であること）
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
D="$OUT_DIR/verify"
rm -rf "$D"; mkdir -p "$D"
rc=0

dump_schema() { # $1=container $2=outfile
  docker exec "$1" mysqldump -uroot -p"$DB_PASSWORD" --no-tablespaces --set-gtid-purged=OFF --skip-comments \
    --no-data --routines --triggers --events --skip-add-drop-table "$DB_NAME" 2>/dev/null \
    | sed -E -e 's/ AUTO_INCREMENT=[0-9]+//' -e 's/DEFINER=`[^`]*`@`[^`]*`//g' \
    | python3 -I -c '
import re,sys
s=sys.stdin.read()
s=re.sub(r"CREATE TABLE `flyway_schema_history` \(.*?\n\) [^\n]*;\n","",s,flags=re.S)
s=re.sub(r"DROP TABLE IF EXISTS `flyway_schema_history`;\n","",s)
sys.stdout.write(s)' > "$2"
}

report() { # $1=label $2=old $3=new
  if diff -u "$2" "$3" > "$D/$1.diff"; then
    log "OK   $1"
  else
    log "DIFF $1 ($(grep -c -E '^[-+][^-+]' "$D/$1.diff") 行差分) -> $D/$1.diff"
    rc=1
  fi
}

for ct in "$OLD_CT" "$NEW_CT"; do
  tag=old; [ "$ct" = "$NEW_CT" ] && tag=new
  mysql_cli "$ct" -N -B --raw "$DB_NAME" < "$SCRIPT_DIR/infoschema.sql" > "$D/infoschema.$tag.txt"
  dump_schema "$ct" "$D/showcreate.$tag.sql"
  python3 -I "$SCRIPT_DIR/dump_rows.py" "$ct" "$DB_NAME" "$DB_PASSWORD" "$D/rows.$tag" "$D/rowcounts.$tag.txt"
done

report infoschema "$D/infoschema.old.txt" "$D/infoschema.new.txt"
report showcreate "$D/showcreate.old.sql" "$D/showcreate.new.sql"
report rowcounts "$D/rowcounts.old.txt" "$D/rowcounts.new.txt"
if diff -ru "$D/rows.old" "$D/rows.new" > "$D/rows.diff"; then
  log "OK   seed rows ($(ls "$D/rows.old" | wc -l) 表)"
else
  log "DIFF seed rows -> $D/rows.diff"; grep -E '^diff ' "$D/rows.diff" | sed 's/^/       /' >&2; rc=1
fi

if [ $rc -eq 0 ]; then log "同値性検証: 差分 0（成功）"; else log "同値性検証: 差分あり（$D 参照）"; fi
exit $rc
