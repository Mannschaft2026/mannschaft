# 棚卸しボード「気づき箱」の独立検分

[PR #4847](https://github.com/Mannschaft2026/mannschaft/pull/4847) と [PR #4849](https://github.com/Mannschaft2026/mannschaft/pull/4849) の差分を、後続修正を含むボードと照合した。両件の完了条件を妨げる指摘はなかった。変更は docs/prototypes 配下だけであり、製品のログイン、テナント、API、DB の変更はない。製品画面での探索とロール横断は対象外。

## CMP-261124-2306

- insight-status-core.js の findEntry は完全一致、元 ID の順に照合する。resolveInsightStatuses はファイルを優先し、状態が異なり、取り込み後に変更され、ファイルよりも新しい場合だけ「未書き出し」とする。AC1〜AC4 と R1 で修正中を含む4状態、同時刻、JST の日付境界、不正項目を確認した。
- beta-inventory-board.html の状態書き出しボタンは buildStatusFileSource の結果を insight-status.js として保存する。AC5〜AC8 と R2〜R5 が往復一致、空配列、ファイル不在、書き出し失敗、警告表示、初期データを検証する。未知状態、不正日時、版不一致、変数未定義の4入力は validator が非0で拒否した。
- [実機記録 #4847](https://github.com/Mannschaft2026/mannschaft/pull/4847) で Chromium 上の対応済表示、状態ファイル #4240、ファイル保存を確認した。Node で取り込み時の inbox と状態ファイルを照合し、ALIC-CMP0035-B-YA-01 が done / file / #4240 になり、書き出しを再読込して警告0件となることを再確認した。

## CMP-261124-2324

renderInsights はステージボタンから取得した一覧を insightStageMatches に渡す。同じ一覧に含まれないグループに「ステージ未設定」を付ける。専用の8テストで未登録・空・未知値、通常ステージの限定、目印、集計を照合した。保存時にも該当ボタンがなければ選択を維持する。

[実機記録 #4849](https://github.com/Mannschaft2026/mannschaft/pull/4849) の Chromium での表示件数を、Node で独立に再計算した。beta-inventory-board-data.js から照合に使う機能・戦役・判断・気づきの項目を読み、ボードの collectAlicizationInsights と同じ ID で重複を除いた。getFeatureInfo から得たステージで B0〜B4 の表示対象を求め、ID の和集合を集計した。

| データの Git blob | B0 | B1 | B2 | B3 | B4 | 未設定 | 到達ID数 / 全ID数 |
|---|---:|---:|---:|---:|---:|---:|---:|
| #4849 da7db4f0bf24bdca0b8d541a1914a23c3b40155f | 61 | 35 | 32 | 16 | 75 | 16 | 155 / 155 |
| 再検分時 e32cd0ff2bd9e2a3667f32e177372d7791fa526e | 100 | 62 | 62 | 47 | 105 | 43 | 204 / 204 |

## 再実行範囲

Node v24.24.0 で `node --test docs/prototypes/test-insight-status.mjs` を実行し、15スイート84件合格、失敗・スキップ0件。テストファイルの Git blob は c4c56be024f2b783c17f0b59aefd1ed1cfb6aec8。実機は両PRの Playwright 記録に基づく。再検分環境には Chromium 本体がなくブラウザ再実行はできなかった。バックエンドのローカルビルドは実施せず、各実装PRの Backend CI 成功を確認した。

`node docs/prototypes/validate-beta-inventory-board.mjs` の状態ファイル検査は「insight-status.js: OK（3件）」。続く台帳全体の照合は11月分だけの作業領域で「CMP正本行数と参照抽出数が一致しません」となった。#4847 にも同じエラーの記録がある。全体検査の成功は確認していない。
