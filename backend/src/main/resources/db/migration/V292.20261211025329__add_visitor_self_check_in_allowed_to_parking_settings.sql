-- F09.3 来場者予約のチェックイン・完了を予約者本人にも許可するか（スコープ単位。CMP-261209-0440）
ALTER TABLE parking_settings
    ADD COLUMN visitor_self_check_in_allowed BOOLEAN NOT NULL DEFAULT TRUE AFTER visitor_reservation_requires_approval;
