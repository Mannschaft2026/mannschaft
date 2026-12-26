-- CMP-261224-1541: アカウントを持たない居住者の訪問記録は対象者（subject_user_id）を NULL で保存する。
-- 既存データの移行はしない。
ALTER TABLE monitoring_committee_visits
    MODIFY COLUMN subject_user_id BIGINT UNSIGNED NULL;
