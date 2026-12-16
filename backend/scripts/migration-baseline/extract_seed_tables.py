#!/usr/bin/env python3
"""migration 内で INSERT / REPLACE される表名を抽出する（seed 対象表の判定）。

使い方: python3 -I extract_seed_tables.py <migration_dir>   → 標準出力に表名（昇順・1行1表）

- 対象は Flyway が適用するファイル（V*__*.sql / R__*.sql。rollback/ 配下の単一アンダースコア名は除外）。
- コメントを除去した上で `INSERT|REPLACE [修飾子] [INTO] tbl` を拾う。文字列リテラル内（PREPARE 用の動的 SQL）も
  拾う（過剰検出は「最終 DB に存在しない/空の表」として後段で無害化される。見逃しは generate 側の
  「非空表チェック」が検出する）。
"""
import re
import sys
from pathlib import Path

MIG_NAME = re.compile(r'^(V[0-9][0-9A-Za-z._]*?__|R__).+\.sql$')
BLOCK_COMMENT = re.compile(r'/\*(?!!).*?\*/', re.S)
LINE_COMMENT = re.compile(r'(^|\s)(--[ \t].*|--$|#.*)$', re.M)
STMT = re.compile(
    r'\b(?:INSERT|REPLACE)\s+(?:(?:LOW_PRIORITY|DELAYED|HIGH_PRIORITY|IGNORE)\s+)*(?:INTO\s+)?'
    r'(?:`?\w+`?\.)?`?(\w+)`?',
    re.I,
)
STOP = {'select', 'values', 'value', 'set'}  # INSERT ... SELECT / REPLACE() 関数呼び出しの誤検出避け


def main() -> int:
    root = Path(sys.argv[1])
    tables: set[str] = set()
    for f in sorted(root.rglob('*.sql')):
        if not MIG_NAME.match(f.name):
            continue
        text = f.read_text(encoding='utf-8', errors='replace')
        text = BLOCK_COMMENT.sub(' ', text)
        text = LINE_COMMENT.sub(' ', text)
        for m in STMT.finditer(text):
            name = m.group(1)
            if name.lower() in STOP:
                continue
            tables.add(name)
    for t in sorted(tables):
        print(t)
    return 0


if __name__ == '__main__':
    sys.exit(main())
