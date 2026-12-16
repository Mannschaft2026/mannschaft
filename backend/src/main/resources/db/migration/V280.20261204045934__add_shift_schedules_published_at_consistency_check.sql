-- CMP-260903-0659: shift_schedules.published_at と status の整合制約を追加する。
--
-- 不変条件（片方向）: status = 'PUBLISHED' ならば published_at IS NOT NULL。
--   逆向き（published_at IS NOT NULL ならば PUBLISHED）は課さない。
--   ARCHIVED は published_at を「公開を経たか」の唯一の手がかりとして残し、可視性判定
--   （ShiftScheduleVisibilityPolicy / ShiftScheduleEntity#NOT_HIDDEN_JPQL / FULLY_VISIBLE_SQL）が
--   これを参照するためである（docs/features/F03.5_shift/05_unpublished_visibility.md §2.2(e)）。
--   公開後に PUBLISHED 以外へ移った行（ARCHIVED 等）も、最後の公開日時を保持してよい。
--
-- 前段の是正方針: 既存の違反行（PUBLISHED かつ published_at IS NULL。論理削除済みの行も含む —
--   CHECK は全行に掛かるため）は、status を変えずに published_at を補う。
--   - 現行の可視性は PUBLISHED を status だけで公開扱いにしており、該当行は既にメンバーへ全量公開されている。
--     status を落とす（ADJUSTING 等へ戻す）と公開済みのシフト表が突然見えなくなるため採らない。
--   - 補う値は updated_at（NOT NULL）。公開遷移はその行の更新であり、updated_at は公開日時以後の
--     最初の手がかりである。真の公開日時は失われていて復元できないため、推定値であることを受け入れる。
--   - updated_at は ON UPDATE CURRENT_TIMESTAMP のため、自身を代入して是正で書き換わらないようにする
--     （是正は業務上の更新ではない）。published_by は不明のまま NULL を維持する
--     （退会ユーザーの SET NULL 経緯により、published_by の NULL は元から許容されている）。
UPDATE shift_schedules
SET published_at = updated_at,
    updated_at   = updated_at
WHERE status = 'PUBLISHED'
  AND published_at IS NULL;

ALTER TABLE shift_schedules
    ADD CONSTRAINT chk_shift_schedules_published_at
        CHECK (status <> 'PUBLISHED' OR published_at IS NOT NULL);
