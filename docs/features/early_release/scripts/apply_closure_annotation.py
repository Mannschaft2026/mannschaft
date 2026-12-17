#!/usr/bin/env python3
"""範囲外の全 @RestController にクラス単位の閉鎖キーを一括付与する（戦役 CMP-261201-2347・陣 A1）。

使い方（リポジトリルートで）:
    python3 docs/features/early_release/scripts/apply_closure_annotation.py          # 付与する
    python3 docs/features/early_release/scripts/apply_closure_annotation.py --check  # 付与漏れを列挙するだけ（書き換えない）

- 範囲は docs/features/early_release/scope-in.txt（範囲内パッケージと Controller 単位の例外）を正本として読む。
  載っていないトップレベルパッケージの @RestController はすべて範囲外として扱う。
- クラス単位の @RequireFeature が無い Controller には、@RestController の直前の行に
  @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") を挿入し、import が無ければ足す。
- クラス単位の @RequireFeature が既にある Controller は、その value 配列の末尾に閉鎖キーを追記する
  （`value = {...}` の名前付き引数形式も同様。メソッド単位の @RequireFeature には触れない。Aspect がクラス・メソッド両方を AND 評価する）。
- 冪等。既に閉鎖キーを含むファイルは触れない。番人は EarlyReleaseClosureGuardTest。

標準ライブラリのみ。
"""
import os
import re
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "..", ".."))
APP = os.path.join(ROOT, "backend/src/main/java/com/mannschaft/app")
SCOPE_IN = os.path.join(ROOT, "docs/features/early_release/scope-in.txt")

CLOSURE_KEY = "FEATURE_EXTENDED_SCOPE_ENABLED"
IMPORT_LINE = "import com.mannschaft.app.common.featuregate.RequireFeature;"

TYPE_DECL = re.compile(r'(?<![\w.$])(?:class|interface|enum|record)\s+[A-Za-z_$][\w$]*')
REST_CONTROLLER_LINE = re.compile(r'^([ \t]*)@(?:[\w.]+\.)?RestController\b.*$', re.M)
CLASS_REQUIRE_FEATURE = re.compile(r'@(?:[\w.]+\.)?RequireFeature\s*\(\s*(?:value\s*=\s*)?(\{[^}]*\}|"[^"]*")\s*\)', re.S)


def read_scope_in(path=SCOPE_IN):
    packages, exceptions = set(), set()
    with open(path, encoding="utf-8") as f:
        for raw in f:
            line = raw.split("#", 1)[0].strip()
            if not line:
                continue
            (exceptions if "/" in line else packages).add(line)
    return packages, exceptions


def mask_comments(text):
    """コメントを同じ長さの空白に伏せる（改行は保つ）。文字列リテラル内の // や /* は伏せない。"""
    out, i, n = [], 0, len(text)
    while i < n:
        c = text[i]
        if c == '"':
            j = i + 1
            while j < n and text[j] != '"':
                j += 2 if text[j] == '\\' else 1
            out.append(text[i:j + 1])
            i = j + 1
        elif text.startswith("//", i):
            j = text.find("\n", i)
            j = n if j < 0 else j
            out.append(" " * (j - i))
            i = j
        elif text.startswith("/*", i):
            j = text.find("*/", i + 2)
            j = n if j < 0 else j + 2
            out.append(re.sub(r'[^\n]', ' ', text[i:j]))
            i = j
        else:
            out.append(c)
            i += 1
    return "".join(out)


def header_end(masked):
    """最初のトップレベル型宣言の位置（ここより前がクラス注釈の領域）。"""
    no_literals = re.sub(r'"(?:\\.|[^"\\])*"', lambda m: " " * len(m.group(0)), masked)
    m = TYPE_DECL.search(no_literals)
    return m.start() if m else len(masked)


def out_of_scope_controllers(packages, exceptions):
    result = []
    for dp, _, fs in os.walk(APP):
        for name in fs:
            if not name.endswith(".java"):
                continue
            path = os.path.join(dp, name)
            rel = os.path.relpath(path, APP).replace(os.sep, "/")
            top = rel.split("/", 1)[0] if "/" in rel else ""
            if top in packages or rel in exceptions:
                continue
            with open(path, encoding="utf-8") as f:
                text = f.read()
            masked = mask_comments(text)
            end = header_end(masked)
            if REST_CONTROLLER_LINE.search(masked[:end]):
                result.append((rel, path, text, masked, end))
    return sorted(result)


def apply(text, masked, end):
    """閉鎖キーを付与した本文を返す。既に含むなら None。"""
    header = masked[:end]
    existing = CLASS_REQUIRE_FEATURE.search(header)
    if existing:
        value = existing.group(1)
        if f'"{CLOSURE_KEY}"' in value:
            return None
        if value.startswith("{"):
            inner = value[1:-1].rstrip()
            new_value = "{" + inner + f', "{CLOSURE_KEY}"' + "}"
        else:
            new_value = "{" + value + f', "{CLOSURE_KEY}"' + "}"
        start, stop = existing.span(1)
        return text[:start] + new_value + text[stop:]

    rc = REST_CONTROLLER_LINE.search(header)
    # @RestController の行の直前に置く（同じ行の末尾コメントが次行へ続く書き方を割らないため）
    insert_at = rc.start()
    indent = rc.group(1)
    text = text[:insert_at] + indent + f'@RequireFeature("{CLOSURE_KEY}")' + "\n" + text[insert_at:]
    if not re.search(r'^import\s+' + re.escape(IMPORT_LINE[len("import "):]), text, re.M):
        text = add_import(text)
    return text


def add_import(text):
    imports = list(re.finditer(r'^import\s+(static\s+)?([\w.]+(?:\.\*)?)\s*;\s*$', text, re.M))
    non_static = [m for m in imports if not m.group(1)]
    if non_static:
        # 辞書順で収まる位置（直後に来る最初の import の前）。無ければ最後の非 static import の後ろ。
        target = IMPORT_LINE[len("import "):-1]
        for m in non_static:
            if m.group(2) > target:
                return text[:m.start()] + IMPORT_LINE + "\n" + text[m.start():]
        last = non_static[-1]
        return text[:last.end()] + "\n" + IMPORT_LINE + text[last.end():]
    pkg = re.search(r'^package\s+[\w.]+\s*;\s*$', text, re.M)
    return text[:pkg.end()] + "\n\n" + IMPORT_LINE + text[pkg.end():]


def main(argv):
    check_only = "--check" in argv
    packages, exceptions = read_scope_in()
    controllers = out_of_scope_controllers(packages, exceptions)
    changed = []
    for rel, path, text, masked, end in controllers:
        new_text = apply(text, masked, end)
        if new_text is None:
            continue
        changed.append(rel)
        if not check_only:
            with open(path, "w", encoding="utf-8", newline="") as f:
                f.write(new_text)
    verb = "付与漏れ" if check_only else "付与"
    print(f"範囲外 @RestController {len(controllers)} 件中、{verb} {len(changed)} 件", file=sys.stderr)
    for rel in changed:
        print(rel)
    return 1 if (check_only and changed) else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
