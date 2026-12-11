# CMP-260919-1140 採用確認と完了証拠の保留

- 実装 PR #5511（head `9579f6a9941497db01fc5f59eab00f4d95634913`）は 2026-12-10 06:04 JST に採用。採用コミット `0407646ee681214825b80a196141dbaf5a995732` が `main` の祖先であることを確認した。
- [実機・独立探索記録](CMP-260919-1140-verification-20261208.md) の実機3件と住民3名の探索、および修正後のモバイル再確認は完了。GitHub 上でも [Smoke E2E](https://github.com/Mannschaft2026/mannschaft/actions/runs/48308665723/job/148319664959) とマージ必須チェックは合格した。
- 採用時点で [Frontend CI の Install](https://github.com/Mannschaft2026/mannschaft/actions/runs/48308665439/job/148319668105) と [PR 軽量検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/48308665414/job/148319664362) が failure。前者には公開フラグ読込の混入と `TeamPageHeader` のレスポンシブ境界の単体テスト失敗が含まれ、既存の main 側修正 PR #5598 が追跡している。後者は先行リリースのページ棚卸しと画面→APIの整合検査で失敗した。これらを成功とは扱わない。
- 完了証拠ゲートは採用時点のチェックを判定するため、後日同じ PR の CI を再実行して緑になっても、当時の failure は解消しない。既存の `main` 起因失敗を扱う正式な証拠手順が利用可能になり、失敗 run・当時の比較 run・採用済み修正 PR を両失敗について裏付けられた時点で完了申告を再開する。根拠が揃わなければ保留を維持する。
