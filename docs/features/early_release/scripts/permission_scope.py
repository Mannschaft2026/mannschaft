#!/usr/bin/env python3
"""範囲外の権限名の FE 定数を、BE の分類表から生成する（陣 A4-7 T8a。戦役 CMP-261201-2347）。

正本は backend/.../role/PermissionExtendedScope.java の OUT_OF_SCOPE（BE が閉鎖中の 403 を判定する表）。

使い方（リポジトリルートで）:
    python3 docs/features/early_release/scripts/permission_scope.py --write   # FE 定数を再生成
    python3 docs/features/early_release/scripts/permission_scope.py --check   # 一致を検査（不一致で終了コード 1）
"""
import os
import re
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../../.."))
JAVA = os.path.join(ROOT, "backend/src/main/java/com/mannschaft/app/role/PermissionExtendedScope.java")
GENERATED_TS = os.path.join(ROOT, "frontend/app/constants/permissionExtendedScope.generated.ts")


def read_java(path=JAVA):
    with open(path, encoding="utf-8") as f:
        return f.read()


def out_of_scope_names(java):
    """`OUT_OF_SCOPE = Set.of(...)` の文字列リテラルを昇順で返す。読めない形になったら失敗させる。"""
    code = re.sub(r"//[^\n]*|/\*.*?\*/", "", java, flags=re.S)
    m = re.search(r"Set<String>\s+OUT_OF_SCOPE\s*=\s*Set\.of\(([^()]*)\)\s*;", code)
    if not m:
        raise ValueError("OUT_OF_SCOPE = Set.of(...) を読み取れません")
    body = m.group(1)
    names = re.findall(r'"([^"]+)"', body)
    if not names or re.sub(r'"[^"]*"|[\s,]', "", body):
        raise ValueError("OUT_OF_SCOPE に文字列リテラル以外があります")
    return sorted(names)


def render(java):
    lines = "".join(f"  '{name}',\n" for name in out_of_scope_names(java))
    return (
        "/**\n"
        " * 先行リリースの範囲外の機能に属する権限名（閉鎖中は新しく選べない）。\n"
        " *\n"
        " * 自動生成ファイル。手書き禁止（手で直しても番人 docs/features/early_release/scripts/test_permission_scope.py が赤になる）。\n"
        " * 正本は BE の role/PermissionExtendedScope.java の OUT_OF_SCOPE。再生成コマンド（リポジトリルートで）:\n"
        " *   python3 docs/features/early_release/scripts/permission_scope.py --write\n"
        " */\n"
        "export const OUT_OF_SCOPE_PERMISSION_NAMES: readonly string[] = [\n"
        f"{lines}]\n"
    )


def main(argv):
    expected = render(read_java())
    if argv == ["--write"]:
        with open(GENERATED_TS, "w", encoding="utf-8", newline="\n") as f:
            f.write(expected)
        return 0
    if argv == ["--check"]:
        with open(GENERATED_TS, encoding="utf-8") as f:
            if f.read() == expected:
                return 0
        print("不一致です。--write で再生成してください", file=sys.stderr)
        return 1
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
