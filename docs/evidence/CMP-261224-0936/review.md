# CMP-261224-0936 検分記録

- 対象: 実装 PR [#6322](https://github.com/Mannschaft2026/mannschaft/pull/6322)（head `887d0cac554c4c5b7fbf076823fff108902bc3d2`）
- 検分日: 2026-12-25
- 検分者: Claude の独立検分エージェント（実装した文脈を渡さず、差分と意図だけを渡した）
- 判定: **合格**（重大な指摘なし。軽微 2 件。どちらも実装 PR の中で対応した）

## 確かめたこと

- テスト: `python3 .github/scripts/test_verify_gradle_dependency_cache.py`（16 件）、`bash -n`、`node --test scripts/ci-merge-group-workflows.test.mjs`（21 件）がすべて通る。
- 正規表現:
  - Gradle が jar 欠落を報告する文は `Could not find <file>.jar (<g:a:v>).` で、`[ .(]` で拾える。
  - 座標ごと見つからない文 `Could not find g:a:v.` は当たらない。
  - 日本語の印は、`gradle-resolve-all.init.gradle` が出す文と一致する。
- bash:
  - `set -u` だけで `-e` は使っていないので、`rc=$?` は正しく取れる。
  - `PIPESTATUS[0]` は brace group 全体の終了コードを返す。
  - 設定値の検査は、Gradle を呼ぶ前に行われる。
- 成功の誤報: 失敗が exit 0 になる経路は無い。
- concurrency:
  - `cancel-in-progress` に式を書く形は、公式にサポートされている。
  - push の group（`refs/heads/main`）は、PR・merge_group の group とは別である。
  - 保留中の実行は最新の 1 件に限られるので、溜まらない。

## 軽微な指摘と対応

1. **main での workflow_dispatch が、実行中の push（キャッシュの書き手）を取り消せた**（同じ group に入るため）
   - → `cancel-in-progress` を `github.event_name != 'push' && github.event_name != 'workflow_dispatch'` にした。テストも追随させた。
2. **POM はあるのに jar が公開されていない依存（分類子の誤りなど）は、jar 欠落と同じ文になり区別できない**
   - 捨てて取り直したうえで失敗する。
   - → 失敗は正しく報告されるので許容とし、`docs/development/ci_gradle_dependency_cache.md` に例外として書いた。

## 実際の CI での確認

- #6214 のマージ（2026-12-24T18:51Z）から着手時までに、Backend CI・drift-check の失敗ジョブは 20 件あった。そのうち 429/5xx・新しい経路によるものは 0 件だった。
- 「不足分だけを取る」経路（手順 2）は、成功したジョブで 3 回動いた。
- 429 を受けてやり直す場面は、まだ実際の CI では起きていない。テストでだけ確かめている。
