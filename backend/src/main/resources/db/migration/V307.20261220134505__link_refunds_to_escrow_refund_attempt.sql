-- 手動返金試行とのリンクは新規記録だけに作る。既存の入金・返金情報から対応を推定しない。
ALTER TABLE refunds
    ADD COLUMN escrow_refund_attempt_id BINARY(16) NULL COMMENT '個別の承認済み手動返金試行',
    ADD UNIQUE KEY uq_refunds_escrow_attempt (escrow_refund_attempt_id);
