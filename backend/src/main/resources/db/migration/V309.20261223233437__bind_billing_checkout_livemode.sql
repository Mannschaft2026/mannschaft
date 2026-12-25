-- 署名済み Checkout 証拠と Schedule の Stripe 環境を一致させる。
ALTER TABLE billing_checkout_approval_attempts ADD COLUMN stripe_livemode BOOLEAN NULL;
