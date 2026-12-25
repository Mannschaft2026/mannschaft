# 募集謝礼の支払承認と移行

通常の募集別・エスクローID別照会は状態と金額を返し、決済情報を返さない。支払者は `POST /api/v1/payment/escrow/{id}/approvals/prepare` で受取先名・募集名・実請求額と通貨を確認し、同じパスの `passkey/begin`・`passkey/complete` または `email/send`・`email/verify` で承認する。`payment-intent` は承認IDを受け、本人・アクセストークン・元取引・金額・受取先と状態を再確認して既存の PaymentIntent の決済情報を返す。

承認を一度消費して永続試行に結び付けた後は、同じ試行・同じ token・同じ取引に限り元の承認期限内で再取得できる。状態が変化した取引、期限切れ、別本人・別 token では再承認が必要。Valkey が使えない場合は決済情報を発行しない。応募成立後の自動起票と署名済み Stripe Webhook は従来どおり動く。

旧版で発行済みの PaymentIntent 決済情報はこの境界を遡って無効にできない。切替前に旧APIでの発行を止め、進行中の PaymentIntent と確認・決済状態を照合し、有効な旧情報は期限がある場合の期限切れ、または業務上の取消・精算を確認してから新境界へ切り替える。既存取引を再認証するときは同じ PaymentIntent を使い、新たな起票はしない。
