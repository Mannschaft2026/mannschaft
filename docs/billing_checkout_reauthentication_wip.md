# Billing Checkout 本人確認の作業メモ

## 翌月 Subscription の照合

将来 Schedule の開始後、署名検証済みの `customer.subscription.created` を専用処理へ渡す。Stripe 正本の Subscription・Schedule・PaymentMethod・Price・TaxRate を照合し、初回入金・Schedule とも確定した同じ試行と契約に Subscription ID を一度だけ保存する。Customer・支払手段・税・税込月額・JST の最初の対象期間・環境・metadata が異なる場合、または初回権利確定より先着した場合は再送を要求する。

署名済み `invoice.paid` は、承認済みの初回単発請求を先に判定したうえで、翌月の初回継続請求の専用判定へ渡す。Stripe API 2025-02-24.acacia では `billing_reason=subscription_create` かつ `subscription_details.metadata` に承認試行 ID を持つ請求が対象となる。試行と契約に同じ Subscription ID が確定するまでは、汎用投影・イベント冪等ゲートの前で再送を要求する。紐付け後の再送は既存 Billing に委譲する。再送には Stripe の自動再試行か、運用者による同じイベントの再送を使い、受信側で raw payload は保存しない。

Stripeテスト環境の Basil 形式では `parent.subscription_details` に Subscription と試行メタデータが入る。署名原文を検証し、Stripe SDKの固定版で同じ請求書を再取得して、顧客・試行・契約・税込額・税・対象期間を照合する。請求書本体の開始と終了が同じ場合もあるため、更新期間には照合した明細の開始・終了を使う。後の通知が先に未払として保存された場合も、同じ請求書がStripeで支払済みであることを確認してから、権利を更新する。請求書と権利は同じ取引で確定する。

初月の権利は翌月初まで発行し、最初の継続請求の照合後に対象契約の継続権利へ移す。初月が0円の場合は、承諾済みのカード登録と継続予約を確認し、初回請求書を新設しない。署名付きWebhookとMySQLで先着・再送・重複を検証する。購入者向けの起票は、既存更新・失敗・解約との接続および実機確認を終えるまで停止する。

ユーザー承認済み 1A: 初月・翌月の税込合計を維持し、内税の内訳と受領書表示は実際の Stripe invoice を正本とする。初月0円では初回請求書を新設しない。以下は実装前の調査記録であり、この方針の承認だけでは未接続の決済を有効化しない。

この変更は未完成であり、出荷可能な決済実装ではない。署名済みアクセストークン、見積の所有者・現在のスコープ権限、価格版、Customer、税込金額、月次期間を照合して本人確認を準備する。検証時にも同じ見積を再照合し、初回0円・次回有料の見積にも将来の月額を含めて承認する。無料契約の既存経路は維持する。

承認準備は `POST /api/v1/me/billing/checkout-sessions/approvals/prepare` に `{ "quoteId": "..." }` を渡す。戻り値の `transactionId` と `quoteId` を `passkey/begin`、`passkey/complete`、`email/send`、`email/verify` に渡す。実行の入力契約は `{ "quoteId": "...", "approvalId": "..." }` である。

