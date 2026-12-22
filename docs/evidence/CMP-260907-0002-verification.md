# CMP-260907-0002 領収書PDF保存と再発行プレビューの完了記録

## 実装とCI

実装PR [#5012](https://github.com/Mannschaft2026/mannschaft/pull/5012) は2026-11-30にマージされた。実装 head は `57e8f6cf8b0ba2f3517a0ea05c8b82d51ecad576`、マージコミットは `eaf7d3b2948e441a9d1f1054a51566dd909bacde`。この実装 head は main に含まれ、検証時点の main `3f9cbb248a566cb14c4b43aff2e3c98b47e7cfdc` で対象ソースとテストが一致することを確認した。

同一headの成功CI:

- [Frontend unit/type/lint run 46450844056](https://github.com/Mannschaft2026/mannschaft/actions/runs/46450844056)
- [Smoke run 46450843968](https://github.com/Mannschaft2026/mannschaft/actions/runs/46450843968)

先行Task-List検査の失敗runは更新後に置換され、最新 run [46451598911](https://github.com/Mannschaft2026/mannschaft/actions/runs/46451598911) は成功。

## 受け入れ条件と検証

### PDFの実保存

Chromiumと実際のフロントエンド・バックエンドを使った実機E2E 3件が成功。管理者が一覧行から保存したPDFファイルは1,000バイトを超え、先頭 `%PDF-` を確認した。無効化済み行のプレビュー前後で次の領収書番号、一覧件数、対象の無効状態に変化がないことも確認した。実機の製品コードは `62844fce9e56e37b27962e0eb0d30994d84590ba`。これは最終実装head `57e8f6cf8b0ba2f3517a0ea05c8b82d51ecad576` と対象ソース・テストに差がないことを照合済み。

実機環境は専用MySQLに1,259件のマイグレーションを適用し、PDF保管にローカルS3互換ストレージを使用した。実機E2Eは3/3成功（ログ `real-final-3.log`）。

モックE2Eは13/13成功（`frontend/tests/e2e/receipts/receipts.spec.ts`）。成功保存のファイル名・受信バイト一致に加えて、空PDF・非PDF・API失敗で保存も成功表示もしないことを検証する。プレビューの空応答後の再試行、元番号nullの下書き由来、連打時の単一リクエスト、権限スコープ切替後の遅延応答、異なるタイムゾーンでの支払日暦日表示を含む。単体試験は対象4ファイル・31/31成功（管理画面単体、i18nキー整合性ほか）。

## 独立探索

別々のブラウザーコンテキストを使った独立探索3件はすべて合格。

- モバイル幅360×800の管理者: プレビューが画面内に収まり、PDF 48,847バイトを保存できた。操作列は既存一覧の横スクロール後に表示された。
- 英語表示で確認を中断・再開する管理者: 別タブへ切り替えた後もプレビューが保持され、一覧に戻って同じ無効領収書のプレビューを再表示できた。番号・一覧件数・無効状態は不変。
- 管理権限のない利用者: 個人スコープで管理画面を開くと利用できない旨の案内が表示され、管理一覧・プレビュー操作へ進めなかった。

探索で見つけた本人向け領収書の入口の見つけにくさは既存導線の観測で、本変更による回帰ではない。

## 最終再検分

正式再検分で、異常応答後のUI表示、スコープ切替・連打時の実リクエスト、TZフィクスチャの3点を修正した。修正後の最終同specはモックE2E 13/13、単体31/31、実機E2E 3/3で成功した。再検分は実装PR [#5012](https://github.com/Mannschaft2026/mannschaft/pull/5012) に記録されている。

raw REDログを確認できていないため、今回の修正の回帰は証拠JSONの `regressions` に追加していない。

## 参照

- モックブラウザー回帰: `frontend/tests/e2e/receipts/receipts.spec.ts`
- 管理画面単体: `frontend/app/pages/admin/receipts.spec.ts`
- 6言語キー整合性: `frontend/tests/unit/i18n/receipt-locale-parity.spec.ts`
