-- 読取り先行用の未接続テーブル。通常の決済 API から書き込まない。
CREATE TABLE billing_plan_compensation_attempts (
    operation_id CHAR(36) NOT NULL PRIMARY KEY,
    state VARCHAR(32) NOT NULL,
    contract_ref VARCHAR(255) NOT NULL,
    customer_ref VARCHAR(255) NOT NULL,
    subscription_ref VARCHAR(255) NOT NULL,
    invoice_ref VARCHAR(255) NOT NULL,
    intent_ref VARCHAR(255) NOT NULL,
    payment_method_ref VARCHAR(255) NOT NULL,
    amount BIGINT NOT NULL,
    currency CHAR(3) NOT NULL,
    paid_event_ref VARCHAR(255) NULL,
    switch_key VARCHAR(255) NULL,
    refund_key VARCHAR(255) NULL,
    refund_ref VARCHAR(255) NULL,
    UNIQUE KEY uk_bpca_invoice (invoice_ref),
    UNIQUE KEY uk_bpca_intent (intent_ref),
    UNIQUE KEY uk_bpca_paid_event (paid_event_ref),
    UNIQUE KEY uk_bpca_switch (switch_key),
    UNIQUE KEY uk_bpca_refund_key (refund_key),
    UNIQUE KEY uk_bpca_refund_ref (refund_ref),
    CONSTRAINT chk_bpca_amount CHECK (amount > 0)
);
