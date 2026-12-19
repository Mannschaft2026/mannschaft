-- 本人確認済みのプラン変更と Stripe 追加認証を同じ試行に束縛する。
CREATE TABLE billing_plan_approval_attempts (
    id BINARY(16) NOT NULL,
    approval_id BINARY(16) NOT NULL,
    preview_id BINARY(16) NOT NULL,
    contract_id BINARY(16) NOT NULL,
    change_id BINARY(16) NOT NULL,
    billing_customer_id BINARY(16) NOT NULL,
    stripe_customer_ref VARCHAR(255) NOT NULL,
    payment_method_ref VARCHAR(255) NOT NULL,
    payment_intent_ref VARCHAR(255) NULL,
    actor_id BIGINT NOT NULL,
    session_hash CHAR(64) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_bpa_approval (approval_id),
    UNIQUE KEY uk_bpa_preview (preview_id),
    UNIQUE KEY uk_bpa_change (change_id)
);
