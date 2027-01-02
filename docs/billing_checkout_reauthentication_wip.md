# Billing Checkout 本人確認の作業メモ

この差分は本人確認の入口と未照合のStripe起票停止までを扱う。署名済みアクセストークン、見積の所有者・現在のスコープ権限、価格版、Customer、税込金額、月次期間を照合して本人確認を準備する。検証時にも同じ見積を再照合し、初回0円・次回有料の見積にも将来の月額を含めて承認する。無料契約の既存経路は維持する。

承認準備は `POST /api/v1/me/billing/checkout-sessions/approvals/prepare` に `{ "quoteId": "..." }` を渡す。戻り値の `transactionId` と `quoteId` を `passkey/begin`、`passkey/complete`、`email/send`、`email/verify` に渡す。実行の入力契約は `{ "quoteId": "...", "approvalId": "..." }` である。

現行の Stripe Checkout は月額 Price だけを送る一方、見積は JST の暦日で当月末まで按分した税込初回額と翌月1日の継続開始を指定する。[Stripe の請求サイクル文書](https://docs.stripe.com/payments/checkout/billing-cycle?ui=full-page)では、月初アンカーの通常日割りを利用できるが、日割り無効の Checkout に一回限り価格は指定できない。Stripe が計算する金額を見積と一致させる方法は未実証である。そのため本作業版は本人確認後の Checkout も起票前に停止し、旧 USER・TEAM・ORG の有料契約作成は本人確認要求で拒否する。

出荷には、見積と Stripe の初回額・継続額・開始時刻・周期が一致する API 条件と税・丸めの確認、同一承認・本人・セッションに束縛された耐久的な試行予約と結果再送、既存の発行済み Session の照合、実 Stripe テスト環境と署名付き Webhook の検証、実機での導線確認が必要である。既存の冪等応答には旧方式の Checkout URL があり、現時点ではその replay を許可しない。

## 起票を公開するための確認

確定APIは保存見積りを再照合し、同じ本人・ログインセッションの確認済み承認だけを受け付ける。請求条件が確認できる方式を公開するまでは承認を消費せず、契約やStripe Checkoutを起票しない。共通の承認を消費する箇所は、公開時に耐久的な試行予約へ置く。

既存の別作業では、税込額を固定した初回決済とJST翌月開始の予約、先着Webhookの回復処理を準備済み。実機では初回0円、税込と税明細、入金と翌月予約から権利を確定するまでの同一試行を確認する。既存の `FEATURE` 契約を新しい見積りへ案内する画面上の入口も公開前に照合する。
