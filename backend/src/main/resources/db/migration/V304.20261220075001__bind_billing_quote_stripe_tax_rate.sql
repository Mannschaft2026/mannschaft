-- 税率は外部照会後に見積行をロックし、一度だけ承認の正本に固定する。
ALTER TABLE billing_quotes ADD COLUMN stripe_tax_rate_ref VARCHAR(255) NULL;
