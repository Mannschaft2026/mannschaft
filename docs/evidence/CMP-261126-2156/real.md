# 実機確認 CMP-261126-2156（本人承認制のサポート閲覧、戦役Z-B）

実装は [#4957](https://github.com/Mannschaft2026/mannschaft/pull/4957)（head `153e2d83bddb1589cdf478bc7f9aeaf19da7a6b8`、マージ `de7dac4de0ea33c2dbbd27f27a1fd66e68b63d9a`、2026-12-29T02:51Z）。
本書は #4957 の PR 本文「実機E2E」「アリシゼーション」節の記録と、2026-12-30 の利用者の実機報告をまとめたもの。操作ログの全量はリポジトリ外の作業用の記録にある。

## 1. クラウド環境の実機E2E（2026-12-25）

- spec: `frontend/tests/e2e/real/z-b-support-access.real.spec.ts`（専用設定 `playwright-z-b-support-access.config.ts`。spec の追加は `d9bb41bfc8`）
- 環境: BE 8125・FE 3045 を `verification-run.mjs` で SHA 固定（receipt の sourceHead 一致）、専用 MySQL 8.0（3365）・Valkey 8（6435）、空 DB に Flyway 全適用 → `seed-e2e-data.js`。Chromium headless、モックなし
- 初回（`8a10892e7e`）: 12 件中 11 件合格。SA-12（閲覧中に本人が取り消すとバナーが消えず運営画面へ戻らない）が失敗
- SA-12 の根治後（`36a47e7046`）: 12 件すべて合格（spec は変更なし）
- 確かめた内容（抜粋）
  - 正: 運営が目安箱から閲覧許可を依頼（10字未満は送れない）→ 本人に通知 → 本人が設定画面で許可（誤ったパスワードは拒否、正しいパスワードで24時間）→ 運営が閲覧開始（バナー・閲覧のみ・残り時間）→ 書込は 403 `SUPPORT_ACCESS_003` で DB 不変、QR は 403 `SUPPORT_ACCESS_004` → 本人の閲覧記録に運営者名とパス → 終了・再開 → 本人の取消で次の要求から 002 → 期限切れで 002 → 拒否で開始不可
  - 他アカウント: 別の利用者の設定画面に依頼・許可・記録が出ない。grant ID を直に投げた取消・拒否は 404 `SUPPORT_ACCESS_001`
  - 他の運営者: 一覧に出ない。詳細・開始・代理ヘッダーは 404
  - 権限なし（一般利用者・組織 ADMIN）: ナビに SYSTEM が出ない。URL 直打ちは /dashboard へ戻され、API は 403。未ログインは /login

## 2. アリシゼーション後の実機の再確認（2026-12-25）

- アリシゼーションで確定した FE の欠陥 ALIC-1〜4 を `84e98b45af`・`613cc7a077` で根治
- `613cc7a077`（BE の receipt は `84e98b45af`。差分は FE とテストだけ）で同じ構成の実機E2E を **14 件すべて合格**（SA-01〜12 に加え、終了直後に pageerror が出ない、ALIC-3 の種別表示、ALIC-2 のバナーとヘッダーの重なり（1280x800・390・360）、ALIC-4 の 390・360 幅のボタン1行）

## 3. 利用者の実機報告: iPadOS Safari での再認証（2026-12-30）

- 環境: GitHub Actions 上の一時検証環境（HTTPS トンネル）。workflow「Verify — ZB iPad reauth (一時検証環境)」の run [52698700791](https://github.com/Mannschaft2026/mannschaft/actions/runs/52698700791)、ブランチ `verify/zb-ipad-reauth`（head `a8ff30acd7`、main 未反映）。確認後に利用者の指示で環境を止めたため、run の結論は cancelled
- 端末: iPadOS の Safari（iPhone の Safari と同じ WebKit）
- 利用者の報告
  - パスキーを登録したうえで、サポート閲覧の許可をパスキーの再認証で行い、許可済みになった
  - 別の依頼を作り直し、パスワードの再認証でも許可でき、許可済みになった
  - 許可を取り消すと一覧から外れた
- iPad で報告が無いもの: 誤ったパスワードの拒否、パスキーのキャンセル。誤ったパスワードの拒否は 1. のクラウド実機（SA-02）と BE の `SupportAccessGrantServiceTest`（S9 再認証に失敗したら許可しない）、FE の `pages/settings/support-access.spec.ts`（`SUPPORT_ACCESS_013` の表示）で確かめている
- 検証中に、運営の受け箱で確認コード等が見える穴を見つけ、CMP-261230-1648（P1）に起票した（本戦役の完了条件の外）

## 流していないもの

- マージされた head `153e2d83bd` そのもので実機を回していない。`613cc7a077` の後は main の取り込みと、取り込みに伴う番人の補正（`@SupportAccessDenied` の追加 `f692c30cf7`、副作用表の追加 `153e2d83bd`）だけ

## 実装 PR の CI の失敗とマスター裁可の例外

- head `153e2d83bd` の Frontend — CI（run [52400131091](https://github.com/Mannschaft2026/mannschaft/actions/runs/52400131091)）は、Install（ステップ `Unit test (vitest)`）と集約 `Type check` が failure のままマージされた
- 失敗の内容: `tests/unit/composables/useApi.errorClassification.spec.ts` が収集時に `Cannot find import "useAdminImpersonationStore" to mock` で落ちた（1602 ファイル中この1件。テスト 21909 件は成功）
- 原因: #4957 が旧代理ログインのストア `useAdminImpersonationStore` を撤去したのに、main 側の試験（#6594 由来）が旧名を `mockNuxtImport` に渡していた。main 側の別の欠陥ではなく、#4957 自身の変更による
- 修正: [#6614](https://github.com/Mannschaft2026/mannschaft/pull/6614)（マージコミット `8555ecf00b`、2026-12-29T07:21Z）で同試験が `useSupportAccessStore` に直った。main の Frontend CI は run 52752589749（`5760ea5434`）・52751570433・52743546300 で success（52752589749 は Install・Type check とも success）。同じ修正を出した [#6746](https://github.com/Mannschaft2026/mannschaft/pull/6746) はマージせずに閉じた
- 修正前の main: #4957 の merge commit `de7dac4de0` を含み修正を含まない main（`8cfa1de701`）の push run 52436315785 でも、Install（ジョブ 162208162958）と Type check（ジョブ 162225500054）が failure だった
- マスター裁可（2026-12-31 JST）: 回答「#6746 後に例外」（修正が main に入った後に、この1件だけ決まりの例外として認め、理由と修正 PR を証拠に書いて完了にする）と、回答「例外の欄を足す」
- 証拠 JSON の `implementation.masterApprovedCheckWaivers` に2件を記録した: Install（check run 162086164358）と Type check（check run 162108700327）。どちらも失敗 run 52400131091、修正 #6614（`8555ecf00ba1d838a6a475eed7ced045fb6aa153`）、修正前の main の failure run 52436315785、修正後の main の success run 52752589749
