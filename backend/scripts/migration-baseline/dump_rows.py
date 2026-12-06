#!/usr/bin/env python3
"""全表の行を主キー順で表ごとのファイルに出力し、行数一覧も出す（同値性検証用）。

使い方: python3 -I dump_rows.py <container> <db> <password> <out_dir> <rowcounts_file>

- 行を持つ表のみファイル化（空表は rowcounts のみ）。flyway_schema_history は除外。
- DEFAULT CURRENT_TIMESTAMP / ON UPDATE を持つ列は実行時刻依存のため `<masked>` に置換する。
- 主キー無し表は全列で並べ替える。
"""
import subprocess
import sys
from pathlib import Path

ct, db, pw, out_dir, counts_file = sys.argv[1:6]


def q(sql: str) -> str:
    r = subprocess.run(
        ["docker", "exec", "-i", ct, "mysql", "-uroot", f"-p{pw}", "--default-character-set=utf8mb4",
         "-N", "-B", "--raw", db, "-e", sql],
        capture_output=True, text=True, check=True)
    return r.stdout


tables = [t for t in q(
    f"SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='{db}' AND TABLE_TYPE='BASE TABLE' "
    f"AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME").split()]

cols_raw = q(
    f"SELECT TABLE_NAME, COLUMN_NAME, COLUMN_KEY, COALESCE(COLUMN_DEFAULT,''), EXTRA, DATA_TYPE "
    f"FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='{db}' ORDER BY TABLE_NAME, ORDINAL_POSITION")
cols: dict[str, list[tuple]] = {}
for line in cols_raw.splitlines():
    t, c, key, default, extra, gen = (line.split("\t") + [""] * 6)[:6]  # gen = DATA_TYPE
    cols.setdefault(t, []).append((c, key, default, extra, gen))

Path(out_dir).mkdir(parents=True, exist_ok=True)
counts = []
# 行数を 1 クエリで
union = " UNION ALL ".join(f"SELECT '{t}', COUNT(*) FROM `{t}`" for t in tables)
cnt = dict(l.split("\t") for l in q(union).splitlines())
for t in tables:
    counts.append(f"{t}\t{cnt[t]}")
    if cnt[t] == "0":
        continue
    sel, pk, allc = [], [], []
    for c, key, default, extra, gen in cols[t]:
        lc = (default + " " + extra).lower()
        masked = "current_timestamp" in lc or "on update" in lc
        if masked:
            sel.append("'<masked>'")
        elif gen in ("binary", "varbinary", "blob", "tinyblob", "mediumblob", "longblob", "bit", "geometry"):
            sel.append(f"HEX(`{c}`)")   # 非 UTF-8 バイト列は 16 進で比較
        else:
            sel.append(f"`{c}`")
        allc.append(f"`{c}`")
        if key == "PRI":
            pk.append(f"`{c}`")
    order = ", ".join(pk or allc)
    body = q(f"SELECT {', '.join(sel)} FROM `{t}` ORDER BY {order}")
    Path(out_dir, f"{t}.tsv").write_text(body, encoding="utf-8")
Path(counts_file).write_text("\n".join(counts) + "\n", encoding="utf-8")
