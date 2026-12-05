-- CMP-261014-1422: 既存確認通知には後追いで送信者アラートを出さない。
-- 新規の通常 JPA 送信だけが true を明示し、claim + notifications INSERT は同一 TX で確定する。
ALTER TABLE confirmable_notifications
    ADD COLUMN sender_alert_pending BOOLEAN NOT NULL DEFAULT FALSE
    COMMENT '新規通知の送信者アラート未確定フラグ。既存/native は false';
