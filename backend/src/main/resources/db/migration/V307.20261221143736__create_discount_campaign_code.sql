CREATE TABLE discount_campaign_codes (
 id BINARY(16) NOT NULL PRIMARY KEY,
 revision_id BINARY(16) NOT NULL,
 code_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 masked_code VARCHAR(16) NOT NULL,
 publish_key BINARY(16) NOT NULL,
 publish_actor BIGINT NOT NULL,
 publish_version BIGINT NOT NULL,
 published_at DATETIME(6) NOT NULL,
 stop_key BINARY(16), stop_actor BIGINT, stop_version BIGINT, stopped_at DATETIME(6),
 CONSTRAINT fk_discount_code_revision FOREIGN KEY (revision_id) REFERENCES discount_campaign_revisions(id),
 CONSTRAINT uq_discount_code_revision UNIQUE (revision_id),
 CONSTRAINT uq_discount_code_hash UNIQUE (code_hash),
 CONSTRAINT chk_discount_code_stop CHECK ((stop_key IS NULL AND stop_actor IS NULL AND stop_version IS NULL AND stopped_at IS NULL) OR (stop_key IS NOT NULL AND stop_actor IS NOT NULL AND stop_version IS NOT NULL AND stopped_at IS NOT NULL))
);
CREATE TABLE discount_campaign_lifecycle_audit (
 id BINARY(16) NOT NULL PRIMARY KEY,
 campaign_id BINARY(16) NOT NULL,
 revision_id BINARY(16) NOT NULL,
 operation VARCHAR(16) NOT NULL,
 actor_id BIGINT NOT NULL,
 request_key BINARY(16) NOT NULL,
 occurred_at DATETIME(6) NOT NULL,
 CONSTRAINT fk_discount_lifecycle_campaign FOREIGN KEY (campaign_id) REFERENCES discount_campaigns(id),
 CONSTRAINT fk_discount_lifecycle_revision FOREIGN KEY (revision_id) REFERENCES discount_campaign_revisions(id),
 CONSTRAINT chk_discount_lifecycle_operation CHECK (operation IN ('PUBLISH','STOP')),
 CONSTRAINT uq_discount_lifecycle_operation UNIQUE (campaign_id, operation, request_key)
);
