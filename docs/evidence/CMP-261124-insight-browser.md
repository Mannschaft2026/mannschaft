# 棚卸しボードの Chromium 再確認（CMP-261124-2306・CMP-261124-2324）

2026-12-28 JST、PR #6617 が参照する実装 #4847・#4849 の挙動を、最新 main の静的ファイルで再確認した。対象はログイン・API・DBを持たない開発者用ボードだけであり、製品画面の実機試験や権限横断の代替ではない。製品コード・原本データ・台帳状態は変更していない。最終判定は独立検分へ依頼する。

## 原本と環境

- 固定した main: `f0ac132f56fe1d5e1221ecc650fbf6fbca3a5773`。
- 専用 worktree: `base/.claude/worktrees/agent-insightverify`（基点 `f2a991ba236426aede2ac2f54f7b8fe1ec2b391f`）。既存 `agent-insight` には書き込まず、必要な8ファイルをコピーし、GitHub connector が返す上記 main の blob と `git hash-object` を全件照合した。
- Chromium `158.0.8127.0`、Playwright Core `1.66.1`、Node `v24.24.0`、1440×1000、headless。専用の新規ブラウザコンテキストで `file://` の実ファイルを開いた。APIモック、通信の差し替え、製品関数の置換は行っていない。
- ブラウザのクリック・入力・実ダウンロードと、DOM/実IndexedDBの読み取りで観測した。ローカル状態の変更はこの検証用コンテキストだけ。ダウンロードの読み戻しは別の一時ディレクトリと新規コンテキストを使い、検証元の `insight-status.js` は置き換えていない。

| `docs/prototypes/` のファイル | main と一致した Git blob |
|---|---|
| beta-inventory-board.html | `d9812d0db0cb913283c4f1ebe2d67a0af60c4a14` |
| beta-inventory-board-data.js | `e32cd0ff2bd9e2a3667f32e177372d7791fa526e` |
| insight-status-core.js | `0ea3ae959ac638015a31bfbf3d681b4359979bf1` |
| insight-status.js | `fc5b3db1c7e0ce60f5a425a9c78f520339f23309` |
| test-insight-status.mjs | `c4c56be024f2b783c17f0b59aefd1ed1cfb6aec8` |
| validate-beta-inventory-board.mjs | `537090a467d0b3d65dc5ac8debc955d306ce0995` |
| beta-inventory-board-b0-alicization.json | `8ca571451eba15d8396eefbf5c92bd7cfbc68262` |
| beta-inventory-board-b0-coverage.json | `954dfd18818d79c8949f42aa55d45d262476e8a8` |

## ブラウザで確認したこと

1. ボードを開き、実IndexedDBへの取り込み完了（204件）を待って「気づき箱」をクリックする。
2. 検索なし・登録元すべての状態で、B0〜B4のボタンを順にクリックする。各 `.insight-card` の `data-insight-status` を取り、IDの和集合を集計する。「ステージ未設定」の見出し配下の43件が、全ステージで同じID集合として表示されることも確認する。
3. B0で `ALIC-CMP0035-B-YA-01` を検索する。対象は「対応済」「状態ファイル #4240 · 2026-11-24」で表示され、警告バッジは非表示。スクリーンショットでも目視確認した。
4. 対象の状態ボタンを4回クリックする。「未整理→課題化済→修正中→対応済」の順で遷移し、最初の3状態だけ「未書き出し」が表示される。状態ファイルと同じ対応済に戻ると「未書き出し」は消える。
5. もう1回クリックして未整理にし、「状態を書き出す」をクリックする。実際に `insight-status.js` がダウンロードされ、schemaVersion=1・3項目・対象status=inbox・対象のpr省略を確認する。
6. 同じ原本のHTML/data/coreと、実ダウンロードしたstatusファイルを別の一時ディレクトリに配置し、新規コンテキストで開く。対象が「未整理」「状態ファイル」となり、「未書き出し」なし・警告0件で読み戻せることを確認する。

| ステージ | DOM上の表示件数 | うちステージ未設定 | 登録元「すべて」の件数 |
|---|---:|---:|---:|
| B0 | 100 | 43 | 100 |
| B1 | 62 | 43 | 62 |
| B2 | 62 | 43 | 62 |
| B3 | 47 | 43 | 47 |
| B4 | 105 | 43 | 105 |

表示IDの和集合は **204/204件**。#4849 当時の155件という過去データを今回再実行した結果ではなく、今回固定した main の204件の観測値である。初回ページの `console.error` は0件、両ページの `pageerror` は0件。読み戻しページの `console.error` はハンドラを付けておらず未収集。両コンテキストと今回起動したブラウザは終了した。

## ACとの対応と自動検査

| 対象 | 今回の観測 |
|---|---|
| 2306 AC-1: 4状態・ファイル優先・新しい変更の区別 | 対象カードの正本表示、4状態循環、「未書き出し」の付与と解除を実ブラウザで確認 |
| 2306 AC-2: 同形式の書き出し・読み戻し | 実ダウンロードと別コンテキストでの読み戻しを確認 |
| 2306 AC-3: 不正状態ファイルの拒否 | `node --test docs/prototypes/test-insight-status.mjs` の既存AC7等で未知状態・不正日時・版不一致・変数未定義を確認。これはNodeの検査であり、ブラウザに不正原本は注入していない |
| 2324 AC-1: 未設定の全ステージ表示・目印 | 同一の未設定43件をB0〜B4で表示し、見出しの目印を確認 |
| 2324 AC-2: 全件に到達 | ステージボタン操作で表示されたIDの和集合204件が実IndexedDBの204件と一致 |

`node --test docs/prototypes/test-insight-status.mjs` は **15 suites / 84 tests / pass 84 / fail 0 / skipped 0**。

`node docs/prototypes/validate-beta-inventory-board.mjs` は状態ファイル検査の `insight-status.js: OK（3件）` の後、`CMP正本行数と参照抽出数が一致しません` で **終了コード1**。全体validatorは不合格のままであり、上の限定検査を全体合格と扱わない。生成データの入力日は2026-11-16、CMPは746行で、現main全月2265行（申告適用前）との差がある。今回の部分取得worktree自体も11月分527行だけである。ボードの生成データ・全月台帳を再生成/変更していない。

## ローカル実行証跡

再実行用ハーネスは `/tmp/insightverify-browser.cjs`（SHA-256 `3901a07812739d864e9086ee70aec8e15f07a8b1eaeeba111d08be3bb3a718ad`）。実行コマンドは `node /tmp/insightverify-browser.cjs`。結果JSONは `/tmp/insightverify-browser/result.json`（SHA-256 `145e868e636c1686f1809891756d15a9a536887d33573b5852ae4292c548d101`）。これらは今回のローカル検証資産であり、製品のテストやCI成果物ではない。

| ローカル画像 | SHA-256 |
|---|---|
| `/tmp/insightverify-browser/file-priority.png` | `404fbf50c01a5c86ec0aba8d9218acc65f5d04ad28525c1a9e727ecdfb8f16c3` |
| `/tmp/insightverify-browser/local-unexported.png` | `c1c7fd16d93712f50e6ff300627965dc83f421e7fc60e91b88145dbe8541f359` |
| `/tmp/insightverify-browser/roundtrip.png` | `f1321fef72d2b4d19de15d169442c1053e9dd8cf9ca9380ed42aa87e8eca411e` |

このコミットは本記録だけを追加する。#6617の証拠JSON・台帳申告・レビュー本文・リモートは変更していない。
