-- 旧購入には個人 Customer の参照がないため、両列を NULL のまま保持する。
ALTER TABLE notification_credit_purchases
    ADD COLUMN stripe_customer_ref VARCHAR(255) NULL,
    ADD COLUMN customer_scope VARCHAR(20) NULL,
    ADD COLUMN hosted_checkout_return_url VARCHAR(500) NULL,
    ADD CONSTRAINT chk_notification_credit_purchase_customer CHECK (
        (customer_scope IS NULL AND stripe_customer_ref IS NULL)
        OR (customer_scope IS NOT NULL AND customer_scope = 'ORGANIZATION' AND stripe_customer_ref IS NOT NULL)
    );
