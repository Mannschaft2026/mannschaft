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

## マージ後の確認の方法

実装 PR #6411 が main に入った後（2026-12-26T08:25:56Z）、この記録を追加する PR 自身で確かめる。

1. PR を作り、受付（trigger）の1回目とゲートの合格を待つ。
2. 同じ head のまま説明文を複数回更新し、受付を複数回動かす。途中で不合格になる説明文（CMP-ID なし）を1回挟む。
3. 各段階で、commit status、受付の check suite、`mergeable_state` を記録する。
