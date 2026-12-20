-- 再認証の結果応答を同じ承認で再取得するため、照合済み Refund ID を追記する。
ALTER TABLE escrow_refund_reauthorizations ADD COLUMN stripe_refund_id VARCHAR(100) NULL;
