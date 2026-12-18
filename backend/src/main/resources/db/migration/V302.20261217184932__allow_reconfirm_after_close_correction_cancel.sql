-- CMP-260909-2152 β（Codex r7 P1）: 締め後訂正で取り消した原明細の勤務枠×人を、未締めの期間で計上し直せるようにする。
-- 訂正は原明細（CONFIRMED の消化行）を書き換えない（締め済み期間は不変）。原明細を CANCEL した勤務枠が未締めの期間へ移って
-- 再公開されると、移動先で PLANNED を作り、その期間の締めで CONFIRMED にする。このとき同じ勤務枠×人に元の締めの CONFIRMED と
-- 移動先の締めの CONFIRMED が並ぶため、CONFIRMED の一意性を「締め（close_event_id。印の無い旧締めは LEGACY）ごと」に改める。
-- PLANNED は締めの印に依らず従来どおり勤務枠×人で1行（confirmed_close_key は '-' で一定）。二重計上の防止（元の原明細が
-- 生きている間は移動先で計上しない）はアプリ層が勤務枠の行ロックの下で原明細の最新の訂正を見て判定する。
ALTER TABLE shift_budget_consumptions
    ADD COLUMN confirmed_close_key VARCHAR(32)
        GENERATED ALWAYS AS (
            CASE WHEN status = 'CONFIRMED' THEN COALESCE(HEX(close_event_id), 'LEGACY') ELSE '-' END
        ) STORED NOT NULL,
    DROP INDEX uq_sbc_slot_user_status,
    ADD CONSTRAINT uq_sbc_slot_user_status
        UNIQUE (slot_id, user_id, active_status, deleted_at_uq, confirmed_close_key);
