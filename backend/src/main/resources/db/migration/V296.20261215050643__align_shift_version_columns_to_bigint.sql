-- CMP-261008-1407: シフト4表の楽観ロック列 version を Java Long / Hibernate @Version と同じ SIGNED BIGINT に揃える。
-- 旧定義は INT UNSIGNED（V3.139 / V3.140 / V3.143 / V3.144）。Entity は既に Long のため、UINT32 上限を越える増分で更新が失敗していた。
-- 既存値 0〜4294967295 は BIGINT の範囲に収まるので MODIFY で値を保つ。非負は CHECK で維持する（旧 UNSIGNED の代替）。
-- 適用済みの旧 migration は変更しない。
ALTER TABLE shift_assignments
    MODIFY COLUMN version BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_shift_assignments_version_nonnegative CHECK (version >= 0);

ALTER TABLE shift_assignment_runs
    MODIFY COLUMN version BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_shift_assignment_runs_version_nonnegative CHECK (version >= 0);

ALTER TABLE shift_change_requests
    MODIFY COLUMN version BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_shift_change_requests_version_nonnegative CHECK (version >= 0);

ALTER TABLE shift_swap_requests
    MODIFY COLUMN version BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_shift_swap_requests_version_nonnegative CHECK (version >= 0);
