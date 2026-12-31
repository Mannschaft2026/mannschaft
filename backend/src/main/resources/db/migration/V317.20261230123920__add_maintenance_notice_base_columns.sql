-- CMP-261224-2207 第4陣: メンテナンス事前通知（登録時・24時間前・1時間前）の判定に使う時刻。
-- どちらも NULL 可で、既存行は更新しない（NULL の行には登録時の通知を送らず、24時間前・1時間前は送る）。
ALTER TABLE maintenance_schedules
    ADD COLUMN registered_notice_base_at DATETIME(6) NULL
        COMMENT '予定を登録した時刻。登録時の事前通知の基準。NULL は登録時の通知を送らない',
    ADD COLUMN starts_at_decided_at DATETIME(6) NULL
        COMMENT '開始日時を最後に決めた時刻。これ以前に過ぎていた24時間前・1時間前の回は送らない。NULL は十分前とみなす';
