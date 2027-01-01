-- CMP-261225-1649: 送信 Webhook を実際に配信するための列と索引。
-- webhook_delivery_logs を送信待ちの行列として使う（claim・再送・同じ出来事の重複防止・30日の掃除）。
-- 既存の宛先の形式は GENERIC になる。旧 RETRYING の行は next_attempt_at が NULL なので送信されない。
ALTER TABLE webhook_endpoints
    ADD COLUMN delivery_format  VARCHAR(20) NOT NULL DEFAULT 'GENERIC' COMMENT '本文の形式 GENERIC/SLACK',
    ADD COLUMN auto_disabled_at DATETIME(6) NULL COMMENT '失敗の連続で自動停止した時刻';

ALTER TABLE webhook_delivery_logs
    ADD COLUMN next_attempt_at DATETIME(6) NULL COMMENT '次に送る時刻',
    ADD COLUMN claim_token     BINARY(16)  NULL COMMENT '送信中の世代',
    ADD COLUMN claimed_at      DATETIME(6) NULL COMMENT '送信中にした時刻',
    ADD UNIQUE KEY uq_wdl_endpoint_event (endpoint_id, event_id),
    ADD KEY idx_wdl_status_next (delivery_status, next_attempt_at),
    ADD KEY idx_wdl_created (created_at);