現行の Stripe Checkout は月額 Price だけを送る一方、見積は JST の暦日で当月末まで按分した税込初回額と翌月1日の継続開始を指定する。[Stripe の請求サイクル文書](https://docs.stripe.com/payments/checkout/billing-cycle?ui=full-page)では、月初アンカーの通常日割りを利用できるが、日割り無効の Checkout に一回限り価格は指定できない。Stripe が計算する金額を見積と一致させる方法は未実証である。そのため本作業版は本人確認後の Checkout も起票前に停止し、旧 USER・TEAM・ORG の有料契約作成は本人確認要求で拒否する。

出荷には、見積と Stripe の初回額・継続額・開始時刻・周期が一致する API 条件と税・丸めの確認、同一承認・本人・セッションに束縛された耐久的な試行予約と結果再送、既存の発行済み Session の照合、実 Stripe テスト環境と署名付き Webhook の検証、実機での導線確認が必要である。既存の冪等応答には旧方式の Checkout URL があり、現時点ではその replay を許可しない。

## 試行の耐久化（未接続）

`billing_checkout_approval_attempts` は quote・承認・契約・Checkout Session・初回 Intent・Schedule・Subscription の一意性と、承認者・トークン・正本見積を保持する。試行予約は見積行ロック、承認消費、PENDING 契約予約、quote の CAS 消費を一つの DB 取引として扱う。Valkey の承認消費後に DB が失敗した場合は再承認を要求する。保存済み試行の再送は本人とトークンに加え、権限・Customer・価格版・人数・不変の見積内容を再照合する。

署名と Stripe API 再取得を済ませた内部証拠に限り、Session・初回 Intent・保存済み支払手段の状態・Customer・通貨・金額を照合し、Schedule では Customer・PM・価格・通貨・月額・周期・翌月開始を照合する。ただしこれらの遷移はまだ HTTP・Webhook・Stripe gateway に接続していない。承認済みの試行から Checkout を起票する処理、署名確認を伴うイベント配送、重複・順序逆転・障害後の回収、および契約権利の発行は引き続き未完成である。

Stripe test mode の 2025-02-24.acacia では、payment Checkout（初回1,277 JPY）と setup Checkout（初回0円）の両方で、完了後に Customer 所有の off-session 支払手段を用いて翌月 JST 開始の Schedule を作れた。test clock 進行後はいずれも 3,300 JPY の invoice が paid となった。初回に `invoice_creation` を有効化すると支払済み invoice を発行できるが、invoice の subscription は null であり、現行の subscription 逆引きだけでは契約に紐付かない。

Stripe の税込10%・1明細で初回852円の試験では invoice の税額77円・税抜775円となり、現行見積の税額78円・税抜774円と異なった。従来の税表示と正本整合を保つ方策は未決定であるため、この結果を理由に見積や税の計算を変更しない。0円 setup は invoice が発行されず、0円初回の請求書発行条件も未決定である。

初回 `invoice_creation` を有効にした実 Stripe test では、税込1,277円・内税116円の1明細と契約 metadata は作成されたが、`subscription` は null である。初回 invoice 用の未接続 dispatcher は、署名検証後に DB ロックの外で Stripe invoice を全明細再取得し、試行に保存した invoice・Customer・契約・scope・金額・税と一致する場合だけ既存の投影へ渡す。invoice が Checkout 確認に先着した場合は再送が必要である。税額の不一致や未検証内容は投影しない。

試験口座の webhook は `2025-07-30.basil` の `total_taxes` / line `taxes` を送ったが、既存 parser は `tax` / `tax_amounts` / `tax_rates` を読む。再取得の `2025-02-24.acacia` では税明細を確認できた。一方、実際の内税 invoice は subtotal=1,277、tax=116、total=1,277 となるため、既存投影の `subtotal - discount + tax = total` 検証は内税を二重加算して拒否する。既存投影を修正して試験するまで dispatcher は配線しない。

継続 Schedule は Price だけでは税率が付かず、test invoice の税は空だった。phase に test TaxRate 10% を付けると次月は税込3,300円・税抜3,000円・税300円を確認した。ただし現行マスタには Stripe TaxRate ID の永続参照が無く、税 snapshot と実際の TaxRate の解決・一致検証は未実装である。初回0円は既存無償と同様に初回支払い・初回 invoice を作らず、翌月以降の invoice を通常投影する方針を採用する。

## 永続 enum の二段階配布

`billing_checkout_approval_attempts.status` の読取り互換性対象は `BillingCheckoutAttemptStatus` の7定数（`RESERVED`、`CHECKOUT_READY`、`INITIAL_VERIFIED`、`SCHEDULE_CREATING`、`SCHEDULED`、`ACTIVE`、`RECONCILIATION_REQUIRED`）とする。永続 enum 台帳への記録は互換性の棚卸しであり、配布済み・本番稼働の証明ではない。

リリースは二段階に分ける。第1段階は Entity/enum と、表が空であることを確認できる空DDLのみを全 reader タスクへ配布する。旧タスクの退場と再起動不能を証拠で確認した後、第2段階で writer を配布し、書込みを起票する。現時点ではテストのみを行い、writerの配布・書込み起票は行わない。既存の稼働ゲートと書込なしreader計画は維持し、この記録によってCheckoutの入口を有効化しない。
