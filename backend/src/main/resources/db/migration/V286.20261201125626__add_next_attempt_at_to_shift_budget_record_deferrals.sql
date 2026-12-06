-- CMP-260909-2152 α r13: 遅延記録の再試行バックオフ。再実行に失敗した行は next_attempt_at まで回収バッチの対象から外し、
-- 失敗し続ける行だけで回収枠（1回200件）が埋まって後続の正常な行が回収されなくなるのを防ぐ。
-- NULL は「すぐに回収してよい」（未失敗の行・この migration より前の行）。
ALTER TABLE shift_budget_record_deferrals
    ADD COLUMN next_attempt_at DATETIME(6) NULL AFTER last_error,
    ADD KEY idx_sbrd_state_next_attempt (state, next_attempt_at);
