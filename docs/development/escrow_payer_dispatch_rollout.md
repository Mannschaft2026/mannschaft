# 支払者負担のエスクロー返金を工程別に記録するための配布手順

[永続化enumの二段階展開](persisted_enum_deployment.md) に従う。対象は
`escrow_refund_attempts.payer_dispatch_stage` の `EscrowRefundAttempt.PayerDispatchStage`。
認識する永続値は `READY`、`REVERSAL_DISPATCHED`、`REVERSAL_VERIFIED`、`REFUND_DISPATCHED`。
照合した Stripe の巻戻しIDは `escrow_refund_attempts.stripe_transfer_reversal_id` が保持する。

1. 第1段階で Flyway が nullable の2列を追加する。既存行では両列が NULL のままになる。
   Entity は両列を読み取り専用でマッピングする。返金の API、管理画面、バッチ、イベント処理の実装は従来どおりで、
   マイグレーションにも新値の既定値やバックフィルはない。
2. 列と読取り版を対象の共有DBへ配布する際は、そのDBを読む API、ワーカー、バッチのすべてに読取り版を適用する。
   この段階の完了は、対象環境、version または image digest、対象タスク、旧タスクの退場時刻と確認証拠で記録する。
   この作業で AWS 本番環境を作成・配布する予定はない。
3. 第2段階は別のリリースで行う。先行版の配布記録が揃った対象環境で両列を書込み可能にする。
   同時に、後続の送信時刻列と工程の組み合わせを検証する CHECK 制約を追加する。
   列が NULL の旧行は個別の Stripe 資料から照合し、工程が未記録であることを理由に返金や巻戻しを再送しない。
4. 第2段階が新値を記録した後のロールバック先は第1段階の読取り版までとする。
   返金や巻戻しを行うタスクの古い版を復帰させることも避ける。

第2段階を有効にする前に全工程値の読込み、旧行の NULL 読込み、移行前バイナリとのスキーマ互換、
および工程の書込みと Stripe 照合後の再読込みを確認する。
