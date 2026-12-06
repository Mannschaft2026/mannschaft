#!/usr/bin/env python3
"""範囲外の SKIP_WHEN_DISABLED な背景処理に閉鎖キーを一括追記する（戦役 CMP-261201-2347・陣 A2）。

使い方（リポジトリルートで）:
    python3 docs/features/early_release/scripts/apply_background_closure_key.py          # 追記する
    python3 docs/features/early_release/scripts/apply_background_closure_key.py --check  # 追記漏れを列挙するだけ（書き換えない）

- 範囲は docs/features/early_release/scope-in.txt を正本として読む（読み方は apply_closure_annotation.py と共用）。
  載っていないトップレベルパッケージのファイルはすべて範囲外として扱う。
- 範囲外ファイルの @BackgroundFeaturePolicy(mode = ...SKIP_WHEN_DISABLED, gateKeys = ...) の gateKeys 末尾に
  "FEATURE_EXTENDED_SCOPE_ENABLED" を追記する（`gateKeys = "X"` は `gateKeys = {"X", "FEATURE_EXTENDED_SCOPE_ENABLED"}` に、
  `gateKeys = {...}` は配列の末尾に足す）。SKIP は gateKeys の AND 評価なので、閉鎖キーが無効なら機能別キーに関わらず止まる。
- ALWAYS（gateKeys 禁止）と DROP_WHEN_DISABLED（リスナー。範囲内→範囲外の消去・匿名化・整合が大半のため陣 A2 では触らない）は対象外。
- 冪等。既に閉鎖キーを含む注釈は触れない。番人は EarlyReleaseBackgroundClosureGuardTest (a)。

標準ライブラリのみ。
"""
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from apply_closure_annotation import APP, mask_comments, read_scope_in  # noqa: E402

CLOSURE_KEY = "FEATURE_EXTENDED_SCOPE_ENABLED"

POLICY = re.compile(r'@(?:[\w.]+\.)?BackgroundFeaturePolicy\s*\(')
SKIP_MODE = re.compile(r'\bmode\s*=\s*(?:[\w.]+\.)?SKIP_WHEN_DISABLED\b')
GATE_KEYS = re.compile(r'\bgateKeys\s*=\s*(\{[^}]*\}|"[^"]*")', re.S)


def annotation_span(masked, start):
    """注釈 '@...(' の開き括弧から対応する閉じ括弧までの終端位置を返す（文字列リテラル内の括弧は数えない）。"""
    i = masked.index("(", start)
    depth, n = 0, len(masked)
    while i < n:
        c = masked[i]
        if c == '"':
            j = i + 1
            while j < n and masked[j] != '"':
                j += 2 if masked[j] == '\\' else 1
            i = j + 1
            continue
        if c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
            if depth == 0:
                return i + 1
        i += 1
    raise ValueError("注釈の括弧が閉じていない")


def apply(text):
    """閉鎖キーを追記した本文と追記件数を返す。"""
    masked = mask_comments(text)
    edits = []
    for m in POLICY.finditer(masked):
        end = annotation_span(masked, m.start())
        body = masked[m.start():end]
        if not SKIP_MODE.search(body):
            continue
        keys = GATE_KEYS.search(body)
        if keys is None:
            raise ValueError("SKIP_WHEN_DISABLED に gateKeys が無い（番人違反）: " + body)
        value = keys.group(1)
        if f'"{CLOSURE_KEY}"' in value:
            continue
        if value.startswith("{"):
            new_value = "{" + value[1:-1].rstrip() + f', "{CLOSURE_KEY}"' + "}"
        else:
            new_value = "{" + value + f', "{CLOSURE_KEY}"' + "}"
        start, stop = m.start() + keys.start(1), m.start() + keys.end(1)
        edits.append((start, stop, new_value))
    for start, stop, new_value in reversed(edits):
        text = text[:start] + new_value + text[stop:]
    return text, len(edits)


def main(argv):
    check_only = "--check" in argv
    packages, exceptions = read_scope_in()
    changed, total = [], 0
    for dp, _, fs in os.walk(APP):
        for name in sorted(fs):
            if not name.endswith(".java"):
                continue
            path = os.path.join(dp, name)
            rel = os.path.relpath(path, APP).replace(os.sep, "/")
            top = rel.split("/", 1)[0] if "/" in rel else ""
            if top in packages or rel in exceptions:
                continue
            with open(path, encoding="utf-8") as f:
                text = f.read()
            if "SKIP_WHEN_DISABLED" not in text:
                continue
            new_text, count = apply(text)
            if count == 0:
                continue
            changed.append(f"{rel} ({count})")
            total += count
            if not check_only:
                with open(path, "w", encoding="utf-8", newline="") as f:
                    f.write(new_text)
    for line in sorted(changed):
        print(("追記漏れ: " if check_only else "追記: ") + line)
    print(f"{'追記漏れ' if check_only else '追記'} {total} 件（{len(changed)} ファイル）")
    return 1 if check_only and total else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
