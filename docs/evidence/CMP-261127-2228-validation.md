# CMP-261127-2228 連続緑の確認

根治 PR #5037（merged 2026-12-01T14:10:47Z）以降、Backend CI（PR Check）の merge_group 実行で
`[ci-class-end] ... ActionMemoWeeklySummaryRegenerateIT ... result=SUCCESS` を確認した run（新しい順、計12回連続成功）。

| run ID | 備考 |
|---|---|
| 46802198230 | pr-4963 |
| 46798647414 | pr-5105 |
| 46793253430 | pr-5062 |
| 46786766635 | pr-5079 |
| 46762197647 | pr-5088 |
| 46758454048 | pr-5074 |
| 46744334390 | pr-5062 |
| 46711701189 | |
| 46711599513 | |
| 46706635146 | |
| 46695834412 | |
| 46686617189 | |

#5037 以降、このテストがロック待ち検出（`awaitInsertLockWait`）で失敗した記録は PR CI を含めて0件。
`feature/cmp-261124-0159-pr-p` の失敗は ApplicationContext 読み込み失敗で、その PR 全体の破損（別症状）。

完了証拠 JSON の `ci` は、ゲートの規則（実装PR head SHA の run のみ照合可）に従い #5037 head（bcce975d）の run を記録した。
