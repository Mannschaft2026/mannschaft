# CMP-261227-0406 実機E2E（利用者の書いた本文の消毒）

2026-12-30 実施。アプリのコードは `claude/wizardly-dijkstra-zu4rip` の `8d332ad9` を取り込んだ版（検分で直した版）。

## 結果

66 件中 66 件が成功（`frontend/tests/e2e/real/cmp-261227-0406-body-sanitize.real.spec.ts`）。
ただし、この戦役と関係なく以前から出ている 2 つの事象は、該当する画面に限って判定から除いている（後述）。

| 確かめたこと | 結果 |
|---|---|
| 公開記事（チーム・組織）の生の HTML の本文領域に、本文由来のタグが 1 つも無い（JavaScript 無効の画面と、HTTP で直接受けた内容の両方） | 成功 |
| 本文の中身を運ぶ `__NUXT_DATA__` が JSON のまま 1 つだけで、壊れず、実行されない | 成功 |
| 公開記事を未ログイン・部外者・別チーム ADMIN・MEMBER が URL で直接開くと装飾付きに切り替わり、無害 | 成功 |
| ブログ詳細・KB・掲示板（いずれもチーム・組織）、お知らせ詳細、ダッシュボードのプレビュー、活動記録を ADMIN と MEMBER で開き、無害な装飾付きで出る（掲示板は一般 MEMBER が書いた） | 成功 |
| 下書きプレビュー（未ログイン）、編集画面のプレビュー（ADMIN はチームの下書き、MEMBER は自分の個人の下書き） | 成功 |
| 検索結果に危険な要素が出ない（ADMIN・MEMBER） | 成功 |
| KB と掲示板の URL を部外者・別チーム ADMIN・SYSTEM_ADMIN が直接開いても本文が出ない（画面と API の応答の両方。KB は 403、掲示板は 404） | 成功 |
| 本文の枠外を覆えない（画面上端のメニューが押せる）。`sup` 30 段・`sub` 60 段と白地の偽リンクを重ねても、題名や下のボタンが押せる（ブログ・掲示板、幅 1280px と 390px） | 成功 |
| 幅 390px で横にはみ出さない。幅の広い表（60 列）は本文の中で横スクロールする（公開記事・ブログ・掲示板） | 成功 |
| 目次のリンクと、本文にあった `#旧見出し` のリンクで見出しへ移る | 成功 |
| 印影が設定・回覧・ワークフローの承認で見える | 成功 |

## 修正前との比較（一度だけ）

同じ攻撃本文の公開記事を、`origin/main`（`a5e17382`）の本番ビルドと修正後で開いて比べた。

| | 修正前 | 修正後 |
|---|---|---|
| 画面 | 真っ白（本文の `style` で `body` が消える） | 題名・本文・メニューが出る |
| 本文の中の `style` / `form` / パスワード欄 / `dialog` / `iframe` | すべて残る | 0 |
| `position: fixed` の要素 | 2 | 0 |
| 本文の `script` | **実行された**（`window.__xss` が 1） | 実行されない |
| `id="__NUXT_DATA__"` の要素 | 2（本文の `h1` が先にある）。アプリの起動でエラー | 1（本来の `script` だけ） |

修正前は `</script >`（閉じ `>` の前に空白）がサーバー側の除去をすり抜けた。CSP を有効にした本番ビルドでもスクリプトが実行されたので、CSP は防壁になっていなかった。

## 以前からある事象（今回の変更が原因ではない。修正前のビルドでも同じ）

1. **ログインして公開記事を開くと hydration の不一致が出る**（`Hydration completed but contains mismatches.`）。攻撃の無い seed の記事でも出る。未ログインでは出ない。`PublicPostCommentSection.vue` の投稿欄が `v-if="isAuthenticated"` で、サーバーは未ログインとして描くためと見ている（原因はコードを読んだ推定）。
2. **ダッシュボードのチームのタブで CSP 違反が出る**（`script-src` の `eval`）。出どころは配信された JavaScript の中の `new Function("return this")`。

## 気づいた点（不具合とは判定していない）

- 本文は `overflow-wrap: anywhere` なので、幅 390px では列の多い表が「1 文字ずつ縦に折り返す」形になり、読みにくい。横スクロールするのは折り返しきれない列数のときだけ。
- 掲示板の検索結果の抜粋には、HTML のタグが文字としてそのまま出る（要素にはならないので安全上の問題は無い）。
- 活動記録の本文は見出しに装飾が付かない（`prose` クラスを使っているが、対応するプラグインが無い）。

## 環境と手順

- BE: 起動済みの検証用 `http://localhost:18080`（再起動していない）。
- FE: 本番ビルドを `http://localhost:13000` で起動。CSP は本番と同じく有効。`upgrade-insecure-requests` が付いたままでも `localhost` の画面は動いたので、設定は変えていない。

```bash
cd frontend
# ビルド（接続先はビルド時に CSP へ入る）
NUXT_PUBLIC_API_BASE=http://localhost:18080 NUXT_INTERNAL_API_BASE=http://localhost:18080 npx nuxt build
PORT=13000 NUXT_PUBLIC_API_BASE=http://localhost:18080 NUXT_INTERNAL_API_BASE=http://localhost:18080 node .output/server/index.mjs
# 実行（前提データは globalSetup が API で作り、globalTeardown が消す）
BASE_URL=http://localhost:13000 API_BASE_URL=http://localhost:18080 npx playwright test -c playwright-cmp261227-0406.config.ts
```

- この環境ではビルドが「開きすぎたファイル（EMFILE）」とメモリ不足で失敗したため、ファイルの同時読み込み数を絞るリポジトリ外の小さなスクリプトと `--max-old-space-size=8192` を付けた。アプリと設定は変えていない。
- 通常の `playwright.config.ts` からは `testIgnore` で除いた。
- 利用者の作ったデータは後始末済み。ADMIN のチーム・組織に出る権限の初期設定の案内は「あとで決める」で閉じ、値は変えていない。

## 未実施と理由

- **細工した印影（SVG）の実機確認**: 印影の SVG は BE が氏名から作り、利用者は中身を送れない。細工の負例は API を置き換えるテスト（`frontend/tests/e2e/sanitize/`）で確かめる。
- **全体の型検査（番人込み）の手元実行**: 作業木の `node_modules` がリンクのため、番人が依存ライブラリの中の `.d.vue.ts` を数えて先に止まる。追加したファイルだけを `tsc --strict` で検査して成功、`eslint` も成功。
