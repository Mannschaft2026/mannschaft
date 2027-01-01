# CMP-260930-1931 PR-06b 実機検証

## 結果

2026年12月27日（JST）に、実装 PR #4440 を含む `c4477583243897289c20be838ff7c2b46480f647` のバックエンド・フロントエンドに本 PR の spec を適用し、専用 MySQL 8.0、Valkey、Chromium で PR-06b を実行した。Playwright の結果は `1 passed (2.0m)` だった。対象 spec の ESLint と、関連する画面の単体テスト17件も成功した。

- 組織に検証用の Stripe Customer を用意した。アプリの見積り API と Stripe テスト Checkout を経て支払いが成立した。Stripe CLI で対象の `checkout.session.completed` を転送し、署名付き Webhook の HTTP 200 応答と組織の BASIC 契約の `ACTIVE` 化を確認した。
- 同じ組織・契約で、FULL の帯1の税抜月額を3,600円から5,100円に改定した。改定後の組織用カタログの税込月額は5,610円、プラン変更ダイアログの税抜見積額は1,500円から3,000円になった。見積り API の税抜・税込額と画面表示が一致し、MySQL の `billing_change_previews.to_price_band_version_id` が改定前後の各価格版・Stripe Price を指すことを確認した。画面では変更を確定せずに閉じた。
- 検証で作成したテスト契約を解約し、テスト顧客を削除し、Price 3件をアーカイブした。

PR-06a のカタログ切り替え、ロール横断、公開・会員画面の独立探索は、実装の [PR #4440](https://github.com/Mannschaft2026/mannschaft/pull/4440) に記録がある。

## PR-06b の実行条件

専用環境の組織に検証用 ADMIN が所属し、Stripe テスト Checkout と Webhook を経た有償 BASIC 契約が有効であること。組織用 FULL 帯1の改定前に同じ契約の税抜変更見積りを控え、改定後の価格を有効にしてから実行する。

```sh
PR_06B_RUN=1 \
PR_06B_ORG_SLUG='<専用組織のslug>' \
PR_06B_FULL_MONTHLY_JPY=5610 \
PR_06B_PREVIOUS_PREVIEW_JPY=1500 \
npx playwright test -c playwright-real.config.ts --project chromium-real --no-deps \
  tests/e2e/real/price-revisions-real.spec.ts --grep 'PR-06b'
```

`BASE_URL` と `API_BASE_URL` は専用環境のポートを指定する。月額と見積額は上の実行例の値で、実行時の検体に合わせる。既定の `e2e-admin` を使わない場合は `TEST_ADMIN_EMAIL` と `TEST_ADMIN_PASSWORD` を専用アカウントに設定する。`PR_06B_RUN` を指定しない通常の実機スイートでは、このケースはフィクスチャが必要なことを示してスキップする。
