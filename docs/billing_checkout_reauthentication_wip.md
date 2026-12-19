# Billing Checkout 本人確認の作業メモ

この変更は未完成であり、出荷可能な決済実装ではない。署名済みアクセストークン、見積の所有者・現在のスコープ権限、価格版、Customer、税込金額、月次期間を照合して本人確認を準備する。検証時にも同じ見積を再照合し、初回0円・次回有料の見積にも将来の月額を含めて承認する。無料契約の既存経路は維持する。

承認準備は `POST /api/v1/me/billing/checkout-sessions/approvals/prepare` に `{ "quoteId": "..." }` を渡す。戻り値の `transactionId` と `quoteId` を `passkey/begin`、`passkey/complete`、`email/send`、`email/verify` に渡す。実行の入力契約は `{ "quoteId": "...", "approvalId": "..." }` である。

現行の Stripe Checkout は月額 Price だけを送る一方、見積は JST の暦日で当月末まで按分した税込初回額と翌月1日の継続開始を指定する。[Stripe の請求サイクル文書](https://docs.stripe.com/payments/checkout/billing-cycle?ui=full-page)では、月初アンカーの通常日割りを利用できるが、日割り無効の Checkout に一回限り価格は指定できない。Stripe が計算する金額を見積と一致させる方法は未実証である。そのため本作業版は本人確認後の Checkout も起票前に停止し、旧 USER・TEAM・ORG の有料契約作成は本人確認要求で拒否する。

出荷には、見積と Stripe の初回額・継続額・開始時刻・周期が一致する API 条件と税・丸めの確認、同一承認・本人・セッションに束縛された耐久的な試行予約と結果再送、既存の発行済み Session の照合、実 Stripe テスト環境と署名付き Webhook の検証、実機での導線確認が必要である。既存の冪等応答には旧方式の Checkout URL があり、現時点ではその replay を許可しない。

## 試行の耐久化（未接続）

`billing_checkout_approval_attempts` は quote・承認・契約・Checkout Session・初回 Intent・Schedule・Subscription の一意性と、承認者・トークン・正本見積を保持する。試行予約は見積行ロック、承認消費、PENDING 契約予約、quote の CAS 消費を一つの DB 取引として扱う。Valkey の承認消費後に DB が失敗した場合は再承認を要求する。保存済み試行の再送は本人とトークンに加え、権限・Customer・価格版・人数・不変の見積内容を再照合する。

署名と Stripe API 再取得を済ませた内部証拠に限り、Session・初回 Intent・保存済み支払手段の状態・Customer・通貨・金額を照合し、Schedule では Customer・PM・価格・通貨・月額・周期・翌月開始を照合する。ただしこれらの遷移はまだ HTTP・Webhook・Stripe gateway に接続していない。承認済みの試行から Checkout を起票する処理、署名確認を伴うイベント配送、重複・順序逆転・障害後の回収、および契約権利の発行は引き続き未完成である。

Stripe test mode の 2025-02-24.acacia では、payment Checkout（初回1,277 JPY）と setup Checkout（初回0円）の両方で、完了後に Customer 所有の off-session 支払手段を用いて翌月 JST 開始の Schedule を作れた。test clock 進行後はいずれも 3,300 JPY の invoice が paid となった。初回に `invoice_creation` を有効化すると支払済み invoice を発行できるが、invoice の subscription は null であり、現行の subscription 逆引きだけでは契約に紐付かない。

Stripe の税込10%・1明細で初回852円の試験では invoice の税額77円・税抜775円となり、現行見積の税額78円・税抜774円と異なった。従来の税表示と正本整合を保つ方策は未決定であるため、この結果を理由に見積や税の計算を変更しない。0円 setup は invoice が発行されず、0円初回の請求書発行条件も未決定である。
