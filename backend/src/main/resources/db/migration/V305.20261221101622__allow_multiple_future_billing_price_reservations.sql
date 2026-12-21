-- CMP-260930-2356: 旧BEのINSERTはfalseのままで、旧単一予約制約に従う。
-- 全価格書込・参照ノードを更新するまで複数予約フラグは無効にする。
ALTER TABLE billing_price_versions
    ADD COLUMN multiple_future_allowed BOOLEAN NOT NULL DEFAULT FALSE,
    MODIFY COLUMN future_reservation_key VARCHAR(200)
        GENERATED ALWAYS AS (
            CASE WHEN multiple_future_allowed = FALSE
                      AND status IN ('DRAFT','PROVISIONING','PROVISION_FAILED','READY','SCHEDULED')
                 THEN CONCAT(product_kind, '|', product_key, '|', scope_kind)
                 ELSE NULL END
        ) STORED,
    ADD COLUMN future_start_key DATETIME(6)
        GENERATED ALWAYS AS (
            CASE WHEN status IN ('DRAFT','PROVISIONING','PROVISION_FAILED','READY','SCHEDULED')
                 THEN effective_from ELSE NULL END
        ) STORED,
    ADD UNIQUE KEY uk_bpv_future_start (product_kind, product_key, scope_kind, future_start_key);
