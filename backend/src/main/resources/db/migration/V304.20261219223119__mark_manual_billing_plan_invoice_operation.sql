-- Mark the charge protocol in the same transaction as the original operation and its pointer.
ALTER TABLE billing_contract_operations
    ADD COLUMN manual_plan_invoice BOOLEAN NOT NULL DEFAULT FALSE;
