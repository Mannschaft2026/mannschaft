-- CMP-261012-2345 自動リマインドの Web Push 配信予約。受信箱と同じ取引で保存する。
CREATE TABLE confirmable_reminder_push_deliveries (
    id BINARY(16) NOT NULL,
    notification_id BIGINT UNSIGNED NOT NULL,
    subscription_id BIGINT UNSIGNED NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempt_count INT UNSIGNED NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    lease_until DATETIME(6) NULL,
    claim_token BINARY(16) NULL,
    sent_at DATETIME(6) NULL,
    finished_at DATETIME(6) NULL,
    failure_code VARCHAR(32) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_confirm_reminder_push_target UNIQUE (notification_id, subscription_id),
    CONSTRAINT fk_confirm_reminder_push_notification FOREIGN KEY (notification_id)
        REFERENCES notifications (id) ON DELETE CASCADE,
    CONSTRAINT fk_confirm_reminder_push_subscription FOREIGN KEY (subscription_id)
        REFERENCES push_subscriptions (id) ON DELETE CASCADE,
    CONSTRAINT chk_confirm_reminder_push_status CHECK (status IN ('PENDING','CLAIMED','SENT','SKIPPED','FAILED')),
    KEY idx_confirm_reminder_push_due (status, next_attempt_at, id),
    KEY idx_confirm_reminder_push_lease (status, lease_until, id),
    KEY idx_confirm_reminder_push_expiry (status, expires_at, id),
    KEY idx_confirm_reminder_push_finished (finished_at, id),
    KEY idx_confirm_reminder_push_subscription (subscription_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='確認通知の自動リマインド配信予約';
