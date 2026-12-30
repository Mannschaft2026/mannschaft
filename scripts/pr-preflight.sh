#!/bin/sh
# 一時 clone のルートで実行する。CI の検査はそのまま残す。
set -eu

checks=docs/features/early_release/scripts
ast=$checks/ast
base=${1:-}
export PYTHONDONTWRITEBYTECODE=1

# discover は対象ファイルが無くても成功するので、個別実行分は存在も確かめる。
check_suite() {
    if [ ! -s "$checks/$1" ]; then
        echo "[preflight] $checks/$1 が見つかりません。検査ファイルを確認してください。" >&2
        exit 1
    fi
    python3 -m unittest discover -s "$checks" -p "$1"
}

echo "[preflight] 画面 API 一覧"
check_suite test_screen_api_deps.py || {
    echo "[preflight] 一覧に差分があれば次のコマンドで再生成し、内容を確認してコミットしてください。" >&2
    echo "python3 $checks/extract_screen_api_deps.py --tsv --out docs/features/early_release/scope-in-screen-apis.tsv" >&2
    exit 1
}

echo "[preflight] ページ棚卸し・閉鎖先リンク・worktree"
python3 "$checks/run_light_tests.py"
if [ -n "$base" ]; then
    python3 "$checks/scope_in_closed_links.py" --no-increase-from "$base"
else
    echo "[preflight] 基点なし。閉鎖先リンクの増加は CI で判定します。" >&2
fi
python3 "$checks/scope_in_closed_links.py" --check
node scripts/worktree-sparse-paths.mjs --check --require-configured
node --check scripts/worktree-cleanup.mjs
node --check scripts/verification-run.mjs
node --check scripts/worktree-assets.mjs

echo "[preflight] 範囲外の言及"
node "$ast/check_versions.mjs"
# 手動で作業木から実行した場合も npm ci で既存の依存を消さない。
if [ ! -e "$ast/node_modules" ] && [ ! -L "$ast/node_modules" ]; then
    npm ci --ignore-scripts --no-audit --no-fund --prefer-offline --prefix "$ast"
fi
python3 "$checks/scope_out_mentions.py" --check
check_suite test_scope_out_mentions.py
