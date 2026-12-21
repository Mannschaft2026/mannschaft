CREATE TABLE discount_campaigns (
 id BINARY(16) NOT NULL PRIMARY KEY, name VARCHAR(200) NOT NULL,
 status VARCHAR(20) NOT NULL, current_revision_id BINARY(16), version BIGINT NOT NULL DEFAULT 0,
 creation_request_id BINARY(16) NOT NULL, creation_request_hash VARCHAR(64) NOT NULL,
 created_by BIGINT NOT NULL, updated_by BIGINT NOT NULL, created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL,
 CONSTRAINT uq_discount_campaign_create_request UNIQUE (created_by, creation_request_id),
 CONSTRAINT chk_discount_campaign_status CHECK (status IN ('DRAFT','PUBLISHED','STOPPED'))
);
CREATE TABLE discount_campaign_revisions (
 id BINARY(16) NOT NULL PRIMARY KEY, campaign_id BINARY(16) NOT NULL, revision_number INT NOT NULL,
 starts_at DATETIME(6) NOT NULL, ends_at DATETIME(6) NOT NULL, discount_bps INT NOT NULL,
 duration VARCHAR(20) NOT NULL, months INT, usage_limit INT, created_by BIGINT NOT NULL, created_at DATETIME(6) NOT NULL,
 CONSTRAINT fk_discount_revision_campaign FOREIGN KEY (campaign_id) REFERENCES discount_campaigns(id),
 CONSTRAINT uq_discount_revision UNIQUE (campaign_id, revision_number),
 CONSTRAINT uq_discount_revision_owner UNIQUE (campaign_id, id),
 CONSTRAINT chk_discount_revision_range CHECK (starts_at < ends_at AND discount_bps BETWEEN 1 AND 10000),
 CONSTRAINT chk_discount_revision_duration CHECK ((duration = 'FIRST_INVOICE' AND months IS NULL) OR (duration = 'MONTHS' AND months IS NOT NULL AND months > 0)),
 CONSTRAINT chk_discount_revision_limit CHECK (usage_limit IS NULL OR usage_limit > 0)
);
CREATE TABLE discount_campaign_products (
 id BINARY(16) NOT NULL PRIMARY KEY, revision_id BINARY(16) NOT NULL, product_kind VARCHAR(20) NOT NULL, product_key VARCHAR(100) NOT NULL,
 CONSTRAINT fk_discount_product_revision FOREIGN KEY (revision_id) REFERENCES discount_campaign_revisions(id),
 CONSTRAINT uq_discount_product UNIQUE (revision_id, product_kind, product_key),
 CONSTRAINT chk_discount_product_kind CHECK (product_kind IN ('PLAN','ADDON'))
);
CREATE TABLE discount_campaign_scopes (
 id BINARY(16) NOT NULL PRIMARY KEY, revision_id BINARY(16) NOT NULL, scope_kind VARCHAR(20) NOT NULL,
 CONSTRAINT fk_discount_scope_revision FOREIGN KEY (revision_id) REFERENCES discount_campaign_revisions(id),
 CONSTRAINT uq_discount_scope UNIQUE (revision_id, scope_kind),
 CONSTRAINT chk_discount_scope_kind CHECK (scope_kind IN ('USER','TEAM','ORG'))
);

-- 現在版は同一キャンペーンの版に限る。作成時は NULL で親・版を保存後に設定する。
ALTER TABLE discount_campaigns
 ADD CONSTRAINT fk_discount_campaign_current_revision
 FOREIGN KEY (id, current_revision_id) REFERENCES discount_campaign_revisions (campaign_id, id);
