# CMP-261226-0135 Task-List PR Gate の commit status 化の確認記録

## マージ前の確認（検証用 PR #6384、2026-12-25）

main のルールは変えず、本来のゲートの check run が無く、他の必須チェック4つが success の状態で測った。

| `Task-List PR Gate` の報告 | マージ可否（`mergeable_state`） |
|---|---|
| なし | blocked |
| status が `pending` | blocked |
| status が `failure` | blocked |
| status が `success` | unstable（必須は充足。必須でない「PR 軽量検査」だけ失敗） |
| status が `success`、同名の check run が failure | blocked |
| status が `success`、同名の check run が success | unstable（必須は充足） |

## マージ後の確認（PR #6441、2026-12-26。時刻は UTC）

実装 PR #6411 が main に入った後（08:25:56Z）、この記録を追加した PR 自身で確かめた。必須チェックの残り4つは、下のどの行でも success である。main のルールは変えていない。

### 失敗 → 説明文の更新 → 成功（PR #6348 と同じ経過。head `455cf9cd`）

一時的にコードファイルを1つ足し、題名と説明文から台帳番号を外して不合格を起こした（ファイルは次の commit で消した）。

| 段階 | 受付の run（check suite） | commit status | `mergeable_state` |
|---|---|---|---|
| 台帳番号なし | 51926124934（140363330522） | 09:17:56 `failure`（Code PR must contain exactly one CMP-ID …）run 51926494787 | blocked |
| 題名と説明文に台帳番号を戻す | 51927193820（140366368157） | 09:25:06 `success` run 51927293370 | clean |
| 説明文をもう一度更新 | 51927956118（140368513039） | 09:30:21 `success` run 51928071172 | clean |

- 不合格の間は、受付が success でも blocked のままだった（受付の成功だけでは必須チェックを満たさない）。
- 受付の新しい run（別の suite）ができた後も、合格は有効なままだった。旧方式では、ここで blocked のまま残った。

### 合格したまま説明文だけを更新（head `24bca465`）

説明文を4回更新し、受付は計5回動いた。更新後の確認はすべて clean、再評価の実行中（`pending`）は blocked だった。

- 2回目の更新では台帳番号を外したが合格した。台帳番号を必須とするのはコードを含む PR だけ（以前からの規則）で、この head は文書だけだったためである。
- 3回目の更新の確認時点では、再評価が CI の混雑で始まっておらず、見えていたのは前回の合格だった（再評価は後で success）。再評価が始まって `pending` を書くまで前回の結果が残る。

### マージキュー

- 実装 PR #6411 自身は旧方式で報告されていた。merge queue の同名ジョブを含む必須5つに合格して main に入った。
- 新方式: #6442 は、head に旧方式の check run が無く commit status の `success`（08:58:02）だけの状態で、09:07:24 にキューへ入った。

## 実測していないこと

- 切り替え前に Expected のまま止まった PR が、説明文の更新だけで直るか。該当の #6362 は、確認の前に新しい push があり解消していた。
- fork の PR の head への status の投稿。

## テスト（red → green）

- red: 実装前のテストだけの commit `18d2fba8` で17件が失敗した。
- green: 実装後は `scripts/task-list-pr-gate-workflow.test.mjs` と `scripts/completion-evidence.test.mjs` の全件が合格した。
