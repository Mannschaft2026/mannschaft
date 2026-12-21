# 会費・エスクロー返金 enum の読取り互換先行

対象は CMP-261215-0852 の返金試行に使う次の9定数。各列は新規テーブルのみで使用する。

- `member_refund_attempts.status`: `MemberRefundAttemptEntity.Status` の `RESERVED`, `SENDING`, `SUBMITTED`, `SUCCEEDED`, `FAILED`。
- `escrow_refund_attempts.status`: `EscrowRefundAttempt.Status` の `RESERVED`, `COMPLETED`。
- `escrow_refund_attempts.fee_bearer`: 既存 `FeeBearer` の `PAYER`, `PAYEE`。main の enum には両方存在するが、この列への永続化は新規。

第1段階は空テーブルの作成と読取り用 Entity・enum を配布する。repository、返金入口、バッチ、イベント処理、行の初期化・backfill および試行行の書込みを含めない。main `0df3940d` には両 Entity と両テーブルへの参照がなく、旧アプリは新表の enum を読み取らない。既存テーブルの enum 値や既存返金動作は変更しない。旧アプリの実環境起動互換は配布前に検証する。

第1段階を同じ DB を利用する API・ワーカー・バッチのすべてに配布し、旧タスク数が0で遅延タスクも旧版へ戻らないことを確認する。環境、image digest、対象タスク、確認時刻と証拠を記録する。確認できるまでは後続の試行行書込みを有効化しない。

第2段階は上記の配布記録を参照する別リリースで返金試行の書込みを開始し、各状態の保存・再読込みと既存の返金・Webhook を検証する。rollback 下限は第1段階とする。第1段階より古い版へ戻す場合は、書込み停止と全残存値の移行・互換性を別途設計し検証する。台帳更新は配布の完了を意味しない。

後続で `EscrowRefundAttempt.Status` に `SENDING` を追加する場合は、この第1段階の対象外であり、別途読取り先行と書込み開始の配備計画が必要となる。
