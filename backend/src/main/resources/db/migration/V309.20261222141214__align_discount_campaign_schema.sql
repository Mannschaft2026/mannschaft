-- コードの照合値は照合順序に依存せずバイト単位で比較する。
ALTER TABLE discount_campaign_codes MODIFY COLUMN code_hash VARBINARY(64) NOT NULL;

-- 文字列列の照合順序を環境に依存させない。
ALTER TABLE discount_campaigns CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE discount_campaign_revisions CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE discount_campaign_products CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE discount_campaign_scopes CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE discount_campaign_codes CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE discount_campaign_lifecycle_audit CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
ALTER TABLE campaign_purchases CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

-- 参照対象 ID と符号を一致させる。
ALTER TABLE discount_campaign_lifecycle_audit MODIFY COLUMN actor_id BIGINT UNSIGNED NOT NULL;
ALTER TABLE campaign_purchases MODIFY COLUMN actor_id BIGINT UNSIGNED NOT NULL;
ALTER TABLE campaign_purchases DROP CHECK chk_campaign_purchase_org;
ALTER TABLE campaign_purchases MODIFY COLUMN scope_id BIGINT UNSIGNED NOT NULL;
ALTER TABLE campaign_purchases MODIFY COLUMN organization_id BIGINT UNSIGNED NULL;
ALTER TABLE campaign_purchases ADD CONSTRAINT chk_campaign_purchase_org CHECK
    ((scope_kind = 'ORG' AND organization_id IS NOT NULL AND organization_id = scope_id)
        OR (scope_kind <> 'ORG' AND organization_id IS NULL));
