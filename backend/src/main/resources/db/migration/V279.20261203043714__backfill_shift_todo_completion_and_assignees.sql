-- CMP-261202-1548（検分 中2・中3）: 既存のシフト ToDo を一回きりで補正し、自動完了の候補クエリ用の索引を足す。
--
-- 背景: シフト ToDo（PERSONAL / 本人 / linked_shift_slot_id あり）は担当者行（todo_assignees）を作っていなかった。
-- 是正後は作成時に本人の担当者行を作り、勤務終了後に常駐バッチ shift-slot-todo-completion（15 分ごと）が自動完了する。
-- 既存データの補正は当初その常駐バッチに同居させていたが、15 分ごとの全件走査になるため、ここで一回だけ行う。
--
-- (a) 終了日が今日（JST）より前と日付だけで確定できる OPEN / IN_PROGRESS のシフト ToDo を COMPLETED にする。
--     終了日は slot_date、ends_next_day なら翌日。論理削除済みは除く。completed_by は NULL（システムによる完了）。
--     時刻（end_time）は使わない（hibernate.jdbc.time_zone=UTC のため、Entity 経由で保存した TIME の生値は 9 時間
--     ずれている）。今日・昨日に終わった分（日跨ぎで今日終わる枠を含む）は常駐の完了バッチが時刻まで見て拾う。
--     「今日（JST）」は DB セッションのタイムゾーンに依存させない（UTC_TIMESTAMP をオフセット指定で JST へ）。
--     名前付きタイムゾーンの表が無い環境でも動くよう、'Asia/Tokyo' でなく '+09:00' を使う。
--     期限超過通知（TODO_OVERDUE）はシフト ToDo を対象にしない（同 CMP の是正）ので、完了しなかった分にも一斉発火は起きない。
-- (b) そのあと、担当者行の無い PERSONAL のシフト ToDo（取消済み・論理削除済みを除く）に本人の担当者行を足す
--     （user_id = scope_id、assigned_by = created_by）。既にある担当者行は変えない。
--     (a) が失敗したら Flyway の TX ごと戻り、(b) は走らない（完了の前に担当者行だけ付くことはない）。
-- (c) 完了候補のクエリ（TodoRepository#findShiftSlotTodoCompletionCandidates）用の索引。DDL は暗黙のコミットを伴うので
--     DML の後に置く（DDL が失敗しても、(a)(b) は再実行しても結果が変わらない）。
--
-- 時刻列（completed_at・updated_at・created_at）は格納基準（UTC。application.yml の hibernate.jdbc.time_zone）に
-- 合わせて UTC_TIMESTAMP() を入れる。
-- 日付の下限は付けない（機能停止中の追いつきのため、過去分はすべて対象）。
-- 元に戻す手順は db/rollback/V279.20261203043714_rollback.sql（データの補正は戻さない）。

UPDATE todos t
    INNER JOIN shift_slots sl ON sl.id = t.linked_shift_slot_id
SET t.status       = 'COMPLETED',
    t.completed_at = UTC_TIMESTAMP(),
    t.completed_by = NULL,
    t.updated_at   = UTC_TIMESTAMP()
WHERE t.scope_type = 'PERSONAL'
  AND t.linked_shift_slot_id IS NOT NULL
  AND t.status IN ('OPEN', 'IN_PROGRESS')
  AND t.deleted_at IS NULL
  AND (CASE WHEN sl.ends_next_day THEN DATE_ADD(sl.slot_date, INTERVAL 1 DAY) ELSE sl.slot_date END)
      < DATE(CONVERT_TZ(UTC_TIMESTAMP(), '+00:00', '+09:00'));

INSERT INTO todo_assignees (todo_id, user_id, assigned_by, created_at)
SELECT t.id, t.scope_id, t.created_by, UTC_TIMESTAMP()
FROM todos t
    INNER JOIN shift_slots sl ON sl.id = t.linked_shift_slot_id
WHERE t.scope_type = 'PERSONAL'
  AND t.linked_shift_slot_id IS NOT NULL
  AND t.deleted_at IS NULL
  AND t.status <> 'CANCELLED'
  AND NOT EXISTS (SELECT 1 FROM todo_assignees ta WHERE ta.todo_id = t.id);

CREATE INDEX idx_todos_status_shift_slot ON todos (status, linked_shift_slot_id);
